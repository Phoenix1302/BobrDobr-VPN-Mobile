package org.bobrdobr.vpn.core.network

import android.net.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Result of a fast direct OpenConnect TCP+TLS reachability check.
 */
data class DirectProbeResult(
    val reachable: Boolean,
    val elapsedMs: Long,
    val fromCache: Boolean = false,
    val detail: String = ""
)

/**
 * Fast, bounded TCP + TLS ClientHello/ServerHello reachability probe for OpenConnect.
 *
 * Performs a real TLS handshake with SNI over the specified physical [Network] (bypassing TUN)
 * so DPI/SNI blocks that allow TCP SYN/ACK but drop or reset TLS ClientHello are detected
 * accurately within <= [DEFAULT_TIMEOUT_MS] ms.
 */
object DirectReachabilityProbe {
    const val DEFAULT_TIMEOUT_MS = 900L
    const val CACHE_TTL_MS = 30_000L

    private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    private data class CacheEntry(
        val reachable: Boolean,
        val checkedAtMs: Long
    )

    private val cache = ConcurrentHashMap<Long, CacheEntry>()

    private val permissiveSslContext: SSLContext by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustAll), SecureRandom())
        }
    }

    /**
     * Marks a network handle as restricted in the short-lived probe cache
     * (e.g., when a direct OpenConnect session fails immediately after a probe).
     */
    fun markRestricted(networkHandle: Long, nowMs: Long = System.currentTimeMillis()) {
        cache[networkHandle] = CacheEntry(reachable = false, checkedAtMs = nowMs)
    }

    /**
     * Clears cached probe results.
     */
    fun clearCache() {
        cache.clear()
    }

    /**
     * Checks whether [host]:[port] is directly reachable over [network] via TCP + TLS handshake.
     */
    suspend fun isDirectOpenConnectReachable(
        network: Network,
        host: String,
        port: Int,
        sni: String = host,
        cachedIp: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        bypassCache: Boolean = false
    ): DirectProbeResult {
        val handle = network.networkHandle
        val now = System.currentTimeMillis()
        if (!bypassCache) {
            val entry = cache[handle]
            if (entry != null && (now - entry.checkedAtMs) <= CACHE_TTL_MS) {
                return DirectProbeResult(
                    reachable = entry.reachable,
                    elapsedMs = 0L,
                    fromCache = true,
                    detail = "cached"
                )
            }
        }

        val result = probeTlsOverSocket(
            host = host,
            port = port,
            sni = sni,
            cachedIp = cachedIp,
            timeoutMs = timeoutMs,
            resolveAddresses = { targetHost -> network.getAllByName(targetHost) },
            createSocket = { network.socketFactory.createSocket() }
        )

        cache[handle] = CacheEntry(reachable = result.reachable, checkedAtMs = System.currentTimeMillis())
        return result
    }

    internal suspend fun probeTlsOverSocket(
        host: String,
        port: Int,
        sni: String = host,
        cachedIp: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        resolveAddresses: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
        createSocket: () -> Socket = { Socket() }
    ): DirectProbeResult {
        val startNs = System.nanoTime()
        val rawSocketRef = AtomicReference<Socket?>(null)
        val sslSocketRef = AtomicReference<SSLSocket?>(null)

        val outcome: Pair<Boolean, String>? = withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.IO) {
                val closeOnCancel = coroutineContext.job.invokeOnCompletion { cause ->
                    if (cause != null) {
                        runCatching { sslSocketRef.get()?.close() }
                        runCatching { rawSocketRef.get()?.close() }
                    }
                }
                try {
                    val targetAddr = resolveTargetAddress(host, cachedIp, resolveAddresses)
                        ?: return@withContext false to "dns_empty"

                    val remainingAfterDns = remainingMs(startNs, timeoutMs)
                    if (remainingAfterDns <= 10L) {
                        return@withContext false to "timeout_after_dns"
                    }

                    val rawSocket = createSocket()
                    rawSocketRef.set(rawSocket)
                    rawSocket.soTimeout = remainingAfterDns.toInt()
                    rawSocket.connect(InetSocketAddress(targetAddr, port), remainingAfterDns.toInt())

                    val remainingForTls = remainingMs(startNs, timeoutMs)
                    if (remainingForTls <= 10L) {
                        return@withContext false to "timeout_before_tls"
                    }

                    val effectiveSni = sni.trim().ifBlank { host.trim() }
                    val sslSocket = permissiveSslContext.socketFactory.createSocket(
                        rawSocket,
                        effectiveSni,
                        port,
                        true
                    ) as SSLSocket
                    sslSocketRef.set(sslSocket)
                    sslSocket.soTimeout = remainingForTls.toInt()

                    if (effectiveSni.isNotBlank() && !IPV4_REGEX.matches(effectiveSni)) {
                        try {
                            val params = sslSocket.sslParameters
                            params.serverNames = listOf(SNIHostName(effectiveSni))
                            sslSocket.sslParameters = params
                        } catch (_: Throwable) {
                            // Ignore invalid SNI hostnames or older API edge cases
                        }
                    }

                    sslSocket.startHandshake()
                    true to "tls_ok"
                } catch (e: Exception) {
                    false to (e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")).take(120)
                } finally {
                    closeOnCancel.dispose()
                    runCatching { sslSocketRef.get()?.close() }
                    runCatching { rawSocketRef.get()?.close() }
                }
            }
        }

        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        return if (outcome != null) {
            DirectProbeResult(reachable = outcome.first, elapsedMs = elapsedMs, fromCache = false, detail = outcome.second)
        } else {
            runCatching { sslSocketRef.get()?.close() }
            runCatching { rawSocketRef.get()?.close() }
            DirectProbeResult(reachable = false, elapsedMs = elapsedMs, fromCache = false, detail = "timeout_${timeoutMs}ms")
        }
    }

    private fun resolveTargetAddress(
        host: String,
        cachedIp: String?,
        resolveAddresses: (String) -> Array<InetAddress>
    ): InetAddress? {
        val trimmedHost = host.trim()
        if (trimmedHost.isEmpty()) return null
        if (IPV4_REGEX.matches(trimmedHost)) {
            return InetAddress.getByName(trimmedHost)
        }
        val trimmedCached = cachedIp?.trim().orEmpty()
        if (trimmedCached.isNotEmpty() && IPV4_REGEX.matches(trimmedCached)) {
            return InetAddress.getByName(trimmedCached)
        }
        val addrs = resolveAddresses(trimmedHost)
        return addrs.firstOrNull { it is Inet4Address } ?: addrs.firstOrNull()
    }

    private fun remainingMs(startNs: Long, timeoutMs: Long): Long {
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        return (timeoutMs - elapsedMs).coerceAtLeast(0L)
    }
}
