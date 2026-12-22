package com.bobrdobr.vpn.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.bobrdobr.vpn.ui.model.ServerProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bobrdobr.vpn.core.logger.DebugLogger
import org.bobrdobr.vpn.core.model.VpnProtocol
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.URI

/**
 * User-selectable bypass operating mode.
 */
enum class BypassMode(val prefValue: String, val label: String) {
    AUTO("auto", "Авто"),
    ON("on", "Вкл"),
    OFF("off", "Выкл");

    companion object {
        fun fromPref(raw: String?): BypassMode {
            return entries.firstOrNull { it.prefValue.equals(raw, ignoreCase = true) } ?: AUTO
        }
    }
}

/**
 * Detected physical network state relative to direct VPN access.
 */
enum class NetworkEnvState {
    UNKNOWN,
    CHECKING,
    NORMAL,
    RESTRICTED,
    OFFLINE
}

/**
 * Reason why the client offers switching to bypass mode.
 */
enum class BypassOfferReason {
    PRECHECK,
    AFTER_FAILURE
}

data class NetworkProbeResult(
    val state: NetworkEnvState,
    val networkHandle: Long?,
    val vpnReachable: Boolean,
    val referenceReachable: Boolean,
    val checkedAtMs: Long = System.currentTimeMillis()
) {
    fun isFreshFor(currentHandle: Long?, maxAgeMs: Long = DEFAULT_CACHE_TTL_MS): Boolean {
        if (state == NetworkEnvState.UNKNOWN || state == NetworkEnvState.CHECKING) return false
        if (currentHandle != null && networkHandle != null && currentHandle != networkHandle) return false
        return (System.currentTimeMillis() - checkedAtMs) <= maxAgeMs
    }

    companion object {
        const val DEFAULT_CACHE_TTL_MS = 120_000L
    }
}

/**
 * Performs fast, non-blocking reachability checks over the active physical (non-VPN) network
 * to detect restricted connectivity without slowing down normal tunnel startups.
 */
object NetworkAccessDetector {
    private const val TAG = "NetworkAccessDetector"
    private const val PROBE_TIMEOUT_MS = 2500
    private val REFERENCE_HOSTS = listOf("ya.ru", "yandex.ru")
    private const val REFERENCE_PORT = 443

    private fun findPhysicalNetwork(
        context: Context,
        accepts: (NetworkCapabilities) -> Boolean
    ): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        fun matches(network: Network): Boolean {
            val caps = cm.getNetworkCapabilities(network) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) && accepts(caps)
        }
        return cm.activeNetwork?.takeIf(::matches) ?: cm.allNetworks.firstOrNull(::matches)
    }

    fun getActivePhysicalNetwork(context: Context): Network? = findPhysicalNetwork(context) { true }

    // A restricted network may still reach the VPN even if Android's validation fails.
    fun hasInternet(context: Context, afterConnectFailure: Boolean = false): Boolean =
        findPhysicalNetwork(context) { caps ->
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) &&
                (!afterConnectFailure || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        } != null

    fun getActivePhysicalNetworkHandle(context: Context): Long? {
        return getActivePhysicalNetwork(context)?.networkHandle
    }

    suspend fun probe(
        context: Context,
        servers: List<ServerProfile>,
        selectedServer: ServerProfile?
    ): NetworkProbeResult = withContext(Dispatchers.IO) {
        val network = getActivePhysicalNetwork(context)
        if (network == null) {
            DebugLogger.i(TAG, "No active physical network available for probe -> OFFLINE")
            return@withContext NetworkProbeResult(
                state = NetworkEnvState.OFFLINE,
                networkHandle = null,
                vpnReachable = false,
                referenceReachable = false
            )
        }

        val target = resolveProbeTarget(servers, selectedServer)
        if (target == null) {
            DebugLogger.d(TAG, "No VPN server target available for probe -> UNKNOWN")
            return@withContext NetworkProbeResult(
                state = NetworkEnvState.UNKNOWN,
                networkHandle = network.networkHandle,
                vpnReachable = false,
                referenceReachable = false
            )
        }

        val (vpnHost, vpnPort) = target
        val (vpnOk, refOk) = coroutineScope {
            val vpnDeferred = async { probeTcp(network, vpnHost, vpnPort) }
            val refDeferred = async { probeReference(network) }
            vpnDeferred.await() to refDeferred.await()
        }

        val state = when {
            vpnOk -> NetworkEnvState.NORMAL
            refOk -> NetworkEnvState.RESTRICTED
            else -> NetworkEnvState.OFFLINE
        }
        DebugLogger.i(TAG, "Network probe completed: state=$state (vpn=$vpnOk, ref=$refOk, net=${network.networkHandle})")

        NetworkProbeResult(
            state = state,
            networkHandle = network.networkHandle,
            vpnReachable = vpnOk,
            referenceReachable = refOk
        )
    }

    private fun resolveProbeTarget(
        servers: List<ServerProfile>,
        selectedServer: ServerProfile?
    ): Pair<String, Int>? {
        // Prefer an OpenConnect server (guaranteed TCP listener, typically port 443).
        val ocTarget = selectedServer?.takeIf {
            it.protocol == VpnProtocol.OPENCONNECT && it.serverAddress.isNotBlank()
        } ?: servers.firstOrNull {
            it.protocol == VpnProtocol.OPENCONNECT && it.serverAddress.isNotBlank()
        }
        if (ocTarget != null) {
            val host = extractHost(ocTarget.serverAddress)
            val port = if (ocTarget.serverPort in 1..65535) ocTarget.serverPort else 443
            if (host.isNotBlank()) return host to port
        }

        val fallback = selectedServer?.takeIf { it.serverAddress.isNotBlank() }
            ?: servers.firstOrNull { it.serverAddress.isNotBlank() }
            ?: return null
        val host = extractHost(fallback.serverAddress)
        return if (host.isNotBlank()) host to 443 else null
    }

    private fun extractHost(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return try {
            val candidate = if (trimmed.contains("://")) trimmed else "https://$trimmed"
            URI(candidate).host.orEmpty()
        } catch (_: Exception) {
            trimmed.substringBefore("?").substringBefore("/").substringBefore(":")
        }.trim()
    }

    private suspend fun probeReference(network: Network): Boolean {
        for (host in REFERENCE_HOSTS) {
            if (probeTcp(network, host, REFERENCE_PORT)) {
                return true
            }
        }
        return false
    }

    private suspend fun probeTcp(network: Network, host: String, port: Int): Boolean {
        return withTimeoutOrNull(PROBE_TIMEOUT_MS + 500L) {
            try {
                val addrs = network.getAllByName(host)
                val targetAddr = addrs.firstOrNull { it is Inet4Address } ?: addrs.firstOrNull() ?: return@withTimeoutOrNull false
                network.socketFactory.createSocket().use { socket ->
                    socket.connect(InetSocketAddress(targetAddr, port), PROBE_TIMEOUT_MS)
                }
                true
            } catch (_: Exception) {
                false
            }
        } ?: false
    }
}
