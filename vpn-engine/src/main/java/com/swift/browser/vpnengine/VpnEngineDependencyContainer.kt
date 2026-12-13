package com.swift.browser.vpnengine

import android.content.Context
import com.swift.browser.vpnengine.data.local.VpnConfigStorageManager
import com.swift.browser.vpnengine.data.local.VpnDao
import com.swift.browser.vpnengine.data.local.VpnDatabase
import com.swift.browser.vpnengine.data.local.VpnPreferencesStore
import com.swift.browser.vpnengine.data.provider.ExternalVpnAppProvider
import com.swift.browser.vpnengine.data.provider.OpenVpnAdapter
import com.swift.browser.vpnengine.data.provider.PsiphonProviderAdapter
import com.swift.browser.vpnengine.data.provider.VpnGateProber
import com.swift.browser.vpnengine.data.provider.VpnGateProvider
import com.swift.browser.vpnengine.data.provider.WireGuardAdapter
import com.swift.browser.vpnengine.domain.AiVpnAssistant
import com.swift.browser.vpnengine.domain.BatteryOptimizer
import com.swift.browser.vpnengine.domain.DnsManager
import com.swift.browser.vpnengine.domain.NetworkChangeDetector
import com.swift.browser.vpnengine.domain.ProviderManager
import com.swift.browser.vpnengine.domain.SmartAlertManager
import com.swift.browser.vpnengine.domain.SmartAutoSwitchManager
import com.swift.browser.vpnengine.domain.VpnAccountManager
import com.swift.browser.vpnengine.domain.VpnBackupManager
import com.swift.browser.vpnengine.domain.VpnDiagnosticsManager
import com.swift.browser.vpnengine.domain.VpnDownloadManager
import com.swift.browser.vpnengine.domain.VpnProfileValidator
import com.swift.browser.vpnengine.domain.VpnRefreshWorker
import com.swift.browser.vpnengine.domain.VpnServerManager
import com.swift.browser.vpnengine.domain.VpnStateManager
import com.swift.browser.vpnengine.service.OpenVpnManagementBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Centralized dependency container for :vpn-engine.
 * Replaces the duplicate declaration previously embedded in VpnEngineActivity.kt.
 */
object VpnEngineDependencyContainer {
    private val initScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var initialized = false

    val prober = VpnGateProber()
    val providerLayer = VpnGateProvider()
    val stateManager = VpnStateManager()
    val accountManager = VpnAccountManager()
    val downloadManager = VpnDownloadManager()
    val profileValidator = VpnProfileValidator()
    val aiVpnAssistant = AiVpnAssistant()
    val smartAutoSwitchManager = SmartAutoSwitchManager()
    val dnsManager = DnsManager()

    @Volatile
    var database: VpnDatabase? = null
        private set

    @Volatile
    var vpnDao: VpnDao? = null
        private set

    @Volatile
    var preferencesStore: VpnPreferencesStore? = null
        private set

    @Volatile
    var configStorageManager: VpnConfigStorageManager? = null
        private set

    @Volatile
    private var _serverManager: VpnServerManager? = null

    val serverManager: VpnServerManager
        get() = _serverManager ?: VpnServerManager(providerLayer, prober).also { _serverManager = it }

    @Volatile
    private var _providerManager: ProviderManager? = null

    val providerManager: ProviderManager
        get() = _providerManager ?: ProviderManager().apply {
            registerProvider(OpenVpnAdapter())
            registerProvider(WireGuardAdapter())
            registerProvider(PsiphonProviderAdapter())
            ExternalVpnAppProvider.defaultExternalProviders().forEach { registerProvider(it) }
        }.also { _providerManager = it }

    var batteryOptimizer: BatteryOptimizer? = null
        private set
    var networkChangeDetector: NetworkChangeDetector? = null
        private set
    var smartAlertManager: SmartAlertManager? = null
        private set
    var backupManager: VpnBackupManager? = null
        private set
    var diagnosticsManager: VpnDiagnosticsManager? = null
        private set

    fun initSubsystems(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext

            val db = VpnDatabase.getInstance(appCtx)
            val dao = db.vpnDao()
            val prefs = VpnPreferencesStore(appCtx)
            val storage = VpnConfigStorageManager(appCtx)
            database = db
            vpnDao = dao
            preferencesStore = prefs
            configStorageManager = storage

            _serverManager = VpnServerManager(
                providerLayer = providerLayer,
                prober = prober,
                vpnDao = dao,
                prefsStore = prefs,
                configStorageManager = storage
            )
            _providerManager = ProviderManager(vpnDao = dao).apply {
                registerProvider(OpenVpnAdapter())
                registerProvider(WireGuardAdapter())
                registerProvider(PsiphonProviderAdapter())
                ExternalVpnAppProvider.defaultExternalProviders().forEach { registerProvider(it) }
                refreshDescriptors(appCtx)
            }

            batteryOptimizer = BatteryOptimizer(appCtx)
            networkChangeDetector = NetworkChangeDetector(appCtx)
            smartAlertManager = SmartAlertManager(appCtx)
            backupManager = VpnBackupManager(appCtx)
            diagnosticsManager = VpnDiagnosticsManager(appCtx)

            networkChangeDetector?.startListening()
            smartAlertManager?.startMonitoring()

            val nativeDiag = OpenVpnManagementBridge.inspectNativeRuntime(appCtx)
            stateManager.updateNativeDiagnostics(nativeDiag)
            stateManager.setExternalSystemVpnActive(
                _providerManager?.isSystemVpnTransportActive(appCtx) == true
            )

            initialized = true

            initScope.launch {
                val persisted = prefs.snapshot()
                stateManager.applyPersistedState(persisted)
                dnsManager.setDns(persisted.selectedDnsId)
                serverManager.hydrateFromLocalStore()
                providerManager.hydrateProfiles()
                VpnRefreshWorker.schedule(appCtx, persisted.settings)

                if (persisted.settings.refreshOnAppOpen) {
                    val detector = networkChangeDetector
                    detector?.refreshSnapshot()
                    serverManager.refreshServers(
                        hasInternet = detector?.isOnline?.value ?: true,
                        force = false,
                        isCellularOrMetered = detector?.isCellularOrMetered?.value ?: false,
                        refreshOnWifiOnly = persisted.settings.refreshOnWifiOnly,
                        connectionMode = persisted.settings.connectionMode,
                        preferTcp443 = persisted.settings.preferTcp443
                    )
                    if (serverManager.servers.value.isNotEmpty()) {
                        serverManager.probeAllServersProgressively()
                    }
                }
            }
        }
    }
}
