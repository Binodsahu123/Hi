package com.swift.browser.vpnengine.presentation

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.swift.browser.vpnengine.data.local.VpnPreferencesStore
import com.swift.browser.vpnengine.data.model.ProbeStatus
import com.swift.browser.vpnengine.data.model.VpnConnectionMode
import com.swift.browser.vpnengine.data.model.VpnIntegrationType
import com.swift.browser.vpnengine.data.model.VpnProfile
import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnServer
import com.swift.browser.vpnengine.data.parser.VpnGateCsvParser
import com.swift.browser.vpnengine.data.parser.VpnGateJsonParser
import com.swift.browser.vpnengine.data.provider.PsiphonProviderAdapter
import com.swift.browser.vpnengine.data.provider.WireGuardAdapter
import com.swift.browser.vpnengine.domain.AiAdvice
import com.swift.browser.vpnengine.domain.AiRecommendation
import com.swift.browser.vpnengine.domain.AiVpnAssistant
import com.swift.browser.vpnengine.domain.CountrySummary
import com.swift.browser.vpnengine.domain.DnsConfig
import com.swift.browser.vpnengine.domain.DnsManager
import com.swift.browser.vpnengine.domain.DownloadConfig
import com.swift.browser.vpnengine.domain.NativeRuntimeDiagnostics
import com.swift.browser.vpnengine.domain.NetworkChangeDetector
import com.swift.browser.vpnengine.domain.ProbeProgress
import com.swift.browser.vpnengine.domain.ProviderManager
import com.swift.browser.vpnengine.domain.VpnAccountManager
import com.swift.browser.vpnengine.domain.VpnBackupManager
import com.swift.browser.vpnengine.domain.VpnConnectionState
import com.swift.browser.vpnengine.domain.VpnDiagnosticsManager
import com.swift.browser.vpnengine.domain.VpnDownloadManager
import com.swift.browser.vpnengine.domain.VpnHealthStats
import com.swift.browser.vpnengine.domain.VpnLogEntry
import com.swift.browser.vpnengine.domain.VpnProfileValidator
import com.swift.browser.vpnengine.domain.VpnProviderDescriptor
import com.swift.browser.vpnengine.domain.VpnRefreshWorker
import com.swift.browser.vpnengine.domain.VpnSecurityStatus
import com.swift.browser.vpnengine.domain.VpnServerManager
import com.swift.browser.vpnengine.domain.VpnSessionStats
import com.swift.browser.vpnengine.domain.VpnSettings
import com.swift.browser.vpnengine.domain.VpnStateManager
import com.swift.browser.vpnengine.domain.VpnTrafficStats
import com.swift.browser.vpnengine.domain.VpnUserProfile
import com.swift.browser.vpnengine.service.OpenVpnManagementBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

data class VpnUiState(
    val connectionState: VpnConnectionState = VpnConnectionState.IDLE,
    val connectedServerId: String? = null,
    val servers: List<VpnServer> = emptyList(),
    val filteredServers: List<VpnServer> = emptyList(),
    val deadServers: List<VpnServer> = emptyList(),
    val liveServerCount: Int = 0,
    val deadServerCount: Int = 0,
    val probeProgress: ProbeProgress = ProbeProgress(),
    val favoriteServerIds: Set<String> = emptySet(),
    val recentServerIds: List<String> = emptyList(),
    val settings: VpnSettings = VpnSettings(),
    val errorMessage: String? = null,
    val selectedCountry: String? = null,
    val selectedProtocol: VpnProtocol? = null,
    val selectedTransportProto: String? = null,
    val verifiedOnlyFilter: Boolean = false,
    val profiles: List<VpnProfile> = emptyList(),
    val providerDescriptors: List<VpnProviderDescriptor> = emptyList(),
    val isRefreshing: Boolean = false,
    val isProbing: Boolean = false,
    val lastUpdated: Long = 0L,
    val isCatalogStale: Boolean = false,
    val refreshError: String? = null,
    val trafficStats: VpnTrafficStats = VpnTrafficStats(),
    val trafficHistoryDown: List<Long> = emptyList(),
    val trafficHistoryUp: List<Long> = emptyList(),
    val sessionStats: VpnSessionStats = VpnSessionStats(),
    val networkQuality: String = "Standby",
    val currentNetworkTransport: String = "Checking",
    val logs: List<VpnLogEntry> = emptyList(),
    val healthStats: VpnHealthStats = VpnHealthStats(),
    val securityStatus: VpnSecurityStatus = VpnSecurityStatus(),
    val aiRecommendation: AiRecommendation = AiRecommendation(),
    val recommendedServer: VpnServer? = null,
    val verifiedExitIp: String? = null,
    val verifiedCountry: String? = null,
    val nativeCoreAvailable: Boolean? = null,
    val nativeDiagnostics: NativeRuntimeDiagnostics = NativeRuntimeDiagnostics(),
    val activeIntegrationType: VpnIntegrationType = VpnIntegrationType.BUILT_IN_VPN,
    val activeProxyAddress: String? = null,
    val externalSystemVpnActive: Boolean = false,
    val hasAcceptedRelayDisclosure: Boolean = false,
    val availableCountries: List<String> = emptyList(),
    val countrySummaries: List<CountrySummary> = emptyList(),
    val currentUser: VpnUserProfile? = null,
    val downloadProgress: Float = 0f,
    val isDownloading: Boolean = false,
    val searchQuery: String = "",
    val activeTab: Int = 0,
    val aiAdvice: AiAdvice? = null,
    val selectedDns: DnsConfig? = null,
    val dnsProviders: List<DnsConfig> = emptyList(),
    val statusMessage: String? = null
)

class VpnViewModel(
    private val serverManager: VpnServerManager,
    private val stateManager: VpnStateManager,
    private val providerManager: ProviderManager,
    private val accountManager: VpnAccountManager,
    private val downloadManager: VpnDownloadManager,
    private val profileValidator: VpnProfileValidator,
    private val backupManager: VpnBackupManager?,
    private val diagnosticsManager: VpnDiagnosticsManager?,
    private val aiVpnAssistant: AiVpnAssistant,
    private val dnsManager: DnsManager,
    private val preferencesStore: VpnPreferencesStore? = null,
    private val networkChangeDetector: NetworkChangeDetector? = null,
    private val appContext: Context? = null
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    private val _activeTab = MutableStateFlow(0)
    private val _selectedCountry = MutableStateFlow<String?>(null)
    private val _selectedProtocol = MutableStateFlow<VpnProtocol?>(null)
    private val _selectedTransportProto = MutableStateFlow<String?>(null)
    private val _verifiedOnly = MutableStateFlow(false)
    private val _statusMessage = MutableStateFlow<String?>(null)

    private data class CoreSlice(
        val connectionState: VpnConnectionState,
        val connectedServerId: String?,
        val servers: List<VpnServer>,
        val favoriteIds: Set<String>,
        val recentIds: List<String>,
        val settings: VpnSettings,
        val errorMessage: String?,
        val profiles: List<VpnProfile>,
        val isRefreshing: Boolean,
        val isProbing: Boolean,
        val lastUpdated: Long,
        val refreshError: String?,
        val trafficStats: VpnTrafficStats,
        val sessionStats: VpnSessionStats,
        val networkQuality: String
    )

    private data class FilterSlice(
        val searchQuery: String,
        val activeTab: Int,
        val selectedCountry: String?,
        val selectedProtocol: VpnProtocol?,
        val selectedTransportProto: String?,
        val verifiedOnly: Boolean
    )

    private data class TelemetryMetaSlice(
        val logs: List<VpnLogEntry>,
        val healthStats: VpnHealthStats,
        val securityStatus: VpnSecurityStatus,
        val aiRecommendation: AiRecommendation,
        val currentUser: VpnUserProfile?,
        val downloadProgress: Float,
        val isDownloading: Boolean,
        val aiAdvice: AiAdvice?,
        val selectedDns: DnsConfig?,
        val verifiedExitIp: String?,
        val verifiedCountry: String?,
        val histDown: List<Long>,
        val histUp: List<Long>,
        val nativeCoreAvailable: Boolean?,
        val hasAcceptedRelayDisclosure: Boolean,
        val currentNetworkTransport: String,
        val statusMessage: String?,
        val probeProgress: ProbeProgress,
        val nativeDiagnostics: NativeRuntimeDiagnostics,
        val activeIntegrationType: VpnIntegrationType,
        val activeProxyAddress: String?,
        val externalSystemVpnActive: Boolean,
        val isCatalogStale: Boolean,
        val providerDescriptors: List<VpnProviderDescriptor>
    )

    private val coreFlow = combine(
        combine(
            stateManager.connectionState,
            stateManager.connectedServerId,
            serverManager.servers,
            serverManager.favoriteServerIds,
            serverManager.recentServerIds
        ) { c, cid, srvs, favs, recs ->
            listOf<Any?>(c, cid, srvs, favs, recs)
        },
        combine(
            stateManager.settings,
            stateManager.errorMessage,
            providerManager.profiles,
            serverManager.isRefreshing,
            serverManager.isProbing
        ) { settings, err, profiles, refreshing, probing ->
            listOf<Any?>(settings, err, profiles, refreshing, probing)
        },
        combine(
            serverManager.lastUpdated,
            serverManager.refreshError,
            stateManager.trafficStats,
            stateManager.sessionStats,
            stateManager.networkQuality
        ) { updated, refErr, traffic, session, quality ->
            listOf<Any?>(updated, refErr, traffic, session, quality)
        }
    ) { a, b, c ->
        @Suppress("UNCHECKED_CAST")
        CoreSlice(
            connectionState = a[0] as VpnConnectionState,
            connectedServerId = a[1] as String?,
            servers = a[2] as List<VpnServer>,
            favoriteIds = a[3] as Set<String>,
            recentIds = a[4] as List<String>,
            settings = b[0] as VpnSettings,
            errorMessage = b[1] as String?,
            profiles = b[2] as List<VpnProfile>,
            isRefreshing = b[3] as Boolean,
            isProbing = b[4] as Boolean,
            lastUpdated = c[0] as Long,
            refreshError = c[1] as String?,
            trafficStats = c[2] as VpnTrafficStats,
            sessionStats = c[3] as VpnSessionStats,
            networkQuality = c[4] as String
        )
    }

    private val filterFlow = combine(
        combine(_searchQuery, _activeTab, _selectedCountry) { q, tab, country ->
            Triple(q, tab, country)
        },
        combine(_selectedProtocol, _selectedTransportProto, _verifiedOnly) { proto, trans, verified ->
            Triple(proto, trans, verified)
        }
    ) { left, right ->
        FilterSlice(
            searchQuery = left.first,
            activeTab = left.second,
            selectedCountry = left.third,
            selectedProtocol = right.first,
            selectedTransportProto = right.second,
            verifiedOnly = right.third
        )
    }

    private val telemetryAndMetaFlow = combine(
        combine(
            stateManager.logs,
            stateManager.healthStats,
            stateManager.securityStatus,
            stateManager.aiRecommendation,
            accountManager.currentUser
        ) { logs, health, sec, aiRec, user -> listOf<Any?>(logs, health, sec, aiRec, user) },
        combine(
            downloadManager.downloadProgress,
            downloadManager.isDownloading,
            aiVpnAssistant.currentAdvice,
            dnsManager.selectedDns,
            stateManager.verifiedExitIp
        ) { dp, dl, advice, dns, exitIp -> listOf<Any?>(dp, dl, advice, dns, exitIp) },
        combine(
            stateManager.verifiedCountry,
            stateManager.trafficHistoryDown,
            stateManager.trafficHistoryUp,
            stateManager.nativeCoreAvailable,
            stateManager.hasAcceptedRelayDisclosure
        ) { vCountry, histDown, histUp, nativeAvail, disclosure ->
            listOf<Any?>(vCountry, histDown, histUp, nativeAvail, disclosure)
        },
        combine(
            networkChangeDetector?.currentTransport ?: MutableStateFlow("Unknown"),
            _statusMessage,
            serverManager.probeProgress,
            stateManager.nativeDiagnostics,
            stateManager.activeIntegrationType
        ) { transport, msg, prog, nativeDiag, intType ->
            listOf<Any?>(transport, msg, prog, nativeDiag, intType)
        },
        combine(
            stateManager.activeProxyAddress,
            stateManager.externalSystemVpnActive,
            serverManager.isCatalogStale,
            providerManager.providerDescriptors
        ) { proxyAddr, extVpn, stale, descriptors ->
            listOf<Any?>(proxyAddr, extVpn, stale, descriptors)
        }
    ) { m1, m2, m3, m4, m5 ->
        @Suppress("UNCHECKED_CAST")
        TelemetryMetaSlice(
            logs = m1[0] as List<VpnLogEntry>,
            healthStats = m1[1] as VpnHealthStats,
            securityStatus = m1[2] as VpnSecurityStatus,
            aiRecommendation = m1[3] as AiRecommendation,
            currentUser = m1[4] as VpnUserProfile?,
            downloadProgress = m2[0] as Float,
            isDownloading = m2[1] as Boolean,
            aiAdvice = m2[2] as AiAdvice?,
            selectedDns = m2[3] as DnsConfig?,
            verifiedExitIp = m2[4] as String?,
            verifiedCountry = m3[0] as String?,
            histDown = m3[1] as List<Long>,
            histUp = m3[2] as List<Long>,
            nativeCoreAvailable = m3[3] as Boolean?,
            hasAcceptedRelayDisclosure = m3[4] as Boolean,
            currentNetworkTransport = m4[0] as String,
            statusMessage = m4[1] as String?,
            probeProgress = m4[2] as ProbeProgress,
            nativeDiagnostics = m4[3] as NativeRuntimeDiagnostics,
            activeIntegrationType = m4[4] as VpnIntegrationType,
            activeProxyAddress = m5[0] as String?,
            externalSystemVpnActive = m5[1] as Boolean,
            isCatalogStale = m5[2] as Boolean,
            providerDescriptors = m5[3] as List<VpnProviderDescriptor>
        )
    }

    val uiState: StateFlow<VpnUiState> = combine(
        coreFlow,
        filterFlow,
        telemetryAndMetaFlow
    ) { core, filters, meta ->
        val filtered = serverManager.searchServers(
            query = filters.searchQuery,
            countryFilter = filters.selectedCountry,
            protocolFilter = filters.selectedProtocol,
            transportProtoFilter = filters.selectedTransportProto,
            verifiedOnly = filters.verifiedOnly,
            includeDead = false
        )
        val deadList = serverManager.getDeadServers()
        val liveCount = core.servers.count { it.probeStatus == ProbeStatus.LIVE }
        val best = serverManager.getBestServerRecommendation()
        val rec = if (best != null) {
            AiRecommendation(
                bestCountry = best.country,
                bestServerId = best.id,
                bestProtocol = "${best.transportProto}:${best.remotePort}",
                bestDns = dnsManager.selectedDns.value.name,
                bestMode = core.settings.connectionMode.name
            )
        } else {
            meta.aiRecommendation
        }

        VpnUiState(
            connectionState = core.connectionState,
            connectedServerId = core.connectedServerId,
            servers = core.servers,
            filteredServers = filtered,
            deadServers = deadList,
            liveServerCount = liveCount,
            deadServerCount = deadList.size,
            probeProgress = meta.probeProgress,
            favoriteServerIds = core.favoriteIds,
            recentServerIds = core.recentIds,
            settings = core.settings,
            errorMessage = core.errorMessage,
            selectedCountry = filters.selectedCountry,
            selectedProtocol = filters.selectedProtocol,
            selectedTransportProto = filters.selectedTransportProto,
            verifiedOnlyFilter = filters.verifiedOnly,
            profiles = core.profiles,
            providerDescriptors = meta.providerDescriptors,
            isRefreshing = core.isRefreshing,
            isProbing = core.isProbing,
            lastUpdated = core.lastUpdated,
            isCatalogStale = meta.isCatalogStale,
            refreshError = core.refreshError,
            trafficStats = core.trafficStats,
            trafficHistoryDown = meta.histDown,
            trafficHistoryUp = meta.histUp,
            sessionStats = core.sessionStats,
            networkQuality = core.networkQuality,
            currentNetworkTransport = meta.currentNetworkTransport,
            logs = meta.logs,
            healthStats = meta.healthStats,
            securityStatus = meta.securityStatus,
            aiRecommendation = rec,
            recommendedServer = best,
            verifiedExitIp = meta.verifiedExitIp,
            verifiedCountry = meta.verifiedCountry,
            nativeCoreAvailable = meta.nativeCoreAvailable,
            nativeDiagnostics = meta.nativeDiagnostics,
            activeIntegrationType = meta.activeIntegrationType,
            activeProxyAddress = meta.activeProxyAddress,
            externalSystemVpnActive = meta.externalSystemVpnActive,
            hasAcceptedRelayDisclosure = meta.hasAcceptedRelayDisclosure,
            availableCountries = serverManager.getUniqueCountries(),
            countrySummaries = serverManager.getCountrySummaries(),
            currentUser = meta.currentUser,
            downloadProgress = meta.downloadProgress,
            isDownloading = meta.isDownloading,
            searchQuery = filters.searchQuery,
            activeTab = filters.activeTab,
            aiAdvice = meta.aiAdvice,
            selectedDns = meta.selectedDns,
            dnsProviders = dnsManager.providers,
            statusMessage = meta.statusMessage
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = VpnUiState()
    )

    fun onScreenOpened() {
        viewModelScope.launch {
            appContext?.let { ctx ->
                providerManager.refreshDescriptors(ctx)
                val nativeDiag = OpenVpnManagementBridge.inspectNativeRuntime(ctx)
                stateManager.updateNativeDiagnostics(nativeDiag)
                stateManager.setExternalSystemVpnActive(providerManager.isSystemVpnTransportActive(ctx))
            }
            val settings = stateManager.settings.value
            if (serverManager.servers.value.isEmpty() || settings.refreshOnVpnScreenOpen) {
                val detector = networkChangeDetector
                detector?.refreshSnapshot()
                refreshServersInternal(
                    hasInternet = detector?.isOnline?.value ?: true,
                    force = serverManager.servers.value.isEmpty()
                )
            }
        }
    }

    fun refreshServers(force: Boolean = true) {
        viewModelScope.launch {
            val detector = networkChangeDetector
            detector?.refreshSnapshot()
            refreshServersInternal(
                hasInternet = detector?.isOnline?.value ?: true,
                force = force
            )
        }
    }

    private suspend fun refreshServersInternal(hasInternet: Boolean, force: Boolean) {
        val settings = stateManager.settings.value
        val cellular = networkChangeDetector?.isCellularOrMetered?.value ?: false
        serverManager.refreshServers(
            hasInternet = hasInternet,
            force = force,
            isCellularOrMetered = cellular,
            refreshOnWifiOnly = settings.refreshOnWifiOnly,
            connectionMode = settings.connectionMode,
            preferTcp443 = settings.preferTcp443
        )
        if (hasInternet && serverManager.servers.value.isNotEmpty()) {
            val sweep = serverManager.probeAllServersProgressively(batchSize = 25)
            stateManager.addLog(
                "Full relay scan finished: ${sweep.liveCount} LIVE / ${sweep.deadCount} DEAD (${sweep.totalCount} total)",
                "INFO"
            )

            val activeCount = serverManager.getCountrySummaries().sumOf { it.availableCount }
            if (activeCount < 3 && !force) {
                stateManager.addLog("Low healthy relay pool ($activeCount), fetching fresh VPN Gate relays...", "WARN")
                serverManager.refreshServers(
                    hasInternet = true,
                    force = true,
                    isCellularOrMetered = cellular,
                    refreshOnWifiOnly = settings.refreshOnWifiOnly,
                    connectionMode = settings.connectionMode,
                    preferTcp443 = settings.preferTcp443
                )
            }
        }
    }

    fun runPreFlightProbe() {
        viewModelScope.launch {
            val sweep = serverManager.probeAllServersProgressively(batchSize = 25)
            _statusMessage.value = "Scan complete: ${sweep.liveCount} LIVE, ${sweep.deadCount} DEAD"
        }
    }

    fun exportLiveJsonSnapshot(): File? {
        viewModelScope.launch {
            val file = serverManager.exportSnapshotJsonFile()
            _statusMessage.value = if (file != null) {
                stateManager.addLog("Saved VPN Gate JSON snapshot: ${file.absolutePath}", "INFO")
                "Saved JSON (${uiState.value.servers.size} relays): ${file.name}"
            } else {
                "No live servers available to export"
            }
        }
        return null
    }

    fun saveServerAsCustomProfile(server: VpnServer) {
        viewModelScope.launch {
            val decoded = server.openVpnConfigBase64
                ?.let { VpnGateCsvParser.decodeBase64(it)?.toString(Charsets.UTF_8) }
                .orEmpty()
            if (decoded.isBlank()) {
                _statusMessage.value = "No .ovpn payload on ${server.name}"
                return@launch
            }
            val profile = VpnProfile(
                id = "saved_${server.id}",
                name = "${server.country} (${server.transportProto}:${server.remotePort})",
                providerId = "vpngate",
                serverId = server.id,
                country = server.country,
                city = server.city,
                protocol = VpnProtocol.OPENVPN,
                integrationType = VpnIntegrationType.BUILT_IN_VPN,
                configData = decoded
            )
            providerManager.addProfile(profile)
            stateManager.addLog("Saved ${server.country} .ovpn profile (${server.remoteIp}:${server.remotePort})", "SUCCESS")
            _statusMessage.value = "Saved ${server.country} .ovpn to Profiles"
        }
    }

    fun preparePsiphonBrowserProxyProfile(proxyHost: String = "127.0.0.1", httpPort: Int = 8080): String {
        val adapter = PsiphonProviderAdapter()
        val profile = adapter.buildDefaultBrowserProxyProfile(
            proxyHost = proxyHost,
            httpPort = httpPort
        )
        providerManager.addProfile(profile)
        stateManager.addLog(
            "Prepared Psiphon Browser Proxy profile for $proxyHost:$httpPort (Browser Proxy mode - no full-device TUN claimed)",
            "INFO"
        )
        return profile.id
    }

    fun launchExternalVpnProvider(providerId: String) {
        val ctx = appContext
        if (ctx == null) {
            _statusMessage.value = "Application context unavailable"
            return
        }
        val result = providerManager.launchExternalProviderApp(ctx, providerId)
        providerManager.refreshDescriptors(ctx)
        stateManager.setExternalSystemVpnActive(providerManager.isSystemVpnTransportActive(ctx))
        if (result.isSuccess) {
            val msg = result.getOrNull() ?: "Opened external VPN app ($providerId)"
            stateManager.addLog(msg, "INFO")
            _statusMessage.value = msg
        } else {
            _statusMessage.value = result.exceptionOrNull()?.message
                ?: "External VPN app ($providerId) is not installed on this device"
        }
    }

    fun exportProfile(profile: VpnProfile): File? {
        val ctx = appContext ?: return null
        val exportDir = File(ctx.filesDir, "vpn_exports")
        val exported = providerManager.exportProfile(profile.id, exportDir)
        _statusMessage.value = if (exported != null) {
            stateManager.addLog("Exported profile '${profile.name}' to ${exported.name}", "INFO")
            "Exported ${exported.name}"
        } else {
            "Failed to export profile '${profile.name}'"
        }
        return exported
    }

    fun toggleFavorite(serverId: String) {
        viewModelScope.launch {
            serverManager.toggleFavoriteAndPersist(serverId)
        }
    }

    fun addRecent(serverId: String) {
        viewModelScope.launch {
            serverManager.addRecentAndPersist(serverId)
        }
    }

    fun updateSettings(settings: VpnSettings) {
        stateManager.updateSettings(settings)
        serverManager.recomputeAllSmartScores(settings.connectionMode, settings.preferTcp443)
        viewModelScope.launch {
            preferencesStore?.saveSettings(settings)
            appContext?.let { VpnRefreshWorker.schedule(it, settings) }
        }
    }

    fun setDnsProvider(configId: String) {
        val chosen = dnsManager.setDns(configId)
        val updatedSettings = stateManager.settings.value.copy(selectedDns = chosen.id)
        updateSettings(updatedSettings)
        viewModelScope.launch {
            preferencesStore?.saveSelectedDns(chosen.id)
        }
        _statusMessage.value = "DNS set to ${chosen.name}"
    }

    fun setConnectionMode(mode: VpnConnectionMode) {
        val updatedSettings = stateManager.settings.value.copy(connectionMode = mode)
        updateSettings(updatedSettings)
        _statusMessage.value = "VPN mode set to ${mode.name}"
    }

    fun acceptRelayDisclosure() {
        stateManager.setRelayDisclosureAccepted(true)
        viewModelScope.launch {
            preferencesStore?.setRelayDisclosureAccepted(true)
        }
    }

    fun clearError() {
        stateManager.clearError()
        aiVpnAssistant.clearAdvice()
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    fun clearLogs() {
        stateManager.clearLogs()
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setCountryFilter(country: String?) {
        _selectedCountry.value = country
    }

    fun setProtocolFilter(protocol: VpnProtocol?) {
        _selectedProtocol.value = protocol
    }

    fun setTransportFilter(transportProto: String?) {
        _selectedTransportProto.value = transportProto
    }

    fun setVerifiedOnlyFilter(verifiedOnly: Boolean) {
        _verifiedOnly.value = verifiedOnly
    }

    fun setActiveTab(tab: Int) {
        _activeTab.value = tab
    }

    fun switchAccount(name: String) {
        accountManager.switchToLocalProfile(name)
    }

    fun createBackup(): File? {
        val s = uiState.value
        val file = backupManager?.createBackup(s.settings, s.favoriteServerIds, s.recentServerIds)
        _statusMessage.value = if (file != null) {
            stateManager.addLog("Backup saved: ${file.name}", "INFO")
            "Backup saved to ${file.name}"
        } else {
            "Backup unavailable"
        }
        return file
    }

    fun restoreBackup(file: File): Boolean {
        val restored = backupManager?.parseBackup(file)
        if (restored == null) {
            stateManager.setError("Invalid or corrupted backup JSON file")
            return false
        }
        updateSettings(restored.settings)
        dnsManager.setDns(restored.settings.selectedDns)
        serverManager.setFavoriteIds(restored.favorites)
        serverManager.setRecentIds(restored.recents)
        viewModelScope.launch {
            preferencesStore?.saveFavorites(restored.favorites)
            preferencesStore?.saveRecents(restored.recents)
        }
        stateManager.addLog("Backup restored from ${file.name}", "SUCCESS")
        _statusMessage.value = "Restored settings & ${restored.favorites.size} favorites"
        return true
    }

    fun generateDiagnostics(): File? {
        val s = uiState.value
        val file = diagnosticsManager?.generateDiagnosticsReport(s.logs, s.healthStats, s.securityStatus)
        _statusMessage.value = if (file != null) {
            stateManager.addLog("Diagnostics exported: ${file.absolutePath}", "INFO")
            "Diagnostics saved: ${file.name}"
        } else {
            "Diagnostics unavailable"
        }
        return file
    }

    fun downloadProviderConfig(url: String, name: String) {
        viewModelScope.launch {
            val file = downloadManager.downloadProviderConfig(DownloadConfig(url, name))
            if (file != null) {
                val text = runCatching { file.readText().trimStart() }.getOrDefault("")
                if (url.lowercase().contains(".json") || text.startsWith("{") || text.startsWith("[")) {
                    val parsedJsonServers = VpnGateJsonParser.parse(text)
                    if (parsedJsonServers.isNotEmpty()) {
                        val first = parsedJsonServers.first()
                        saveServerAsCustomProfile(first)
                        _statusMessage.value = "Parsed ${parsedJsonServers.size} servers from JSON"
                    } else {
                        stateManager.setError("Downloaded JSON contains no valid OpenVPN configs")
                    }
                } else {
                    importProfile(name.ifBlank { file.nameWithoutExtension }, file)
                }
            } else {
                stateManager.setError(downloadManager.lastError.value ?: "Failed to download config from URL")
            }
        }
    }

    fun importProfile(name: String, file: File, forceProtocol: VpnProtocol? = null) {
        viewModelScope.launch {
            val validation = profileValidator.validateProfile(file)
            if (!validation.isValid) {
                stateManager.setError("Invalid Profile: ${validation.errors.firstOrNull()}")
                return@launch
            }

            if (validation.strippedDirectives.isNotEmpty()) {
                stateManager.addLog(
                    "Stripped unsafe .ovpn directives (${validation.strippedDirectives.joinToString()}) from $name",
                    "WARN"
                )
            }

            val content = validation.sanitizedContent ?: file.readText()
            val isDuplicate = providerManager.profiles.value.any { it.configData == content }
            if (isDuplicate) {
                _statusMessage.value = "Profile '$name' already exists"
                return@launch
            }

            val detectedProtocol = when (validation.protocol) {
                "OPENVPN" -> VpnProtocol.OPENVPN
                "WIREGUARD" -> VpnProtocol.WIREGUARD
                else -> forceProtocol ?: VpnProtocol.CUSTOM
            }

            val wgMeta = if (detectedProtocol == VpnProtocol.WIREGUARD) {
                runCatching { WireGuardAdapter.parseWireGuardMetadata(content) }.getOrNull()
            } else null

            val citySummary = when {
                wgMeta != null -> "WireGuard (${wgMeta.endpointHost}:${wgMeta.endpointPort})"
                else -> detectedProtocol.name
            }

            val profile = VpnProfile(
                name = name,
                providerId = if (detectedProtocol == VpnProtocol.WIREGUARD) "wireguard" else "openvpn",
                serverId = "custom_${System.currentTimeMillis()}",
                country = "Custom",
                city = citySummary,
                protocol = detectedProtocol,
                integrationType = VpnIntegrationType.BUILT_IN_VPN,
                configData = content,
                configPath = file.absolutePath,
                isFavorite = false
            )
            providerManager.addProfile(profile)
            stateManager.addLog("Imported sanitized ${detectedProtocol.name} profile: $name", "INFO")
            _statusMessage.value = "Imported ${detectedProtocol.name} profile '$name'"
        }
    }

    fun removeProfile(profileId: String) {
        providerManager.removeProfile(profileId)
        _statusMessage.value = "Removed profile"
    }
}
