package org.bobrdobr.vpn.core.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelConfigAutoBypassTest {

    @Test
    fun roundTripSerializationPreservesAutoBypassAndDirectMtu() {
        val rawJson = JSONObject().apply {
            put("host", "vpn.example.com")
            put("original_host", "vpn.example.com")
            put("tls_sni", "vpn.example.com")
            put("ws_bypass", true)
            put("ws_url", "wss://gw.example.com/ws")
            put("ws_auth_secret", "secret-token-16bytes!")
            put("no_dtls", true)
        }.toString()

        val original = TunnelConfig(
            id = "oc-1",
            serverName = "Test OC",
            protocol = VpnProtocol.OPENCONNECT,
            mtu = TunnelConfig.WS_BYPASS_MTU,
            serverAddress = "vpn.example.com",
            serverPort = 443,
            rawConfigJson = rawJson,
            autoBypassEnabled = true,
            directMtu = 1400
        )

        val restored = TunnelConfig.fromJson(original.toJson())
        assertTrue(restored.autoBypassEnabled)
        assertEquals(1400, restored.directMtu)
        assertEquals(TunnelConfig.WS_BYPASS_MTU, restored.mtu)
        assertTrue(restored.isWsBypassEnabled())
        assertTrue(restored.isWsBypassConfigured())
    }

    @Test
    fun withWsBypassTogglesBetweenBypassAndDirectCleanly() {
        val rawJson = JSONObject().apply {
            put("host", "198.51.100.10")
            put("original_host", "vpn.example.com")
            put("tls_sni", "vpn.example.com")
            put("ws_bypass", true)
            put("ws_url", "wss://gw.example.com/ws")
            put("ws_auth_secret", "secret-token-16bytes!")
            put("ws_sni", "bypass.example.com")
            put("ws_mtu", 1312)
            put("ws_resolved_ip", "203.0.113.5")
            put("no_dtls", true)
        }.toString()

        val bypassCfg = TunnelConfig(
            protocol = VpnProtocol.OPENCONNECT,
            mtu = TunnelConfig.WS_BYPASS_MTU,
            serverAddress = "198.51.100.10",
            serverPort = 8443,
            rawConfigJson = rawJson,
            autoBypassEnabled = true,
            directMtu = 1380
        )

        val directCfg = bypassCfg.withWsBypass(false)
        assertFalse(directCfg.isWsBypassEnabled())
        assertTrue(directCfg.isWsBypassConfigured())
        assertTrue(directCfg.autoBypassEnabled)
        assertEquals(1380, directCfg.mtu)
        assertEquals(1380, directCfg.directMtu)
        assertEquals("198.51.100.10", directCfg.serverAddress)

        val directJson = JSONObject(directCfg.rawConfigJson)
        assertFalse(directJson.getBoolean("ws_bypass"))
        assertFalse(directJson.getBoolean("no_dtls"))
        assertFalse(directJson.has("ws_resolved_ip"))
        assertEquals("198.51.100.10", directJson.getString("host"))

        val endpoint = directCfg.extractDirectEndpoint()
        assertNotNull(endpoint)
        assertEquals(Triple("198.51.100.10", 8443, "vpn.example.com"), endpoint)

        val backToBypass = directCfg.withWsBypass(true)
        assertTrue(backToBypass.isWsBypassEnabled())
        assertEquals(1312, backToBypass.mtu)
        assertEquals(1380, backToBypass.directMtu)
        assertTrue(JSONObject(backToBypass.rawConfigJson).getBoolean("no_dtls"))
        assertEquals("bypass.example.com", JSONObject(backToBypass.rawConfigJson).getString("tls_sni"))
        assertEquals(endpoint, backToBypass.extractDirectEndpoint())

        val restoredAgain = backToBypass.withWsBypass(false)
        assertEquals("vpn.example.com", JSONObject(restoredAgain.rawConfigJson).getString("tls_sni"))
    }

    @Test
    fun implicitDirectSniAndTcpOnlySurviveReattach() {
        val config = TunnelConfig(protocol = VpnProtocol.OPENCONNECT, serverAddress = "vpn.example.com",
            rawConfigJson = """{"ws_sni":"gateway.example.com","no_dtls":true}""")
        val bypass = config.withWsBypass(true)
        assertEquals("vpn.example.com", bypass.extractDirectEndpoint()?.third)
        val restored = JSONObject(bypass.withWsBypass(false).rawConfigJson)
        assertFalse(restored.has("tls_sni"))
        assertTrue(restored.getBoolean("no_dtls"))
    }

    @Test
    fun isWsBypassConfiguredRejectsShortSecretAndInsecureUrl() {
        val shortCfg = TunnelConfig(
            protocol = VpnProtocol.OPENCONNECT,
            rawConfigJson = JSONObject().apply {
                put("ws_url", "wss://gw.example.com/ws")
                put("ws_auth_secret", "short-secret")
            }.toString()
        )
        assertFalse(shortCfg.isWsBypassConfigured())

        val insecureCfg = TunnelConfig(
            protocol = VpnProtocol.OPENCONNECT,
            rawConfigJson = JSONObject().apply {
                put("ws_url", "ws://gw.example.com/ws")
                put("ws_auth_secret", "secret-token-16bytes!")
            }.toString()
        )
        assertFalse(insecureCfg.isWsBypassConfigured())
    }
}
