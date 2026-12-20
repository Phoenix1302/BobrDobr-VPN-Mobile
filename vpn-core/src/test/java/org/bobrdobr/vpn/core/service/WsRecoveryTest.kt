package org.bobrdobr.vpn.core.service

import org.bobrdobr.vpn.core.model.TunnelConfig
import org.bobrdobr.vpn.core.model.VpnProtocol
import org.bobrdobr.vpn.core.model.VpnState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WsRecoveryTest {
    private val oc = VpnProtocol.OPENCONNECT
    private val connected = VpnState.Connected(oc)
    private val recovery = VpnState.Reconnecting(oc)
    private val legacy = TunnelConfig(protocol = oc, rawConfigJson = """{"ws_bypass":true}""")

    @Test fun onlyCurrentConnectedYcStreamCanRestart() {
        assertTrue(shouldRestartWsTunnel(connected, recovery, legacy, false))
        val yc = legacy.copy(rawConfigJson = """{"ws_bypass":true,"ws_mode":"yc-apigw"}""")
        assertTrue(shouldRestartWsTunnel(connected, recovery, yc, false))
        assertFalse(shouldRestartWsTunnel(connected, VpnState.Disconnected, yc, false))
        assertFalse(shouldRestartWsTunnel(VpnState.Connecting(oc), recovery, yc, false))
        assertFalse(shouldRestartWsTunnel(recovery, recovery, yc, false))
        assertFalse(shouldRestartWsTunnel(connected, recovery, yc, true))
        assertFalse(shouldRestartWsTunnel(VpnState.Disconnecting(oc), recovery, null, false))
    }

    @Test fun directAndRawKeepExistingReconnectPolicy() {
        val raw = legacy.copy(rawConfigJson = """{"ws_bypass":true,"ws_mode":"ws-rfc6455"}""")
        assertFalse(shouldRestartWsTunnel(connected, recovery, raw, false))
        assertFalse(shouldRestartWsTunnel(connected, recovery, legacy.withWsBypass(false), false))
        assertFalse(shouldRestartWsTunnel(connected, VpnState.Reconnecting(VpnProtocol.WIREGUARD), legacy, false))
    }
}
