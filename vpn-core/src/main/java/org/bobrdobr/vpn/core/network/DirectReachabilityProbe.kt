package org.bobrdobr.vpn.core.network

import android.net.Network
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.resume
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.SSLSocket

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

    // A platform resolver may ignore interrupts. Do not queue obsolete probes behind it.
    private val workers = ThreadPoolExecutor(0, 2, 30L, TimeUnit.SECONDS, SynchronousQueue<Runnable>(),
        java.util.concurrent.ThreadFactory { task -> Thread(task, "direct-probe").apply { isDaemon = true } })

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
            suspendCancellableCoroutine<Pair<Boolean, String>> { continuation ->
                fun checkEndpoint(): Pair<Boolean, String> {
                    return try {
                    val targetAddr = resolveTargetAddress(host, cachedIp, resolveAddresses)
                        ?: return false to "dns_empty"

                    val remainingAfterDns = remainingMs(startNs, timeoutMs)
                    if (!continuation.isActive || remainingAfterDns <= 10L) {
                        return false to "timeout_after_dns"
                    }

                    val rawSocket = createSocket()
                    rawSocketRef.set(rawSocket)
                    if (!continuation.isActive) return false to "cancelled"
                    rawSocket.soTimeout = remainingAfterDns.toInt()
                    rawSocket.connect(InetSocketAddress(targetAddr, port), remainingAfterDns.toInt())

                    val remainingForTls = remainingMs(startNs, timeoutMs)
                    if (remainingForTls <= 10L) {
                        return false to "timeout_before_tls"
                    }

                    val effectiveSni = sni.trim().ifBlank { host.trim() }
                    val sslSocket = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(
                        rawSocket,
                        effectiveSni,
                        port,
                        true
                    ) as SSLSocket
                    sslSocketRef.set(sslSocket)
                    sslSocket.soTimeout = remainingForTls.toInt()

                    sslSocket.sslParameters = sslSocket.sslParameters.apply {
                        endpointIdentificationAlgorithm = "HTTPS"
                        if (!IPV4_REGEX.matches(effectiveSni) && ':' !in effectiveSni) {
                            serverNames = listOf(SNIHostName(effectiveSni))
                        }
                    }

                    sslSocket.startHandshake()
                    true to "tls_ok"
                    } catch (e: Exception) {
                        false to e.javaClass.simpleName
                    } finally {
                        runCatching { rawSocketRef.get()?.close() }
                        runCatching { sslSocketRef.get()?.close() }
                    }
                }
                try {
                    val future = workers.submit { continuation.resume(checkEndpoint()) }
                    continuation.invokeOnCancellation {
                        future.cancel(true)
                        runCatching { rawSocketRef.get()?.close() }
                    }
                } catch (_: RejectedExecutionException) {
                    continuation.resume(false to "probe_busy")
                }
            }
        }

        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        return if (outcome != null) {
            DirectProbeResult(reachable = outcome.first, elapsedMs = elapsedMs, fromCache = false, detail = outcome.second)
        } else {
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
