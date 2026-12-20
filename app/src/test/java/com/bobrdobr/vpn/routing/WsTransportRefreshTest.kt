package com.bobrdobr.vpn.routing

import com.bobrdobr.vpn.subscription.WsBypassConfig
import org.bobrdobr.vpn.core.model.TunnelConfig
import org.bobrdobr.vpn.core.model.VpnProtocol
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WsTransportRefreshTest {
    private val profile = TunnelConfig(protocol = VpnProtocol.OPENCONNECT, serverAddress = "vpn.example",
        rawConfigJson = """{"no_dtls":true}""", autoBypassEnabled = true)
    private val gateway = WsBypassConfig(enabled = true, wsUrl = "wss://one.example/ws",
        authSecret = "test-subscription-value", sni = "inner.example")

    @Test fun rotationThenRevocationUsesFreshSnapshot() {
        val old = TunnelConfigAssembler.applyWsConfig(profile, true, gateway)
        val updated = gateway.copy(wsUrl = "wss://two.example/ws", authSecret = "updated-subscription-value")
        val next = TunnelConfigAssembler.applyWsConfig(old, true, updated)
        val json = JSONObject(next.rawConfigJson)
        assertEquals(updated.wsUrl, json.getString("ws_url"))
        assertEquals(updated.authSecret, json.getString("ws_auth_secret"))
        assertEquals("vpn.example", next.extractDirectEndpoint()?.third)
        val disabled = TunnelConfigAssembler.applyWsConfig(next, true, WsBypassConfig())
        assertFalse(disabled.isWsBypassEnabled())
        assertFalse(disabled.isWsBypassConfigured())
        assertTrue(JSONObject(disabled.rawConfigJson).getBoolean("no_dtls"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun requiredBypassCannotDowngradeToDirect() {
        TunnelConfigAssembler.applyWsConfig(profile.copy(autoBypassEnabled = false), true, WsBypassConfig())
    }
}
