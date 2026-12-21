package com.bobrdobr.vpn.subscription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WsBypassConfigTest {

    @Test
    fun missingWsBypassObjectDefaultsToDisabled() {
        val json = """
            {
              "status": "active",
              "user": { "username": "demo", "expires_at": "2030-01-01T00:00:00" },
              "server": { "host": "vpn.example.com", "app_version": "1.4.3" },
              "connections": []
            }
        """.trimIndent()

        val info = SubscriptionParser.parse(json, "https://vpn.example.com/api/v1/sub/tok")
        assertFalse(info.wsBypass.enabled)
        assertNull(info.wsBypassError)
    }

    @Test
    fun disabledWsBypassObjectClearsState() {
        val json = """
            {
              "status": "active",
              "user": { "username": "demo", "expires_at": "2030-01-01T00:00:00" },
              "server": { "host": "vpn.example.com", "app_version": "1.5.0" },
              "connections": [],
              "ws_bypass": { "enabled": false }
            }
        """.trimIndent()

        val info = SubscriptionParser.parse(json, "https://vpn.example.com/api/v1/sub/tok")
        assertFalse(info.wsBypass.enabled)
        assertNull(info.wsBypassError)
        assertEquals("", info.wsBypass.wsUrl)
        assertEquals("", info.wsBypass.authSecret)
    }

    @Test
    fun fullYcApigwObjectParsesAll13FieldsAndKeepsRawUtf8Secret() {
        val rawSecret = "s3cr3t-not-hex-ключ!"
        val json = """
            {
              "status": "active",
              "user": { "username": "demo", "expires_at": "2030-01-01T00:00:00" },
              "server": { "host": "bobrdobr.su", "app_version": "1.5.0" },
              "connections": [],
              "ws_bypass": {
                "enabled": true,
                "mode": "yc-apigw",
                "ws_url": "wss://gw-id.apigw.yandexcloud.net/ws",
                "auth_secret": "$rawSecret",
                "sni": "bobrdobr.su",
                "no_dtls": false,
                "mtu": 1320,
                "max_raw_chunk_bytes": 22528,
                "ping_interval_sec": 35,
                "rotate_ttl_sec": 3120,
                "reconnect_grace_sec": 60,
                "coalesce_ms": 5,
                "min_frame_gap_ms": 8
              }
            }
        """.trimIndent()

        val info = SubscriptionParser.parse(json, "https://bobrdobr.su/api/v1/sub/tok")
        assertNull(info.wsBypassError)
        val cfg = info.wsBypass
        assertTrue(cfg.enabled)
        assertEquals("yc-apigw", cfg.mode)
        assertEquals("wss://gw-id.apigw.yandexcloud.net/ws", cfg.wsUrl)
        assertEquals(rawSecret, cfg.authSecret)
        assertEquals("bobrdobr.su", cfg.sni)
        // TCP-only must be enforced when WS bypass is active even if server sent no_dtls=false.
        assertTrue(cfg.noDtls)
        assertEquals(1320, cfg.mtu)
        assertEquals(22528, cfg.maxRawChunkBytes)
        assertEquals(35, cfg.pingIntervalSec)
        assertEquals(3120, cfg.rotateTtlSec)
        assertEquals(60, cfg.reconnectGraceSec)
        assertEquals(5, cfg.coalesceMs)
        assertEquals(8, cfg.minFrameGapMs)

        // Secret must never appear in toString().
        assertFalse(cfg.toString().contains(rawSecret))

        // Round-trip through encrypted storage JSON.
        val restored = WsBypassConfig.fromStorageJson(cfg.toStorageJson())
        assertEquals(cfg, restored)
    }

    @Test
    fun ycPacingDefaultsWhenSubscriptionOmitsBothFields() {
        val json = """
            {
              "status": "active",
              "user": { "username": "demo", "expires_at": "2030-01-01T00:00:00" },
              "server": { "host": "vpn.example.com", "app_version": "1.5.0" },
              "connections": [],
              "ws_bypass": {
                "enabled": true,
                "mode": "yc-apigw",
                "ws_url": "wss://ws.example.com/ws",
                "auth_secret": "test-only-subscription-secret"
              }
            }
        """.trimIndent()
        val info = SubscriptionParser.parse(json, "https://vpn.example.com/api/v1/sub/test")
        assertNull(info.wsBypassError)
        assertTrue(info.wsBypass.enabled)
        assertEquals(2, info.wsBypass.coalesceMs)
        assertEquals(4, info.wsBypass.minFrameGapMs)
    }

    @Test
    fun rawWsModeUsesZeroPacingDefaultsAnd32KiBChunk() {
        val secret = "raw-ws-utf8-secret-012345"
        val json = """
            {
              "status": "active",
              "user": { "username": "demo", "expires_at": "2030-01-01T00:00:00" },
              "server": { "host": "vpn.example.com", "app_version": "1.5.0" },
              "connections": [],
              "ws_bypass": {
                "enabled": true,
                "mode": "ws-rfc6455",
                "ws_url": "wss://ws.example.com/ws",
                "auth_secret": "$secret"
              }
            }
        """.trimIndent()

        val info = SubscriptionParser.parse(json, "https://vpn.example.com/api/v1/sub/tok")
        assertNull(info.wsBypassError)
        val cfg = info.wsBypass
        assertTrue(cfg.enabled)
        assertEquals("ws-rfc6455", cfg.mode)
        assertEquals("vpn.example.com", cfg.sni) // fallback to server.host
        assertEquals(32768, cfg.maxRawChunkBytes)
        assertEquals(0, cfg.coalesceMs)
        assertEquals(0, cfg.minFrameGapMs)
        assertTrue(cfg.noDtls)
    }

    @Test
    fun invalidValuesFailSafelyWithoutLeakingSecret() {
        val shortSecret = "tiny_secret_1"
        val longSecret = "valid-secret-value-at-least-16-bytes"

        val cases = listOf(
            // ws:// rejected in prod
            """{"enabled":true,"mode":"yc-apigw","ws_url":"ws://gw.example.com/ws","auth_secret":"$longSecret","sni":"vpn.example.com"}""" to longSecret,
            // short secret (< 16 UTF-8 bytes)
            """{"enabled":true,"mode":"yc-apigw","ws_url":"wss://gw.example.com/ws","auth_secret":"$shortSecret","sni":"vpn.example.com"}""" to shortSecret,
            // chunk > 22528 in yc-apigw
            """{"enabled":true,"mode":"yc-apigw","ws_url":"wss://gw.example.com/ws","auth_secret":"$longSecret","sni":"vpn.example.com","max_raw_chunk_bytes":24576}""" to longSecret,
            // unsupported mode
            """{"enabled":true,"mode":"quic-magic","ws_url":"wss://gw.example.com/ws","auth_secret":"$longSecret","sni":"vpn.example.com"}""" to longSecret,
            // negative min_frame_gap_ms
            """{"enabled":true,"mode":"yc-apigw","ws_url":"wss://gw.example.com/ws","auth_secret":"$longSecret","sni":"vpn.example.com","min_frame_gap_ms":-1}""" to longSecret
        )

        for ((wsJson, secretToHide) in cases) {
            val fullJson = """
                {
                  "status": "active",
                  "user": { "username": "demo", "expires_at": "2030-01-01T00:00:00" },
                  "server": { "host": "vpn.example.com", "app_version": "1.5.0" },
                  "connections": [],
                  "ws_bypass": $wsJson
                }
            """.trimIndent()

            val info = SubscriptionParser.parse(fullJson, "https://vpn.example.com/api/v1/sub/tok")
            assertFalse("Expected disabled on invalid payload: $wsJson", info.wsBypass.enabled)
            assertNotNull("Expected validation error for: $wsJson", info.wsBypassError)
            assertFalse("Secret leaked in error message!", info.wsBypassError!!.contains(secretToHide))
        }
    }
}
