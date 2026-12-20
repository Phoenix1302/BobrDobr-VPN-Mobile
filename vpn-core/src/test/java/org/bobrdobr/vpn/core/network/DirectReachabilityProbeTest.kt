package org.bobrdobr.vpn.core.network

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class DirectReachabilityProbeTest {

    @Test
    fun slowDnsDoesNotHoldUpReconnect() = runBlocking {
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            val result = DirectReachabilityProbe.probeTlsOverSocket(host = "slow.invalid", port = 443,
                timeoutMs = 100L, resolveAddresses = {
                    try { release.await(2, java.util.concurrent.TimeUnit.SECONDS) } catch (_: InterruptedException) {
                        release.await(2, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    emptyArray()
                })
            assertFalse(result.reachable)
            assertTrue(result.detail.startsWith("timeout"))
            assertTrue(result.elapsedMs < 1000L)
        } finally { release.countDown() }
    }

    @Test
    fun detectsImmediateResetOnClientHelloAsUnreachable() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = thread(isDaemon = true) {
                runCatching {
                    server.accept().use { client ->
                        client.setSoLinger(true, 0)
                    }
                }
            }

            val result = DirectReachabilityProbe.probeTlsOverSocket(
                host = "127.0.0.1",
                port = server.localPort,
                sni = "vpn.example.com",
                timeoutMs = 700L
            )
            worker.join(1000L)

            assertFalse(result.reachable)
            assertTrue("Expected fast failure, got ${result.elapsedMs}ms", result.elapsedMs < 700L)
        }
    }

    @Test
    fun detectsBlackholedTlsHandshakeWithinTimeoutBudget() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = thread(isDaemon = true) {
                runCatching {
                    server.accept().use {
                        // Accept TCP but never reply to TLS ClientHello (simulates DPI drop)
                        Thread.sleep(2000L)
                    }
                }
            }

            val result = DirectReachabilityProbe.probeTlsOverSocket(
                host = "127.0.0.1",
                port = server.localPort,
                sni = "vpn.example.com",
                timeoutMs = 350L
            )
            worker.interrupt()

            assertFalse(result.reachable)
            assertTrue("Probe should respect timeout budget, took ${result.elapsedMs}ms", result.elapsedMs <= 900L)
        }
    }

    @Test
    fun handlesDnsFailureGracefully() = runBlocking {
        val result = DirectReachabilityProbe.probeTlsOverSocket(
            host = "nonexistent.invalid",
            port = 443,
            sni = "nonexistent.invalid",
            timeoutMs = 400L,
            resolveAddresses = { emptyArray() }
        )
        assertFalse(result.reachable)
        assertTrue(result.detail.contains("dns")) 
    }
}
