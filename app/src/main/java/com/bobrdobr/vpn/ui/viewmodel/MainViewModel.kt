package com.bobrdobr.vpn.ui.viewmodel

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.VpnService
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bobrdobr.vpn.network.BypassMode
import com.bobrdobr.vpn.network.BypassOfferReason
import com.bobrdobr.vpn.network.NetworkAccessDetector
import com.bobrdobr.vpn.network.NetworkEnvState
import com.bobrdobr.vpn.network.NetworkProbeResult
import com.bobrdobr.vpn.repository.ServerRepository
import com.bobrdobr.vpn.split.SplitTunnelManager
import com.bobrdobr.vpn.subscription.SubscriptionManager
import com.bobrdobr.vpn.subscription.SubscriptionStatus
import com.bobrdobr.vpn.subscription.WsBypassConfig
import com.bobrdobr.vpn.subscription.canConnect
import com.bobrdobr.vpn.ui.model.ServerProfile
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.bobrdobr.vpn.core.model.TunnelStats
import org.bobrdobr.vpn.core.model.VpnProtocol
import org.bobrdobr.vpn.core.model.VpnState
import org.bobrdobr.vpn.core.service.VpnTunnelService

enum class NavigationTab(val title: String) {
    DASHBOARD("Главная"),
    SERVERS("Серверы"),
    SUBSCRIPTION("Подписка"),
    SETTINGS("Настройки"),
    SPLIT_TUNNEL("Раздельное туннелирование"),
    DIAGNOSTICS("Отладка и диагностика")
}

class MainViewModel : ViewModel() {

    companion object {
        const val PREFS_NAME = "bobrdobr_vpn_prefs"
        const val KEY_BYPASS_ENABLED = "key_bypass_enabled"
        const val KEY_BYPASS_SUBNETS = "key_bypass_subnets"
        const val KEY_SELECTED_SERVER_ID = "key_selected_server_id"
        const val KEY_KILL_SWITCH = "key_kill_switch_enabled"
        const val KEY_AUTO_CONNECT = "key_auto_connect_enabled"
        const val KEY_SELECTED_DNS = "key_selected_dns"
        const val KEY_WS_BYPASS_ENABLED = "key_ws_bypass_enabled"
        const val KEY_BYPASS_MODE = "key_bypass_mode"
        const val DEFAULT_BYPASS_SUBNETS = ""

        val EMPTY_SERVER = ServerProfile(
            id = "none",
            name = "Шлюз не выбран",
            location = "Не настроено",
            countryCode = "XX",
            flagEmoji = "⚡",
            protocol = VpnProtocol.AMNEZIA_WG,
            serverAddress = "",
            serverPort = 0,
            pingMs = 0,
            loadPercent = 0
        )
    }

    // Tunnel and connection state directly from vpn-core
    val vpnState: StateFlow<VpnState> = VpnTunnelService.vpnState
    val tunnelStats: StateFlow<TunnelStats> = VpnTunnelService.tunnelStats

    // Current Navigation Tab
    private val _currentTab = MutableStateFlow(NavigationTab.DASHBOARD)
    val currentTab: StateFlow<NavigationTab> = _currentTab.asStateFlow()

    // Available Servers and Selected Server
    private val _servers = MutableStateFlow<List<ServerProfile>>(emptyList())
    val servers: StateFlow<List<ServerProfile>> = _servers.asStateFlow()

    private val _selectedServer = MutableStateFlow<ServerProfile>(EMPTY_SERVER)
    val selectedServer: StateFlow<ServerProfile> = _selectedServer.asStateFlow()

    // Settings state (defaults to false per user privacy & UX preference)
    private val _killSwitchEnabled = MutableStateFlow(false)
    val killSwitchEnabled: StateFlow<Boolean> = _killSwitchEnabled.asStateFlow()

    private val _autoConnectEnabled = MutableStateFlow(false)
    val autoConnectEnabled: StateFlow<Boolean> = _autoConnectEnabled.asStateFlow()

    private var prefs: SharedPreferences? = null

    private val _bypassEnabled = MutableStateFlow(false)
    val bypassEnabled: StateFlow<Boolean> = _bypassEnabled.asStateFlow()
    val bypassLocalEnabled: StateFlow<Boolean> get() = bypassEnabled

    private val _bypassSubnets = MutableStateFlow(DEFAULT_BYPASS_SUBNETS)
    val bypassSubnets: StateFlow<String> = _bypassSubnets.asStateFlow()

    private val _selectedDns = MutableStateFlow("DNS из конфигурации туннеля (по умолчанию)")
    val selectedDns: StateFlow<String> = _selectedDns.asStateFlow()

    // Bypass mode: AUTO (default), ON (always active), OFF (disabled).
    private val _bypassMode = MutableStateFlow(BypassMode.AUTO)
    val bypassMode: StateFlow<BypassMode> = _bypassMode.asStateFlow()

    // Temporary bypass activation within AUTO mode once user confirms switching.
    private val _bypassSessionActive = MutableStateFlow(false)

    // WS bypass configuration delivered by subscription (`ws_bypass` object in panel v1.5.0+).
    private val _wsBypassConfig = MutableStateFlow(WsBypassConfig())
    val wsBypassConfig: StateFlow<WsBypassConfig> = _wsBypassConfig.asStateFlow()

    private val _isWsBypassAvailable = MutableStateFlow(false)
    val isWsBypassAvailable: StateFlow<Boolean> = _isWsBypassAvailable.asStateFlow()

    private val _wsBypassConfigError = MutableStateFlow<String?>(null)
    val wsBypassConfigError: StateFlow<String?> = _wsBypassConfigError.asStateFlow()

    // Effective bypass flag consumed by UI locking/badges and TunnelConfigAssembler.
    private val _wsBypassEnabled = MutableStateFlow(false)
    val wsBypassEnabled: StateFlow<Boolean> = _wsBypassEnabled.asStateFlow()

    private val _networkEnvState = MutableStateFlow(NetworkEnvState.UNKNOWN)
    val networkEnvState: StateFlow<NetworkEnvState> = _networkEnvState.asStateFlow()

    private val _bypassOfferDialog = MutableStateFlow<BypassOfferReason?>(null)
    val bypassOfferDialog: StateFlow<BypassOfferReason?> = _bypassOfferDialog.asStateFlow()

    private val _noInternetDialog = MutableStateFlow(false)
    val noInternetDialog: StateFlow<Boolean> = _noInternetDialog.asStateFlow()
    private var manualConnectPending = false

    private var appContext: Context? = null
    private var lastProbeResult: NetworkProbeResult? = null
    private var probeJob: Job? = null
    private var hasRunStartupProbe = false
    private var declinedBypassForNetHandle: Long? = null
    private var pendingServerForOffer: ServerProfile? = null

    // Subscription status
    private val _isSubscribing = MutableStateFlow(false)
    val isSubscribing: StateFlow<Boolean> = _isSubscribing.asStateFlow()

    private val _subscriptionMessage = MutableStateFlow("")
    val subscriptionMessage: StateFlow<String> = _subscriptionMessage.asStateFlow()

    private val _subscriptionBlockedDialogState = MutableStateFlow<SubscriptionStatus?>(null)
    val subscriptionBlockedDialogState: StateFlow<SubscriptionStatus?> = _subscriptionBlockedDialogState.asStateFlow()

    fun dismissSubscriptionBlockedDialog() {
        _subscriptionBlockedDialogState.value = null
    }

    private var isRepoInitialized = false

    fun initRepository(context: Context) {
        appContext = context.applicationContext
        if (!isRepoInitialized) {
            val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = p
            _bypassEnabled.value = p.getBoolean(KEY_BYPASS_ENABLED, false)
            _bypassSubnets.value = p.getString(KEY_BYPASS_SUBNETS, DEFAULT_BYPASS_SUBNETS) ?: DEFAULT_BYPASS_SUBNETS
            _killSwitchEnabled.value = p.getBoolean(KEY_KILL_SWITCH, false)
            _autoConnectEnabled.value = p.getBoolean(KEY_AUTO_CONNECT, false)
            _selectedDns.value = p.getString(KEY_SELECTED_DNS, "DNS из конфигурации туннеля (по умолчанию)") ?: "DNS из конфигурации туннеля (по умолчанию)"

            // Migrate legacy boolean toggle -> triple BypassMode (AUTO default).
            val savedMode = p.getString(KEY_BYPASS_MODE, null)
            val resolvedMode = if (savedMode != null) {
                BypassMode.fromPref(savedMode)
            } else {
                val legacyOn = p.getBoolean(KEY_WS_BYPASS_ENABLED, false)
                val migrated = if (legacyOn) BypassMode.ON else BypassMode.AUTO
                p.edit().putString(KEY_BYPASS_MODE, migrated.prefValue).apply()
                migrated
            }
            val subManager = SubscriptionManager.getInstance(context)
            val initialWsBypass = subManager.getActiveWsBypassConfig()
            _wsBypassConfig.value = initialWsBypass
            _isWsBypassAvailable.value = initialWsBypass.enabled
            _wsBypassConfigError.value = subManager.subscriptionInfo.value.wsBypassError

            _bypassMode.value = resolvedMode
            _bypassSessionActive.value = false
            _wsBypassEnabled.value = initialWsBypass.enabled && (resolvedMode == BypassMode.ON)
        }
        if (isRepoInitialized) return
        isRepoInitialized = true
        val subManager = SubscriptionManager.getInstance(context)
        viewModelScope.launch {
            subManager.subscriptionInfo.collect { info ->
                _wsBypassConfig.value = info.wsBypass
                _isWsBypassAvailable.value = info.wsBypass.enabled
                _wsBypassConfigError.value = info.wsBypassError
                if (!info.wsBypass.enabled) {
                    _bypassSessionActive.value = false
                    _bypassOfferDialog.value = null
                    pendingServerForOffer = null
                }
                updateEffectiveBypassFlag(reconnectIfActive = false, context = appContext)
            }
        }
        val repo = ServerRepository.getInstance(context)
        viewModelScope.launch {
            repo.allServers.collect { list ->
                _servers.value = list
                if (list.isNotEmpty()) {
                    val savedServerId = prefs?.getString(KEY_SELECTED_SERVER_ID, null)
                    val currentId = _selectedServer.value.id

                    val eligibleList = if (_wsBypassEnabled.value) {
                        list.filter { it.protocol == VpnProtocol.OPENCONNECT }
                    } else {
                        list
                    }

                    val targetServer = if (eligibleList.isEmpty()) {
                        EMPTY_SERVER
                    } else if (currentId != "none" && eligibleList.any { it.id == currentId }) {
                        eligibleList.first { it.id == currentId }
                    } else if (!savedServerId.isNullOrBlank() && eligibleList.any { it.id == savedServerId }) {
                        eligibleList.first { it.id == savedServerId }
                    } else {
                        eligibleList.first()
                    }
                    _selectedServer.value = targetServer

                    // Run one non-blocking startup probe in AUTO mode when tunnel is inactive and bypass is available.
                    val appCtx = appContext
                    if (!hasRunStartupProbe && appCtx != null && _isWsBypassAvailable.value && _bypassMode.value == BypassMode.AUTO && !isTunnelActive()) {
                        hasRunStartupProbe = true
                        runNetworkProbe(appCtx, showOfferOnRestricted = false)
                    }
                } else {
                    _selectedServer.value = EMPTY_SERVER
                }
            }
        }

        // Observe tunnel errors & disconnects for AUTO bypass recovery without slowing normal connects.
        viewModelScope.launch {
            var prevState: VpnState = vpnState.value
            vpnState.collect { state ->
                val wasManualConnect = manualConnectPending
                if (state !is VpnState.Connecting) manualConnectPending = false
                if (state is VpnState.Disconnected && prevState !is VpnState.Disconnected) {
                    if (_bypassMode.value == BypassMode.AUTO && _bypassSessionActive.value) {
                        _bypassSessionActive.value = false
                        updateEffectiveBypassFlag(reconnectIfActive = false, context = appContext)
                    }
                }
                if (state is VpnState.Error && state != prevState && shouldProbeAfterError(state)) {
                    val appCtx = appContext
                    if (appCtx != null) {
                        val canOfferBypass = _isWsBypassAvailable.value && _bypassMode.value == BypassMode.AUTO &&
                            !_wsBypassEnabled.value && hasOpenConnectServer()
                        if (canOfferBypass) {
                            runNetworkProbe(appCtx, showOfferOnRestricted = true, notifyIfOffline = wasManualConnect)
                        } else if (wasManualConnect) {
                            ensureInternetForConnection(appCtx, afterConnectFailure = true)
                        }
                    }
                }
                prevState = state
            }
        }

        // Keep UI bypass indicator synchronized with automatic transport switches in VpnTunnelService.
        viewModelScope.launch {
            VpnTunnelService.isWsBypassActive.collect { activeBypass ->
                if (_bypassMode.value == BypassMode.AUTO && isTunnelActive()) {
                    if (_bypassSessionActive.value != activeBypass || _wsBypassEnabled.value != activeBypass) {
                        _bypassSessionActive.value = activeBypass
                        _wsBypassEnabled.value = activeBypass
                    }
                }
            }
        }
    }

    private fun hasOpenConnectServer(): Boolean {
        return _servers.value.any { it.protocol == VpnProtocol.OPENCONNECT }
    }

    private fun shouldProbeAfterError(err: VpnState.Error): Boolean {
        val msg = err.message.lowercase()
        val nonNetworkMarkers = listOf(
            "authentication failed",
            "неверный пароль",
            "invalid credentials",
            "401",
            "403",
            "revoked",
            "expired",
            "blocked"
        )
        return nonNetworkMarkers.none { msg.contains(it) }
    }

    private fun runNetworkProbe(context: Context, showOfferOnRestricted: Boolean, notifyIfOffline: Boolean = false) {
        if (isTunnelActive()) return
        if (_servers.value.isEmpty()) return
        val stateAtStart = vpnState.value
        probeJob?.cancel()
        probeJob = viewModelScope.launch {
            _networkEnvState.value = NetworkEnvState.CHECKING
            val result = NetworkAccessDetector.probe(context, _servers.value, _selectedServer.value)
            lastProbeResult = result
            _networkEnvState.value = result.state
            // An old probe must not open a dialog over a newer connection attempt.
            if (showOfferOnRestricted && (manualConnectPending || vpnState.value !== stateAtStart)) return@launch
            if (notifyIfOffline && result.state == NetworkEnvState.OFFLINE) {
                ensureInternetForConnection(context, afterConnectFailure = true)
            }
            if (result.state == NetworkEnvState.NORMAL) {
                declinedBypassForNetHandle = null
                if (_bypassMode.value == BypassMode.AUTO && _bypassSessionActive.value && !isTunnelActive()) {
                    _bypassSessionActive.value = false
                    updateEffectiveBypassFlag(reconnectIfActive = false, context = context)
                }
            }
            if (showOfferOnRestricted &&
                result.state == NetworkEnvState.RESTRICTED &&
                _isWsBypassAvailable.value &&
                _bypassMode.value == BypassMode.AUTO &&
                !_wsBypassEnabled.value &&
                hasOpenConnectServer() &&
                _bypassOfferDialog.value == null
            ) {
                pendingServerForOffer = _selectedServer.value
                _bypassOfferDialog.value = BypassOfferReason.AFTER_FAILURE
            }
        }
    }

    fun recheckNetworkEnvironment(context: Context) {
        if (_isWsBypassAvailable.value && _bypassMode.value == BypassMode.AUTO && !isTunnelActive() && _servers.value.isNotEmpty()) {
            declinedBypassForNetHandle = null
            runNetworkProbe(context.applicationContext, showOfferOnRestricted = false)
        }
    }

    private fun shouldOfferBypassFromCache(context: Context): Boolean {
        if (!_isWsBypassAvailable.value || _bypassMode.value != BypassMode.AUTO || _wsBypassEnabled.value) return false
        if (!hasOpenConnectServer()) return false
        val currentHandle = NetworkAccessDetector.getActivePhysicalNetworkHandle(context)
        val cached = lastProbeResult ?: return false
        if (!cached.isFreshFor(currentHandle)) return false
        if (cached.state != NetworkEnvState.RESTRICTED) return false
        return declinedBypassForNetHandle != currentHandle
    }

    fun acceptBypassOffer(context: Context, launchVpnPrepare: ((Intent) -> Unit)? = null) {
        if (!_isWsBypassAvailable.value) {
            pendingServerForOffer = null
            _bypassOfferDialog.value = null
            Toast.makeText(context, "Резервный канал недоступен для текущей подписки", Toast.LENGTH_SHORT).show()
            return
        }
        val targetCandidate = pendingServerForOffer ?: _selectedServer.value
        pendingServerForOffer = null
        _bypassOfferDialog.value = null
        if (!ensureInternetForConnection(context)) return

        _bypassSessionActive.value = true
        _wsBypassEnabled.value = true

        val openConnectTarget = if (targetCandidate.protocol == VpnProtocol.OPENCONNECT && targetCandidate != EMPTY_SERVER) {
            targetCandidate
        } else {
            _servers.value.firstOrNull { it.protocol == VpnProtocol.OPENCONNECT } ?: EMPTY_SERVER
        }
        if (openConnectTarget == EMPTY_SERVER) {
            _bypassSessionActive.value = false
            _wsBypassEnabled.value = (_bypassMode.value == BypassMode.ON)
            Toast.makeText(context, "Нет доступных профилей OpenConnect для режима обхода", Toast.LENGTH_SHORT).show()
            return
        }
        _selectedServer.value = openConnectTarget
        prefs?.edit()?.putString(KEY_SELECTED_SERVER_ID, openConnectTarget.id)?.apply()

        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null && launchVpnPrepare != null) {
            launchVpnPrepare(prepareIntent)
        } else {
            startTunnel(context, manual = true)
        }
    }

    fun onBypassVpnPrepareCancelled() {
        if (_bypassMode.value == BypassMode.AUTO && _bypassSessionActive.value && !isTunnelActive()) {
            _bypassSessionActive.value = false
            updateEffectiveBypassFlag(reconnectIfActive = false, context = appContext)
        }
    }

    fun declineBypassOffer(context: Context, launchVpnPrepare: ((Intent) -> Unit)? = null) {
        val reason = _bypassOfferDialog.value
        val targetCandidate = pendingServerForOffer
        pendingServerForOffer = null
        _bypassOfferDialog.value = null
        declinedBypassForNetHandle = NetworkAccessDetector.getActivePhysicalNetworkHandle(context)

        if (reason == BypassOfferReason.PRECHECK) {
            if (!ensureInternetForConnection(context)) return
            if (targetCandidate != null && targetCandidate != EMPTY_SERVER) {
                _selectedServer.value = targetCandidate
                prefs?.edit()?.putString(KEY_SELECTED_SERVER_ID, targetCandidate.id)?.apply()
            }
            val prepareIntent = VpnService.prepare(context)
            if (prepareIntent != null && launchVpnPrepare != null) {
                launchVpnPrepare(prepareIntent)
            } else {
                startTunnel(context, manual = true)
            }
        }
    }

    fun setNavigationTab(tab: NavigationTab) {
        _currentTab.value = tab
    }

    fun isTunnelActive(): Boolean {
        return when (vpnState.value) {
            is VpnState.Connected, is VpnState.Connecting, is VpnState.Reconnecting -> true
            else -> false
        }
    }

    fun selectServer(server: ServerProfile, context: Context? = null) {
        if (_wsBypassEnabled.value && server.protocol != VpnProtocol.OPENCONNECT) {
            context?.let {
                Toast.makeText(it, "В режиме обхода доступен только протокол OpenConnect", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val prevServer = _selectedServer.value
        _selectedServer.value = server
        prefs?.edit()?.putString(KEY_SELECTED_SERVER_ID, server.id)?.apply()
        if (context != null && prevServer.id != server.id && isTunnelActive()) {
            org.bobrdobr.vpn.core.logger.DebugLogger.i("MainViewModel", "Active tunnel detected while switching to '${server.name}'. Reconnecting...")
            startTunnel(context, manual = false)
        }
    }

    fun connectToServer(context: Context, server: ServerProfile, launchVpnPrepare: ((Intent) -> Unit)? = null) {
        if (!ensureInternetForConnection(context)) return
        if (_wsBypassEnabled.value && server.protocol != VpnProtocol.OPENCONNECT) {
            Toast.makeText(context, "В режиме обхода доступен только протокол OpenConnect", Toast.LENGTH_SHORT).show()
            return
        }
        if (shouldOfferBypassFromCache(context)) {
            pendingServerForOffer = server
            _bypassOfferDialog.value = BypassOfferReason.PRECHECK
            return
        }
        _selectedServer.value = server
        prefs?.edit()?.putString(KEY_SELECTED_SERVER_ID, server.id)?.apply()
        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null && launchVpnPrepare != null) {
            launchVpnPrepare(prepareIntent)
        } else {
            startTunnel(context, manual = true)
        }
    }

    fun setBypassMode(mode: BypassMode, context: Context) {
        _bypassMode.value = mode
        _bypassSessionActive.value = false
        _bypassOfferDialog.value = null
        declinedBypassForNetHandle = null
        prefs?.edit()
            ?.putString(KEY_BYPASS_MODE, mode.prefValue)
            ?.putBoolean(KEY_WS_BYPASS_ENABLED, mode == BypassMode.ON)
            ?.apply()

        updateEffectiveBypassFlag(reconnectIfActive = true, context = context)

        if (mode == BypassMode.AUTO && _isWsBypassAvailable.value && !isTunnelActive() && _servers.value.isNotEmpty()) {
            runNetworkProbe(context.applicationContext, showOfferOnRestricted = false)
        } else if (mode != BypassMode.AUTO || !_isWsBypassAvailable.value) {
            probeJob?.cancel()
            _networkEnvState.value = NetworkEnvState.UNKNOWN
        }
    }

    private fun updateEffectiveBypassFlag(reconnectIfActive: Boolean, context: Context?) {
        val available = _isWsBypassAvailable.value
        val enabled = available && (
            (_bypassMode.value == BypassMode.ON) ||
                (_bypassMode.value == BypassMode.AUTO && _bypassSessionActive.value)
            )
        _wsBypassEnabled.value = enabled

        if (enabled) {
            val openConnectServers = _servers.value.filter { it.protocol == VpnProtocol.OPENCONNECT }
            val current = _selectedServer.value
            if (current == EMPTY_SERVER || current.protocol != VpnProtocol.OPENCONNECT) {
                val target = openConnectServers.firstOrNull() ?: EMPTY_SERVER
                _selectedServer.value = target
                if (target != EMPTY_SERVER) {
                    prefs?.edit()?.putString(KEY_SELECTED_SERVER_ID, target.id)?.apply()
                }
            }
            if (reconnectIfActive && context != null && isTunnelActive()) {
                if (_selectedServer.value != EMPTY_SERVER && _selectedServer.value.protocol == VpnProtocol.OPENCONNECT) {
                    startTunnel(context, manual = false)
                } else {
                    VpnTunnelService.stop(context)
                }
            }
        } else {
            if (_selectedServer.value == EMPTY_SERVER && _servers.value.isNotEmpty()) {
                _selectedServer.value = _servers.value.first()
            }
            if (reconnectIfActive && context != null) {
                restartTunnelIfActive(context)
            }
        }
    }

    fun restartTunnelIfActive(context: Context) {
        if (isTunnelActive() && _selectedServer.value != EMPTY_SERVER && _selectedServer.value.serverAddress.isNotBlank()) {
            org.bobrdobr.vpn.core.logger.DebugLogger.i("MainViewModel", "Tunnel restart requested with updated routing parameters...")
            startTunnel(context, manual = false)
        }
    }

    fun addCustomServer(context: Context, server: ServerProfile) {
        val repo = ServerRepository.getInstance(context)
        repo.addCustomServer(server)
        _selectedServer.value = server
        prefs?.edit()?.putString(KEY_SELECTED_SERVER_ID, server.id)?.apply()
    }

    fun removeServer(context: Context, id: String) {
        val repo = ServerRepository.getInstance(context)
        repo.removeServer(id)
        if (_selectedServer.value.id == id) {
            prefs?.edit()?.remove(KEY_SELECTED_SERVER_ID)?.apply()
        }
    }

    fun clearSubscription(context: Context) {
        val subManager = SubscriptionManager.getInstance(context)
        subManager.clearSubscription()
        _subscriptionMessage.value = "Подписка отключена"
    }

    fun toggleKillSwitch(enabled: Boolean, context: Context? = null) {
        _killSwitchEnabled.value = enabled
        prefs?.edit()?.putBoolean(KEY_KILL_SWITCH, enabled)?.apply()
        context?.let { restartTunnelIfActive(it) }
    }

    fun toggleAutoConnect(enabled: Boolean) {
        _autoConnectEnabled.value = enabled
        prefs?.edit()?.putBoolean(KEY_AUTO_CONNECT, enabled)?.apply()
    }

    fun toggleBypass(enabled: Boolean, context: Context? = null) {
        _bypassEnabled.value = enabled
        prefs?.edit()?.putBoolean(KEY_BYPASS_ENABLED, enabled)?.apply()
        context?.let { restartTunnelIfActive(it) }
    }

    fun toggleBypassLocal(enabled: Boolean, context: Context? = null) {
        toggleBypass(enabled, context)
    }

    fun setBypassSubnets(subnets: String, context: Context? = null) {
        _bypassSubnets.value = subnets
        prefs?.edit()?.putString(KEY_BYPASS_SUBNETS, subnets)?.apply()
        context?.let { restartTunnelIfActive(it) }
    }

    fun setDns(dns: String, context: Context? = null) {
        _selectedDns.value = dns
        prefs?.edit()?.putString(KEY_SELECTED_DNS, dns)?.apply()
        context?.let { restartTunnelIfActive(it) }
    }

    /**
     * Connect or disconnect VPN, requesting Android VpnService permissions if needed.
     */
    fun toggleVpn(context: Context, launchVpnPrepare: (Intent) -> Unit) {
        when (vpnState.value) {
            is VpnState.Connected, is VpnState.Connecting, is VpnState.Reconnecting -> {
                manualConnectPending = false
                VpnTunnelService.stop(context)
            }
            is VpnState.Disconnected, is VpnState.Error -> {
                if (!ensureInternetForConnection(context)) return
                if (_selectedServer.value == EMPTY_SERVER || _selectedServer.value.serverAddress.isBlank()) {
                    Toast.makeText(context, "Сначала добавьте шлюз или активируйте подписку", Toast.LENGTH_SHORT).show()
                    return
                }

                // Check subscription status if selected server is from subscription
                if (_selectedServer.value.isFromSubscription) {
                    val subManager = SubscriptionManager.getInstance(context)
                    val currentStatus = subManager.subscriptionInfo.value.currentStatus
                    if (!currentStatus.canConnect) {
                        _subscriptionBlockedDialogState.value = currentStatus
                        return
                    }
                }

                if (shouldOfferBypassFromCache(context)) {
                    pendingServerForOffer = _selectedServer.value
                    _bypassOfferDialog.value = BypassOfferReason.PRECHECK
                    return
                }

                val prepareIntent = VpnService.prepare(context)
                if (prepareIntent != null) {
                    launchVpnPrepare(prepareIntent)
                } else {
                    startTunnel(context, manual = true)
                }
            }
            is VpnState.Disconnecting -> {}
        }
    }

    /**
     * Start VPN service directly once permissions are granted.
     * Enforces DNS servers from config (for server-side domain routing) with fallback.
     */
    fun connectDirectly(context: Context) {
        // The network can disappear while the system VPN consent dialog is open.
        if (!ensureInternetForConnection(context)) {
            onBypassVpnPrepareCancelled()
            return
        }
        startTunnel(context, manual = true)
    }

    private fun startTunnel(context: Context, manual: Boolean) {
        if (_selectedServer.value == EMPTY_SERVER || _selectedServer.value.serverAddress.isBlank()) {
            Toast.makeText(context, "Выберите шлюз или подключите подписку", Toast.LENGTH_SHORT).show()
            return
        }

        if (_wsBypassEnabled.value && _selectedServer.value.protocol != VpnProtocol.OPENCONNECT) {
            Toast.makeText(context, "В режиме обхода доступен только протокол OpenConnect", Toast.LENGTH_SHORT).show()
            return
        }

        // Check subscription status if selected server is from subscription
        if (_selectedServer.value.isFromSubscription) {
            val subManager = SubscriptionManager.getInstance(context)
            val currentStatus = subManager.subscriptionInfo.value.currentStatus
            if (!currentStatus.canConnect) {
                _subscriptionBlockedDialogState.value = currentStatus
                return
            }
        }

        val wsCfg = SubscriptionManager.getInstance(context).getActiveWsBypassConfig()
        val required = _bypassMode.value == BypassMode.ON
        if (required && (!wsCfg.enabled || _selectedServer.value.protocol != VpnProtocol.OPENCONNECT)) {
            Toast.makeText(context, "Для этого подключения недоступен обязательный резервный канал", Toast.LENGTH_SHORT).show()
            return
        }
        val effectiveWsBypass = required || (wsCfg.enabled && _wsBypassEnabled.value)
        val effectiveAutoBypass = _bypassMode.value == BypassMode.AUTO

        val config = com.bobrdobr.vpn.routing.TunnelConfigAssembler.assemble(
            context = context,
            profile = _selectedServer.value,
            bypassEnabled = _bypassEnabled.value,
            bypassSubnetsRaw = _bypassSubnets.value,
            fallbackDnsSelection = _selectedDns.value,
            killSwitchEnabled = _killSwitchEnabled.value,
            wsBypassEnabled = effectiveWsBypass,
            autoBypassEnabled = effectiveAutoBypass,
            wsBypassConfig = wsCfg
        )

        manualConnectPending = manual
        VpnTunnelService.start(context, config)
    }

    fun dismissNoInternetDialog() {
        _noInternetDialog.value = false
    }

    private fun ensureInternetForConnection(context: Context, afterConnectFailure: Boolean = false): Boolean {
        if (NetworkAccessDetector.hasInternet(context, afterConnectFailure)) return true
        _noInternetDialog.value = true
        return false
    }

    /**
     * Synchronizes subscription with remote server.
     */
    fun refreshSubscription(context: Context, customUrl: String? = null) {
        viewModelScope.launch {
            _isSubscribing.value = true
            _subscriptionMessage.value = "Обновление конфигураций..."

            val subManager = SubscriptionManager.getInstance(context)
            val targetUrl = customUrl ?: subManager.getActiveSubscriptionUrl()

            if (!targetUrl.isNullOrBlank()) {
                val result = subManager.fetchSubscription(targetUrl)
                if (result.isSuccess) {
                    val info = result.getOrNull()!!
                    _subscriptionMessage.value = "Шлюзы обновлены! Активно шлюзов: ${info.profiles.size}"
                } else {
                    _subscriptionMessage.value = "Ошибка: ${result.exceptionOrNull()?.message ?: "Сбой соединения"}"
                }
            } else {
                _subscriptionMessage.value = "Укажите ссылку на подписку"
            }
            _isSubscribing.value = false
        }
    }
}
