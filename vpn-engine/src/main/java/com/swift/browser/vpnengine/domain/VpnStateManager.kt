package com.swift.browser.vpnengine.domain

import android.os.Build
import com.swift.browser.vpnengine.data.local.VpnPersistedState
import com.swift.browser.vpnengine.data.model.VpnConnectionMode
import com.swift.browser.vpnengine.data.model.VpnIntegrationType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class VpnConnectionState {
    IDLE,
    PERMISSION,
    IMPORTING,
    PARSING,
    READY,
    CONNECTING,
    AUTHENTICATING,
    TUNNEL_READY,
    CONNECTED,
    DISCONNECTING,
    DISCONNECTED,
    RECOVERING,
    FAILED
}

/**
 * Granular native runtime diagnostic states so the UI clearly distinguishes
 * binary installation, ABI compatibility, shared library loading, management
 * socket handshake, and tunnel establishment.
 */
enum class NativeEngineStatus(val displayLabel: String) {
    NATIVE_ENGINE_INSTALLED("Native Engine Installed"),
    NATIVE_ENGINE_MISSING("Native Engine Missing"),
    UNSUPPORTED_ABI("Unsupported ABI"),
    NATIVE_LIBRARY_LOAD_FAILED("Native Library Load Failed"),
    MANAGEMENT_INTERFACE_FAILED("Management Interface Failed"),
    TUNNEL_CONNECTION_FAILED("Tunnel Connection Failed");

    companion object {
        val READY: NativeEngineStatus
            get() = NATIVE_ENGINE_INSTALLED
    }
}

data class NativeRuntimeDiagnostics(
    val openVpnStatus: NativeEngineStatus = NativeEngineStatus.NATIVE_ENGINE_MISSING,
    val wireGuardStatus: NativeEngineStatus = NativeEngineStatus.NATIVE_ENGINE_MISSING,
    val devicePrimaryAbi: String = (Build.SUPPORTED_ABIS ?: emptyArray()).firstOrNull() ?: "unknown",
    val verifiedAbis: List<String> = emptyList(),
    val openVpnBinaryPath: String? = null,
    val wireGuardVersion: String? = null,
    val detailMessage: String = "Checking native VPN engines..."
) {
    val primaryAbi: String
        get() = devicePrimaryAbi

    val supportedDeviceAbis: List<String>
        get() = (Build.SUPPORTED_ABIS ?: emptyArray()).toList()

    val openVpnVerifiedAbis: List<String>
        get() = verifiedAbis

    val wireGuardVerifiedAbis: List<String>
        get() = verifiedAbis

    val checkedPaths: List<String>
        get() = listOfNotNull(openVpnBinaryPath, detailMessage)
}

data class VpnSettings(
    val autoConnect: Boolean = false,
    val connectOnWifi: Boolean = false,
    val connectOnMobile: Boolean = false,
    val splitTunneling: Boolean = true,
    val killSwitch: Boolean = false,
    val alwaysOn: Boolean = false,
    val notifications: Boolean = true,
    val theme: String = "System",
    val selectedDns: String = "auto",
    val autoRefreshInterval: Long = 0L,
    val refreshOnAppOpen: Boolean = true,
    val refreshOnVpnScreenOpen: Boolean = true,
    val refreshOnWifiOnly: Boolean = false,
    val backgroundRefresh: Boolean = false,
    val connectionMode: VpnConnectionMode = VpnConnectionMode.NORMAL,
    val browserOnlyMode: Boolean = true,
    val preferTcp443: Boolean = false,
    val blockWebRtcLeaks: Boolean = true
)

data class VpnTrafficStats(
    val downloadSpeedBytes: Long = 0,
    val uploadSpeedBytes: Long = 0,
    val totalDownloadBytes: Long = 0,
    val totalUploadBytes: Long = 0,
    val latencyMs: Int = 0
)

data class VpnLogEntry(
    val timestamp: Long,
    val message: String,
    val type: String // INFO, ERROR, WARN, SUCCESS
)

data class VpnSessionStats(
    val connectedSince: Long = 0,
    val durationSeconds: Long = 0,
    val reconnectCount: Int = 0,
    val lifetimeDownloadBytes: Long = 0,
    val lifetimeUploadBytes: Long = 0,
    val mostUsedCountry: String = "None",
    val mostUsedProtocol: String = "OpenVPN"
)

data class VpnHealthStats(
    val status: String = "Standby", // Excellent, Good, Fair, Poor, Critical, Standby
    val ping: Int = 0,
    val packetLoss: Float = 0f,
    val stability: Float = 1.0f,
    val dnsResponseTime: Int = 0,
    val tunnelHealth: String = "Ready"
)

data class VpnSecurityStatus(
    val dnsLeakProtected: Boolean = false,
    val ipv6LeakProtected: Boolean = false,
    val webrtcLeakProtected: Boolean = false,
    val encryptionActive: Boolean = false,
    val overallScore: Int = 0
)

data class AiRecommendation(
    val bestCountry: String = "Optimal",
    val bestServerId: String? = null,
    val bestProtocol: String = "OpenVPN",
    val bestDns: String = "Cloudflare",
    val bestMode: String = "Balanced"
)

class VpnStateManager {

    private val _connectionState = MutableStateFlow(VpnConnectionState.IDLE)
    val connectionState: StateFlow<VpnConnectionState> = _connectionState.asStateFlow()

    private val _connectedServerId = MutableStateFlow<String?>(null)
    val connectedServerId: StateFlow<String?> = _connectedServerId.asStateFlow()

    private val _activeIntegrationType = MutableStateFlow(VpnIntegrationType.BUILT_IN_VPN)
    val activeIntegrationType: StateFlow<VpnIntegrationType> = _activeIntegrationType.asStateFlow()

    private val _activeProxyAddress = MutableStateFlow<String?>(null)
    val activeProxyAddress: StateFlow<String?> = _activeProxyAddress.asStateFlow()

    private val _externalSystemVpnActive = MutableStateFlow(false)
    val externalSystemVpnActive: StateFlow<Boolean> = _externalSystemVpnActive.asStateFlow()

    private val _settings = MutableStateFlow(VpnSettings())
    val settings: StateFlow<VpnSettings> = _settings.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _trafficStats = MutableStateFlow(VpnTrafficStats())
    val trafficStats: StateFlow<VpnTrafficStats> = _trafficStats.asStateFlow()

    private val _trafficHistoryDown = MutableStateFlow<List<Long>>(emptyList())
    val trafficHistoryDown: StateFlow<List<Long>> = _trafficHistoryDown.asStateFlow()

    private val _trafficHistoryUp = MutableStateFlow<List<Long>>(emptyList())
    val trafficHistoryUp: StateFlow<List<Long>> = _trafficHistoryUp.asStateFlow()

    private val _sessionStats = MutableStateFlow(VpnSessionStats())
    val sessionStats: StateFlow<VpnSessionStats> = _sessionStats.asStateFlow()

    private val _logs = MutableStateFlow<List<VpnLogEntry>>(emptyList())
    val logs: StateFlow<List<VpnLogEntry>> = _logs.asStateFlow()

    private val _networkQuality = MutableStateFlow("Standby")
    val networkQuality: StateFlow<String> = _networkQuality.asStateFlow()

    private val _healthStats = MutableStateFlow(VpnHealthStats())
    val healthStats: StateFlow<VpnHealthStats> = _healthStats.asStateFlow()

    private val _securityStatus = MutableStateFlow(VpnSecurityStatus())
    val securityStatus: StateFlow<VpnSecurityStatus> = _securityStatus.asStateFlow()

    private val _aiRecommendation = MutableStateFlow(AiRecommendation())
    val aiRecommendation: StateFlow<AiRecommendation> = _aiRecommendation.asStateFlow()

    private val _verifiedExitIp = MutableStateFlow<String?>(null)
    val verifiedExitIp: StateFlow<String?> = _verifiedExitIp.asStateFlow()

    private val _verifiedCountry = MutableStateFlow<String?>(null)
    val verifiedCountry: StateFlow<String?> = _verifiedCountry.asStateFlow()

    private val _hasAcceptedRelayDisclosure = MutableStateFlow(false)
    val hasAcceptedRelayDisclosure: StateFlow<Boolean> = _hasAcceptedRelayDisclosure.asStateFlow()

    private val _nativeCoreAvailable = MutableStateFlow<Boolean?>(null)
    val nativeCoreAvailable: StateFlow<Boolean?> = _nativeCoreAvailable.asStateFlow()

    private val _nativeDiagnostics = MutableStateFlow(NativeRuntimeDiagnostics())
    val nativeDiagnostics: StateFlow<NativeRuntimeDiagnostics> = _nativeDiagnostics.asStateFlow()

    init {
        addLog("VpnStateManager initialized")
    }

    fun applyPersistedState(persisted: VpnPersistedState) {
        _settings.value = persisted.settings
        _hasAcceptedRelayDisclosure.value = persisted.hasAcceptedRelayDisclosure
        _sessionStats.value = _sessionStats.value.copy(
            reconnectCount = persisted.totalReconnects,
            lifetimeDownloadBytes = persisted.lifetimeDownloadBytes,
            lifetimeUploadBytes = persisted.lifetimeUploadBytes,
            mostUsedCountry = persisted.mostUsedCountry,
            mostUsedProtocol = persisted.mostUsedProtocol
        )
    }

    fun setRelayDisclosureAccepted(accepted: Boolean) {
        _hasAcceptedRelayDisclosure.value = accepted
    }

    fun setNativeCoreAvailable(available: Boolean) {
        _nativeCoreAvailable.value = available
    }

    fun updateNativeDiagnostics(diagnostics: NativeRuntimeDiagnostics) {
        _nativeDiagnostics.value = diagnostics
        _nativeCoreAvailable.value =
            diagnostics.openVpnStatus == NativeEngineStatus.NATIVE_ENGINE_INSTALLED
    }

    fun setActiveIntegrationMode(
        integrationType: VpnIntegrationType,
        proxyAddress: String? = null
    ) {
        _activeIntegrationType.value = integrationType
        _activeProxyAddress.value = proxyAddress
    }

    fun setExternalSystemVpnActive(active: Boolean) {
        _externalSystemVpnActive.value = active
    }

    fun setVerifiedExitInfo(exitIp: String?, country: String?) {
        _verifiedExitIp.value = exitIp
        _verifiedCountry.value = country
    }

    fun setConnectionState(state: VpnConnectionState, serverId: String? = null) {
        val prevState = _connectionState.value
        _connectionState.value = state

        if (state == VpnConnectionState.CONNECTED && prevState != VpnConnectionState.CONNECTED) {
            _sessionStats.value = _sessionStats.value.copy(
                connectedSince = System.currentTimeMillis(),
                durationSeconds = 0
            )
            _errorMessage.value = null
        }

        if (serverId != null && (
                state == VpnConnectionState.CONNECTED ||
                    state == VpnConnectionState.CONNECTING ||
                    state == VpnConnectionState.AUTHENTICATING ||
                    state == VpnConnectionState.TUNNEL_READY ||
                    state == VpnConnectionState.RECOVERING ||
                    state == VpnConnectionState.PERMISSION
                )
        ) {
            _connectedServerId.value = serverId
        }

        if (state == VpnConnectionState.DISCONNECTED || state == VpnConnectionState.FAILED) {
            _verifiedExitIp.value = null
            _verifiedCountry.value = null
            _activeProxyAddress.value = null
            _trafficStats.value = VpnTrafficStats()
            _trafficHistoryDown.value = emptyList()
            _trafficHistoryUp.value = emptyList()
            _networkQuality.value = "Standby"
            _healthStats.value = VpnHealthStats(status = "Standby", tunnelHealth = "Disconnected")
            _securityStatus.value = VpnSecurityStatus(
                dnsLeakProtected = false,
                ipv6LeakProtected = false,
                webrtcLeakProtected = _settings.value.blockWebRtcLeaks,
                encryptionActive = false,
                overallScore = if (_settings.value.blockWebRtcLeaks) 20 else 0
            )
            if (state == VpnConnectionState.DISCONNECTED) {
                addLog("VPN Disconnected")
            }
        }
        addLog("State changed to ${state.name}")
    }

    fun setError(message: String) {
        _errorMessage.value = redactSensitiveLog(message)
        setConnectionState(VpnConnectionState.FAILED)
        addLog("Error: $message", "ERROR")
    }

    fun clearError() {
        _errorMessage.value = null
    }

    fun updateSettings(newSettings: VpnSettings) {
        _settings.value = newSettings
        addLog("Settings updated")
    }

    fun updateTrafficStats(stats: VpnTrafficStats) {
        _trafficStats.value = stats
        _trafficHistoryDown.value = (_trafficHistoryDown.value + stats.downloadSpeedBytes).takeLast(30)
        _trafficHistoryUp.value = (_trafficHistoryUp.value + stats.uploadSpeedBytes).takeLast(30)

        val quality = when {
            stats.latencyMs <= 0 -> "Measuring"
            stats.latencyMs < 60 -> "Excellent"
            stats.latencyMs < 140 -> "Good"
            stats.latencyMs < 260 -> "Average"
            else -> "Poor"
        }
        if (_networkQuality.value != quality) {
            _networkQuality.value = quality
        }
    }

    fun incrementDuration(seconds: Long = 1) {
        if (_connectionState.value == VpnConnectionState.CONNECTED) {
            _sessionStats.value = _sessionStats.value.copy(
                durationSeconds = _sessionStats.value.durationSeconds + seconds
            )
        }
    }

    fun incrementReconnect() {
        _sessionStats.value = _sessionStats.value.copy(
            reconnectCount = _sessionStats.value.reconnectCount + 1
        )
    }

    fun updateLifetimeTotals(dlDelta: Long, ulDelta: Long, country: String?, protocol: String?) {
        val current = _sessionStats.value
        _sessionStats.value = current.copy(
            lifetimeDownloadBytes = current.lifetimeDownloadBytes + dlDelta.coerceAtLeast(0L),
            lifetimeUploadBytes = current.lifetimeUploadBytes + ulDelta.coerceAtLeast(0L),
            mostUsedCountry = country?.takeIf { it.isNotBlank() } ?: current.mostUsedCountry,
            mostUsedProtocol = protocol?.takeIf { it.isNotBlank() } ?: current.mostUsedProtocol
        )
    }

    fun addLog(message: String, type: String = "INFO") {
        val safeMessage = redactSensitiveLog(message)
        val currentLogs = _logs.value.toMutableList()
        currentLogs.add(0, VpnLogEntry(System.currentTimeMillis(), safeMessage, type))
        if (currentLogs.size > 200) {
            currentLogs.removeAt(currentLogs.lastIndex)
        }
        _logs.value = currentLogs
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    fun updateHealthStats(stats: VpnHealthStats) {
        _healthStats.value = stats
    }

    fun updateSecurityStatus(status: VpnSecurityStatus) {
        _securityStatus.value = status
    }

    fun updateAiRecommendation(rec: AiRecommendation) {
        _aiRecommendation.value = rec
    }

    companion object {
        private val privateKeyAssignRegex =
            Regex("""((?:PrivateKey|PresharedKey|password|auth-token|secret)\s*[=:]\s*)([^\s,;]+)""", RegexOption.IGNORE_CASE)
        private val pemBlockRegex =
            Regex("""-----BEGIN [A-Z0-9 ]+-----[\s\S]*?-----END [A-Z0-9 ]+-----""")
        private val mgmtPassRegex =
            Regex("""(password\s+'[^']+'\s+)(.+)""", RegexOption.IGNORE_CASE)

        /**
         * Redacts private keys, passwords, authentication tokens, and PEM blocks from log strings.
         */
        fun redactSensitiveLog(raw: String): String {
            if (raw.isBlank()) return raw
            return raw
                .replace(pemBlockRegex, "[PEM_BLOCK_REDACTED]")
                .replace(privateKeyAssignRegex, "$1[REDACTED]")
                .replace(mgmtPassRegex, "$1[REDACTED]")
        }
    }
}
