package org.bobrdobr.vpn.core.service

import org.bobrdobr.vpn.core.model.TunnelConfig
import org.bobrdobr.vpn.core.model.VpnProtocol
import org.bobrdobr.vpn.core.model.VpnState
import org.json.JSONObject

internal fun TunnelConfig.usesYcStream(): Boolean = isWsBypassEnabled() &&
    JSONObject(rawConfigJson).optString("ws_mode").ifEmpty { "yc-apigw" } == "yc-apigw"

// A native RECONNECTING event from Go means that the old CSTP stream ended.
// Never convert an ordinary disconnect, failed start or Stop into a new session.
internal fun shouldRestartWsTunnel(
    previous: VpnState,
    event: VpnState,
    requested: TunnelConfig?,
    stopped: Boolean
): Boolean = !stopped && previous is VpnState.Connected && previous.protocol == VpnProtocol.OPENCONNECT &&
    event is VpnState.Reconnecting && event.protocol == VpnProtocol.OPENCONNECT && requested?.usesYcStream() == true
