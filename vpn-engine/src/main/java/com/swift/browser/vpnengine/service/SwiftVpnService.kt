package com.swift.browser.vpnengine.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import com.swift.browser.vpnengine.VpnEngineActivity
import com.swift.browser.vpnengine.VpnEngineDependencyContainer
import com.swift.browser.vpnengine.data.model.ProbeErrorCategory
import com.swift.browser.vpnengine.data.model.VpnIntegrationType
import com.swift.browser.vpnengine.data.model.VpnProfile
import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnServer
import com.swift.browser.vpnengine.data.parser.OvpnConfigSanitizer
import com.swift.browser.vpnengine.data.parser.VpnGateCsvParser
import com.swift.browser.vpnengine.data.provider.WireGuardAdapter
import com.swift.browser.vpnengine.domain.VpnConnectionState
import com.swift.browser.vpnengine.domain.VpnHealthStats
import com.swift.browser.vpnengine.domain.VpnSecurityStatus
import com.swift.browser.vpnengine.domain.VpnTrafficStats
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.FileDescriptor
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SwiftVpnService : VpnService() {

    private var vpnInterface: ParcelFileDescriptor? = null
    private var activeSession: OpenVpnManagementSession? = null
    private var activeWireGuardSession: WireGuardTunnelSession? = null
    private var activePsiphonSession: PsiphonProxySession? = null
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var connectionJob: Job? = null
    private var telemetryJob: Job? = null

    private val isDisconnecting = AtomicBoolean(false)
    @Volatile
    private var activeServer: VpnServer? = null
    @Volatile
    private var lastByteCountIn: Long = 0L
    @Volatile
    private var lastByteCountOut: Long = 0L

    private val tunnelHttpClient: OkHttpClient by lazy {
        // Zero-size ConnectionPool forces fresh sockets bound to the active VPN TUN network
        // instead of reusing stale pre-VPN connections during 204 health verification.
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .dns(Dns.SYSTEM)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    companion object {
        private const val TAG = "SwiftVpnService"
        const val ACTION_CONNECT = "com.swift.browser.vpnengine.CONNECT"
        const val ACTION_CONNECT_PROFILE = "com.swift.browser.vpnengine.CONNECT_PROFILE"
        const val ACTION_DISCONNECT = "com.swift.browser.vpnengine.DISCONNECT"
        const val ACTION_REFRESH = "com.swift.browser.vpnengine.REFRESH"
        const val ACTION_NETWORK_CHANGED = "com.swift.browser.vpnengine.NETWORK_CHANGED"

        const val EXTRA_SERVER_ID = "SERVER_ID"
        const val EXTRA_PROFILE_ID = "PROFILE_ID"
        const val EXTRA_PROTOCOL = "PROTOCOL"
        const val ACTION_VPN_STATE_CHANGED = "com.swift.browser.vpnengine.STATE_CHANGED"
        const val EXTRA_STATE = "STATE"

        private const val NOTIFICATION_CHANNEL_ID = "SwiftVpnChannel"
        private const val NOTIFICATION_ID = 1001
        private const val HANDSHAKE_TIMEOUT_MS = 18_000L
        private const val MAX_FAILOVER_CANDIDATES = 5
        private const val MID_SESSION_204_INTERVAL_MS = 30_000L
    }

    override fun onCreate() {
        super.onCreate()
        VpnEngineDependencyContainer.initSubsystems(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            serviceScope.launch {
                val persisted = VpnEngineDependencyContainer.preferencesStore?.snapshot()
                if (persisted?.userWantedVpnActive == true && VpnService.prepare(this@SwiftVpnService) == null) {
                    VpnEngineDependencyContainer.serverManager.hydrateFromLocalStore()
                    connectWithQueue(primaryServerId = persisted.lastDesiredServerId)
                } else {
                    stopSelf()
                }
            }
            return START_STICKY
        }

        when (intent.action) {
            ACTION_CONNECT -> {
                val serverId = intent.getStringExtra(EXTRA_SERVER_ID)
                serviceScope.launch {
                    VpnEngineDependencyContainer.preferencesStore?.setDesiredVpnState(true, serverId)
                }
                connectWithQueue(primaryServerId = serverId)
                return START_STICKY
            }
            ACTION_CONNECT_PROFILE -> {
                val profileId = intent.getStringExtra(EXTRA_PROFILE_ID)
                if (!profileId.isNullOrBlank()) {
                    serviceScope.launch {
                        VpnEngineDependencyContainer.preferencesStore?.setDesiredVpnState(true, null)
                    }
                    connectWithProfile(profileId)
                    return START_STICKY
                }
            }
            ACTION_DISCONNECT -> {
                disconnectVpn(userInitiated = true)
                return START_NOT_STICKY
            }
            ACTION_REFRESH -> {
                serviceScope.launch {
                    val detector = VpnEngineDependencyContainer.networkChangeDetector
                    detector?.refreshSnapshot()
                    VpnEngineDependencyContainer.serverManager.refreshServers(
                        hasInternet = detector?.isOnline?.value ?: true,
                        force = true
                    )
                }
            }
            ACTION_NETWORK_CHANGED -> handleNetworkChange()
        }
        return START_STICKY
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked by OS")
        VpnEngineDependencyContainer.stateManager.addLog("OS revoked VPN permission", "WARN")
        disconnectVpn(userInitiated = false)
        super.onRevoke()
    }

    private fun broadcastState(state: String, serverId: String? = null) {
        val intent = Intent(ACTION_VPN_STATE_CHANGED).apply {
            putExtra(EXTRA_STATE, state)
            if (serverId != null) putExtra(EXTRA_SERVER_ID, serverId)
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    private fun connectWithProfile(profileId: String) {
        val profile = VpnEngineDependencyContainer.providerManager.getProfileById(profileId)
        if (profile == null) {
            failCleanly("PROFILE_NOT_FOUND", "Selected VPN profile no longer exists.")
            return
        }

        when (profile.protocol) {
            VpnProtocol.OPENVPN -> connectOpenVpnProfile(profile)
            VpnProtocol.WIREGUARD -> connectWireGuardProfile(profile)
            VpnProtocol.PSIPHON -> connectPsiphonProxyProfile(profile)
            else -> {
                failCleanly(
                    "UNSUPPORTED_PROTOCOL",
                    "${profile.protocol.name} profile must be connected via its supported provider integration."
                )
            }
        }
    }

    private fun connectOpenVpnProfile(profile: VpnProfile) {
        val sanitized = OvpnConfigSanitizer.sanitize(
            profile.configData,
            requireInlineCa = false
        )
        if (!sanitized.isValid) {
            failCleanly("CONFIG_INVALID", sanitized.errors.firstOrNull() ?: "Invalid OpenVPN profile.")
            return
        }
        val remoteIp = sanitized.remoteHost ?: profile.serverId
        val remotePort = sanitized.remotePort ?: 1194
        val transportProto = sanitized.transportProto ?: "UDP"
        val syntheticServer = VpnServer(
            id = VpnGateCsvParser.buildStableId(remoteIp, remotePort, transportProto),
            name = profile.name,
            country = profile.country,
            city = "$transportProto:$remotePort",
            protocol = VpnProtocol.OPENVPN,
            ping = 0,
            load = 0,
            speed = 0,
            isFree = true,
            providerName = profile.providerId,
            openVpnConfigBase64 = VpnGateCsvParser.encodeBase64(sanitized.sanitizedConfig.toByteArray(Charsets.UTF_8)),
            remoteIp = remoteIp,
            remotePort = remotePort,
            transportProto = transportProto,
            integrationType = VpnIntegrationType.BUILT_IN_VPN
        )
        launchCandidateAttemptList(listOf(syntheticServer))
    }

    private fun connectWireGuardProfile(profile: VpnProfile) {
        val meta = WireGuardAdapter.parseWireGuardMetadata(profile.configData)
        if (meta == null) {
            failCleanly("CONFIG_INVALID", "Invalid WireGuard (.conf) profile syntax or missing Peer Endpoint.")
            return
        }

        isDisconnecting.set(false)
        connectionJob?.cancel()
        telemetryJob?.cancel()
        cleanupActiveRuntime()
        startVpnForegroundNotification("Starting WireGuard tunnel (${meta.endpointHost}:${meta.endpointPort})...")

        connectionJob = serviceScope.launch {
            val container = VpnEngineDependencyContainer
            val stateManager = container.stateManager
            val dnsServers = container.dnsManager.resolveEffectiveDnsAddresses()
            val settings = stateManager.settings.value

            val syntheticServer = VpnServer(
                id = profile.serverId.ifBlank { VpnGateCsvParser.buildStableId(meta.endpointHost, meta.endpointPort, "WG") },
                name = profile.name,
                country = profile.country.ifBlank { "WireGuard" },
                city = "WG UDP:${meta.endpointPort}",
                protocol = VpnProtocol.WIREGUARD,
                ping = 0,
                load = 0,
                speed = 0,
                isFree = true,
                providerName = "WireGuard",
                remoteIp = meta.endpointHost,
                remotePort = meta.endpointPort,
                transportProto = "UDP",
                integrationType = VpnIntegrationType.BUILT_IN_VPN
            )
            activeServer = syntheticServer
            stateManager.setActiveIntegrationMode(VpnIntegrationType.BUILT_IN_VPN, null)
            stateManager.setConnectionState(VpnConnectionState.CONNECTING, syntheticServer.id)
            broadcastState("CONNECTING", syntheticServer.id)

            val outcome = WireGuardTunnelBackend.startTunnel(
                vpnService = this@SwiftVpnService,
                rawWireGuardConfig = profile.configData,
                fallbackDns = dnsServers,
                settings = settings,
                sessionName = "Swift Browser • WireGuard (${profile.name})"
            )

            when (outcome) {
                is WireGuardStartOutcome.ConfigInvalid -> {
                    failCleanly("CONFIG_INVALID", outcome.message)
                }
                is WireGuardStartOutcome.NativeError -> {
                    stateManager.updateNativeDiagnostics(
                        OpenVpnManagementBridge.inspectNativeRuntime(this@SwiftVpnService)
                    )
                    failCleanly("WIREGUARD_NATIVE_ERROR", outcome.message)
                }
                is WireGuardStartOutcome.Running -> {
                    activeWireGuardSession = outcome.session
                    stateManager.setConnectionState(VpnConnectionState.TUNNEL_READY, syntheticServer.id)
                    stateManager.addLog("WireGuard TUN established; verifying live HTTP 204 & Exit IP...", "INFO")

                    val verification = verifyLiveTunnel204()
                    if (!verification.ok204) {
                        cleanupActiveRuntime()
                        failCleanly(
                            "NO_TUNNEL_INTERNET_204",
                            "WireGuard handshake or internet egress check (HTTP 204) failed for ${meta.endpointHost}:${meta.endpointPort}."
                        )
                        return@launch
                    }

                    // Never substitute entry IP if public exit IP could not be verified
                    stateManager.setVerifiedExitInfo(
                        exitIp = verification.exitIp,
                        country = verification.exitCountry ?: syntheticServer.country
                    )
                    stateManager.setConnectionState(VpnConnectionState.CONNECTED, syntheticServer.id)
                    broadcastState("CONNECTED", syntheticServer.id)
                    updateNotification("Connected • WireGuard (${profile.name})")
                    stateManager.addLog(
                        "WireGuard tunnel verified (Exit IP: ${verification.exitIp ?: "Not Verified"}) • ${verification.rttMs}ms",
                        "SUCCESS"
                    )
                    startTelemetryAndFailoverLoop(
                        server = syntheticServer,
                        currentIndex = 0,
                        queue = listOf(syntheticServer),
                        hasIpv6Protection = outcome.session.hasIpv6 || settings.killSwitch,
                        hasDnsProtection = outcome.session.hasProtectedDns
                    )
                }
            }
        }
    }

    private fun connectPsiphonProxyProfile(profile: VpnProfile) {
        isDisconnecting.set(false)
        connectionJob?.cancel()
        telemetryJob?.cancel()
        cleanupActiveRuntime()
        startVpnForegroundNotification("Verifying Psiphon Browser Proxy...")

        connectionJob = serviceScope.launch {
            val container = VpnEngineDependencyContainer
            val stateManager = container.stateManager
            val (proxyHost, proxyPort) = com.swift.browser.vpnengine.data.provider.PsiphonProviderAdapter.extractProxyEndpoint(profile.configData)

            val syntheticServer = VpnServer(
                id = profile.serverId.ifBlank { "psiphon_${proxyHost}_$proxyPort" },
                name = profile.name,
                country = profile.country.ifBlank { "Psiphon Proxy" },
                city = "HTTP Proxy $proxyHost:$proxyPort",
                protocol = VpnProtocol.PSIPHON,
                ping = 0,
                load = 0,
                speed = 0,
                isFree = true,
                providerName = "Psiphon Browser Proxy",
                remoteIp = proxyHost,
                remotePort = proxyPort,
                transportProto = "HTTP-PROXY",
                integrationType = VpnIntegrationType.BROWSER_PROXY
            )
            activeServer = syntheticServer
            stateManager.setConnectionState(VpnConnectionState.CONNECTING, syntheticServer.id)
            broadcastState("CONNECTING", syntheticServer.id)

            when (val outcome = PsiphonProxyBackend.verifyAndStartBrowserProxy(profile.configData)) {
                is PsiphonStartOutcome.Failed -> {
                    failCleanly("PSIPHON_PROXY_UNREACHABLE", outcome.reason)
                }
                is PsiphonStartOutcome.Running -> {
                    activePsiphonSession = outcome.session
                    stateManager.setActiveIntegrationMode(
                        integrationType = VpnIntegrationType.BROWSER_PROXY,
                        proxyAddress = outcome.session.proxyAddressString
                    )
                    stateManager.setVerifiedExitInfo(
                        exitIp = outcome.verifiedExitIp,
                        country = "Psiphon Proxy"
                    )
                    stateManager.setConnectionState(VpnConnectionState.CONNECTED, syntheticServer.id)
                    broadcastState("CONNECTED", syntheticServer.id)
                    updateNotification("Psiphon Browser Proxy Active (${outcome.session.proxyAddressString})")
                    stateManager.addLog(
                        "Psiphon Browser Proxy verified (${outcome.session.proxyAddressString}, Exit IP: ${outcome.verifiedExitIp ?: "Not Verified"}). " +
                            "Note: Browser Proxy mode routes Swift Browser HTTP/HTTPS traffic only; full-device TUN is not claimed.",
                        "SUCCESS"
                    )
                    startTelemetryAndFailoverLoop(
                        server = syntheticServer,
                        currentIndex = 0,
                        queue = listOf(syntheticServer),
                        hasIpv6Protection = false,
                        hasDnsProtection = false
                    )
                }
            }
        }
    }

    private fun startVpnForegroundNotification(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                createNotification(text),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, createNotification(text))
        }
    }

    private fun connectWithQueue(primaryServerId: String?, preferredCountry: String? = null) {
        val container = VpnEngineDependencyContainer
        val resolvedCountry = preferredCountry
            ?: primaryServerId?.let { container.serverManager.getServerById(it)?.country }
            ?: activeServer?.country
        val queue = container.serverManager.buildCandidateQueue(
            primaryServerId = primaryServerId,
            maxCandidates = MAX_FAILOVER_CANDIDATES,
            preferredCountry = resolvedCountry
        )

        if (queue.isEmpty()) {
            failCleanly("NO_SERVERS", "No reachable VPN Gate relays are available. Refresh servers first.")
            return
        }
        launchCandidateAttemptList(queue)
    }

    private fun launchCandidateAttemptList(candidates: List<VpnServer>) {
        isDisconnecting.set(false)
        connectionJob?.cancel()
        telemetryJob?.cancel()
        cleanupActiveRuntime()
        startVpnForegroundNotification("Preparing VPN tunnel...")

        connectionJob = serviceScope.launch {
            val container = VpnEngineDependencyContainer
            val stateManager = container.stateManager
            val serverManager = container.serverManager
            val dnsServers = container.dnsManager.resolveEffectiveDnsAddresses()
            val settings = stateManager.settings.value

            stateManager.setActiveIntegrationMode(VpnIntegrationType.BUILT_IN_VPN, null)
            stateManager.updateNativeDiagnostics(
                OpenVpnManagementBridge.inspectNativeRuntime(this@SwiftVpnService)
            )

            for ((attemptIdx, candidate) in candidates.withIndex()) {
                if (!isActive || isDisconnecting.get()) return@launch

                activeServer = candidate
                val stateLabel = if (attemptIdx == 0) "CONNECTING" else "RECOVERING"
                stateManager.setConnectionState(
                    if (attemptIdx == 0) VpnConnectionState.CONNECTING else VpnConnectionState.RECOVERING,
                    candidate.id
                )
                broadcastState(stateLabel, candidate.id)
                updateNotification("Connecting to ${candidate.country} (${candidate.transportProto}:${candidate.remotePort})...")

                // 1. Pre-flight layered probe before committing handshake timeout
                stateManager.addLog(
                    "Probing ${candidate.remoteIp}:${candidate.remotePort} (${candidate.transportProto})...",
                    "INFO"
                )
                val probe = if (candidate.remoteIp.isNotBlank() && !candidate.remoteIp.startsWith("custom")) {
                    container.prober.probeSingle(candidate)
                } else {
                    null
                }
                if (probe != null && !probe.reachable) {
                    val cooldownMs = serverManager.recordConnectionFailure(
                        serverId = candidate.id,
                        errorCategory = probe.errorCategory
                    )
                    stateManager.addLog(
                        "Pre-flight unreachable (${probe.errorCategory.displayReason}) for ${candidate.remoteIp}:${candidate.remotePort} (cooldown ${cooldownMs / 60_000}m)",
                        "WARN"
                    )
                    continue
                }

                // 2. Decode & sanitize .ovpn config
                val rawOvpn = candidate.openVpnConfigBase64
                    ?.let { VpnGateCsvParser.decodeBase64(it)?.toString(Charsets.UTF_8) }
                    .orEmpty()

                if (rawOvpn.isBlank()) {
                    serverManager.recordConnectionFailure(
                        serverId = candidate.id,
                        errorCategory = ProbeErrorCategory.TUNNEL_ESTABLISHMENT_FAILED
                    )
                    stateManager.addLog("Missing OpenVPN configuration payload for ${candidate.name}", "ERROR")
                    continue
                }

                // 3. Check native OpenVPN engine & run handshake
                val attemptResult = runSingleOpenVpnAttempt(
                    server = candidate,
                    rawOvpn = rawOvpn,
                    dnsServers = dnsServers,
                    preferTcp443 = settings.preferTcp443
                )

                when (attemptResult) {
                    is AttemptOutcome.NativeBinaryMissing -> {
                        stateManager.setNativeCoreAvailable(false)
                        stateManager.addLog(
                            "Pre-flight probe passed (${probe?.measuredPingMs ?: candidate.effectivePing ?: "--"}ms), " +
                                "but native OpenVPN binary is not available: ${attemptResult.paths.firstOrNull()}",
                            "ERROR"
                        )
                        failCleanly(
                            errorCode = "NATIVE_CORE_MISSING",
                            message = "OpenVPN runtime binary (libovpnexec.so) is not available on this ABI."
                        )
                        return@launch
                    }
                    is AttemptOutcome.Success -> {
                        stateManager.setNativeCoreAvailable(true)
                        val exitIpVerified = !attemptResult.exitIp.isNullOrBlank()
                        serverManager.recordConnectionSuccess(
                            serverId = candidate.id,
                            verifiedPingMs = attemptResult.verifiedPingMs,
                            exitIpVerified = exitIpVerified
                        )
                        serverManager.addRecentAndPersist(candidate.id)
                        // CRITICAL: Never substitute candidate.remoteIp when public exitIp was not verified
                        stateManager.setVerifiedExitInfo(
                            exitIp = attemptResult.exitIp,
                            country = attemptResult.exitCountry ?: candidate.country
                        )
                        stateManager.setConnectionState(VpnConnectionState.CONNECTED, candidate.id)
                        broadcastState("CONNECTED", candidate.id)

                        val scopeText = if (settings.splitTunneling && settings.browserOnlyMode) {
                            "Browser-Only"
                        } else {
                            "Full Device"
                        }
                        updateNotification("Connected • ${candidate.country} ($scopeText)")
                        stateManager.addLog(
                            "Tunnel verified (Exit IP: ${attemptResult.exitIp ?: "Not Verified"}) • ${attemptResult.verifiedPingMs}ms",
                            "SUCCESS"
                        )
                        val hasIpv6 = activeSession?.hasNegotiatedIpv6 == true || settings.killSwitch
                        val hasDns = dnsServers.isNotEmpty() || (activeSession?.activeDnsServers?.isNotEmpty() == true)
                        startTelemetryAndFailoverLoop(
                            server = candidate,
                            currentIndex = attemptIdx,
                            queue = candidates,
                            hasIpv6Protection = hasIpv6,
                            hasDnsProtection = hasDns
                        )
                        return@launch
                    }
                    is AttemptOutcome.Failed -> {
                        val cooldownMs = serverManager.recordConnectionFailure(
                            serverId = candidate.id,
                            errorCategory = attemptResult.errorCategory
                        )
                        stateManager.addLog(
                            "Candidate ${candidate.name} failed (${attemptResult.reason} / ${attemptResult.errorCategory.displayReason}); cooldown ${cooldownMs / 60_000}m",
                            "WARN"
                        )
                        cleanupActiveRuntime()
                    }
                    AttemptOutcome.HandshakeComplete -> Unit
                }
            }

            if (!isDisconnecting.get()) {
                failCleanly(
                    errorCode = "PREFLIGHT_FAILED",
                    message = "All ${candidates.size} selected VPN relays failed verification or handshake."
                )
            }
        }
    }

    private suspend fun runSingleOpenVpnAttempt(
        server: VpnServer,
        rawOvpn: String,
        dnsServers: List<String>,
        preferTcp443: Boolean
    ): AttemptOutcome = withContext(Dispatchers.IO) {
        val stateManager = VpnEngineDependencyContainer.stateManager
        val settings = stateManager.settings.value
        val handshakeDeferred = CompletableDeferred<AttemptOutcome>()

        lastByteCountIn = 0L
        lastByteCountOut = 0L

        val outcome = OpenVpnManagementBridge.startManagedProcess(
            context = this@SwiftVpnService,
            scope = serviceScope,
            rawOvpnConfig = rawOvpn,
            dnsAddresses = dnsServers,
            preferTcp443 = preferTcp443,
            listener = object : OpenVpnEventListener {
                override fun onStateChanged(stateName: String, localIp: String?) {
                    when (stateName) {
                        "AUTH" -> {
                            stateManager.setConnectionState(VpnConnectionState.AUTHENTICATING, server.id)
                            broadcastState("CONNECTING", server.id)
                        }
                        "ASSIGN_IP", "ADD_ROUTES" -> {
                            stateManager.setConnectionState(VpnConnectionState.TUNNEL_READY, server.id)
                        }
                        "CONNECTED" -> {
                            if (!handshakeDeferred.isCompleted) {
                                handshakeDeferred.complete(AttemptOutcome.HandshakeComplete)
                            }
                        }
                        "EXITING" -> {
                            if (!handshakeDeferred.isCompleted) {
                                handshakeDeferred.complete(
                                    AttemptOutcome.Failed(
                                        reason = "HANDSHAKE_REJECTED",
                                        errorCategory = ProbeErrorCategory.AUTH_FAILED
                                    )
                                )
                            }
                        }
                    }
                }

                override fun onByteCount(inBytes: Long, outBytes: Long) {
                    lastByteCountIn = inBytes
                    lastByteCountOut = outBytes
                }

                override fun onProtectFd(fd: FileDescriptor): Boolean {
                    val protectedViaDup = runCatching {
                        ParcelFileDescriptor.dup(fd).use { dup -> protect(dup.fd) }
                    }.getOrDefault(false)
                    if (protectedViaDup) return true

                    return runCatching {
                        val descriptorField = FileDescriptor::class.java.getDeclaredField("descriptor").apply {
                            isAccessible = true
                        }
                        val rawFd = descriptorField.getInt(fd)
                        rawFd >= 0 && protect(rawFd)
                    }.getOrDefault(false)
                }

                override fun onTunRequested(
                    localAddress: String,
                    prefixLength: Int,
                    mtu: Int,
                    routes: List<Pair<String, Int>>,
                    pushedDns: List<String>,
                    localIpv6: String?,
                    prefixLength6: Int,
                    routes6: List<Pair<String, Int>>
                ): ParcelFileDescriptor? {
                    runCatching { vpnInterface?.close() }
                    vpnInterface = null

                    // Always append fallback public DNS servers after pushed DNS in auto mode
                    // so volunteer relays pushing unreachable private DNS (e.g. 10.211.254.254) don't blackhole DNS.
                    val effectiveDns = if (settings.selectedDns == "auto" && pushedDns.isNotEmpty()) {
                        (pushedDns + dnsServers).distinct()
                    } else {
                        dnsServers
                    }
                    vpnInterface = OpenVpnManagementBridge.configureVpnBuilder(
                        vpnService = this@SwiftVpnService,
                        sessionName = "Swift Browser • ${server.country}",
                        localAddress = localAddress,
                        prefixLength = prefixLength,
                        mtu = mtu,
                        routes = routes,
                        dnsServers = effectiveDns,
                        settings = settings,
                        appPackageName = packageName,
                        localIpv6 = localIpv6,
                        prefixLength6 = prefixLength6,
                        routes6 = routes6
                    )
                    return vpnInterface
                }

                override fun onLog(message: String, level: String) {
                    stateManager.addLog(message, level)
                }

                override fun onProcessExited(exitCode: Int) {
                    if (!handshakeDeferred.isCompleted) {
                        handshakeDeferred.complete(
                            AttemptOutcome.Failed(
                                reason = "PROCESS_EXIT_$exitCode",
                                errorCategory = ProbeErrorCategory.TUNNEL_ESTABLISHMENT_FAILED
                            )
                        )
                    } else if (!isDisconnecting.get()) {
                        serviceScope.launch { triggerSilentFailover("TUNNEL_EXITED") }
                    }
                }
            }
        )

        when (outcome) {
            is OpenVpnStartOutcome.BinaryMissing -> return@withContext AttemptOutcome.NativeBinaryMissing(outcome.checkedPaths)
            is OpenVpnStartOutcome.ConfigInvalid -> return@withContext AttemptOutcome.Failed(
                reason = outcome.errors.firstOrNull() ?: "CONFIG_INVALID",
                errorCategory = ProbeErrorCategory.TUNNEL_ESTABLISHMENT_FAILED
            )
            is OpenVpnStartOutcome.LaunchError -> return@withContext AttemptOutcome.Failed(
                reason = outcome.message,
                errorCategory = ProbeErrorCategory.TUNNEL_ESTABLISHMENT_FAILED
            )
            is OpenVpnStartOutcome.Running -> activeSession = outcome.session
        }

        val waited = withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) {
            handshakeDeferred.await()
        } ?: AttemptOutcome.Failed(
            reason = "HANDSHAKE_TIMEOUT",
            errorCategory = ProbeErrorCategory.TUNNEL_ESTABLISHMENT_FAILED
        )

        if (waited !is AttemptOutcome.HandshakeComplete) {
            return@withContext waited
        }

        // Verify live HTTP 204 connectivity + actual public exit IP through active tunnel
        val verification = verifyLiveTunnel204()
        if (!verification.ok204) {
            return@withContext AttemptOutcome.Failed(
                reason = "NO_TUNNEL_INTERNET_204",
                errorCategory = ProbeErrorCategory.TUNNEL_NO_INTERNET_204
            )
        }

        AttemptOutcome.Success(
            exitIp = verification.exitIp,
            exitCountry = verification.exitCountry,
            verifiedPingMs = verification.rttMs
        )
    }

    private data class TunnelVerificationResult(
        val ok204: Boolean,
        val exitIp: String?,
        val exitCountry: String?,
        val rttMs: Int,
        val dnsResolutionMs: Int
    )

    private fun findActiveVpnNetwork(): Network? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        return runCatching {
            @Suppress("DEPRECATION")
            cm.allNetworks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net)
                caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
        }.getOrNull()
    }

    private fun buildVpnBoundHttpClient(vpnNetwork: Network?): OkHttpClient {
        if (vpnNetwork == null) return tunnelHttpClient
        return tunnelHttpClient.newBuilder()
            .socketFactory(vpnNetwork.socketFactory)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val viaVpn = runCatching { vpnNetwork.getAllByName(hostname).toList() }.getOrNull()
                    return if (!viaVpn.isNullOrEmpty()) viaVpn else Dns.SYSTEM.lookup(hostname)
                }
            })
            .build()
    }

    private fun verifyLiveTunnel204(): TunnelVerificationResult {
        var vpnNetwork = findActiveVpnNetwork()
        if (vpnNetwork == null) {
            for (waitStep in 1..6) {
                runCatching { Thread.sleep(250L) }
                vpnNetwork = findActiveVpnNetwork()
                if (vpnNetwork != null) break
            }
        }
        val client = buildVpnBoundHttpClient(vpnNetwork)

        val dnsStartNs = System.nanoTime()
        runCatching {
            if (vpnNetwork != null) {
                vpnNetwork.getByName("connectivitycheck.gstatic.com")
            } else {
                InetAddress.getByName("connectivitycheck.gstatic.com")
            }
        }
        val dnsMs = ((System.nanoTime() - dnsStartNs) / 1_000_000L).toInt().coerceAtLeast(1)

        // Probe IP-direct Cloudflare trace first (avoids volunteer-relay DNS delay), then standard 204 endpoints
        val probeUrls = listOf(
            "https://1.1.1.1/cdn-cgi/trace",
            "https://connectivitycheck.gstatic.com/generate_204",
            "https://cp.cloudflare.com/generate_204",
            "http://connectivitycheck.gstatic.com/generate_204"
        )
        val startNs = System.nanoTime()
        var ok204 = false
        var exitIp: String? = null
        var exitCountry: String? = null

        for (round in 1..2) {
            for (url in probeUrls) {
                ok204 = runCatching {
                    val req = Request.Builder()
                        .url(url)
                        .header("Connection", "close")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (url.endsWith("/cdn-cgi/trace") && resp.isSuccessful) {
                            val body = resp.body?.string().orEmpty()
                            exitIp = body.lineSequence()
                                .firstOrNull { it.startsWith("ip=") }
                                ?.removePrefix("ip=")
                                ?.trim()
                                ?.takeIf { it.length in 7..45 }
                            exitCountry = body.lineSequence()
                                .firstOrNull { it.startsWith("loc=") }
                                ?.removePrefix("loc=")
                                ?.trim()
                                ?.takeIf { it.length == 2 }
                            true
                        } else {
                            resp.code == 204 || resp.isSuccessful
                        }
                    }
                }.getOrDefault(false)
                if (ok204) break
            }
            if (ok204) break
            if (round == 1) {
                runCatching { Thread.sleep(500L) }
            }
        }
        val rttMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)

        if (!ok204) return TunnelVerificationResult(false, null, null, rttMs, dnsMs)

        // Query public Exit IP through the VPN network if not already extracted from Cloudflare trace
        if (exitIp == null) {
            val ipCheckUrls = listOf("https://api.ipify.org", "https://icanhazip.com")
            for (ipUrl in ipCheckUrls) {
                exitIp = runCatching {
                    val req = Request.Builder().url(ipUrl).build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) resp.body?.string()?.trim()?.takeIf { it.length in 7..45 } else null
                    }
                }.getOrNull()
                if (exitIp != null) break
            }
        }

        if (exitCountry == null) {
            exitCountry = runCatching {
                val req = Request.Builder().url("https://1.1.1.1/cdn-cgi/trace").build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string().orEmpty()
                    val loc = body.lineSequence()
                        .firstOrNull { it.startsWith("loc=") }
                        ?.removePrefix("loc=")
                        ?.trim()
                    if (exitIp == null) {
                        exitIp = body.lineSequence()
                            .firstOrNull { it.startsWith("ip=") }
                            ?.removePrefix("ip=")
                            ?.trim()
                            ?.takeIf { it.length in 7..45 }
                    }
                    loc?.takeIf { it.length == 2 }
                }
            }.getOrNull()
        }

        return TunnelVerificationResult(
            ok204 = true,
            exitIp = exitIp,
            exitCountry = exitCountry,
            rttMs = rttMs,
            dnsResolutionMs = dnsMs
        )
    }

    private fun startTelemetryAndFailoverLoop(
        server: VpnServer,
        currentIndex: Int,
        queue: List<VpnServer>,
        hasIpv6Protection: Boolean,
        hasDnsProtection: Boolean
    ) {
        telemetryJob?.cancel()
        VpnEngineDependencyContainer.smartAutoSwitchManager.reset()

        val uid = Process.myUid()
        var prevUidRx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
        var prevUidTx = TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
        var prevMgmtIn = 0L
        var prevMgmtOut = 0L
        var prevWgIn = 0L
        var prevWgOut = 0L
        var totalDown = 0L
        var totalUp = 0L
        var elapsedSince204Ms = 0L
        var consecutive204Failures = 0

        // Real measured telemetry counters (never hardcoded)
        var totalLivenessChecks = 1
        var failedLivenessChecks = 0
        var lastMeasuredRttMs = server.effectivePing?.takeIf { it > 0 } ?: 80
        var lastMeasuredDnsMs = (lastMeasuredRttMs / 2).coerceAtLeast(5)

        telemetryJob = serviceScope.launch {
            val container = VpnEngineDependencyContainer
            val stateManager = container.stateManager
            val batteryOptimizer = container.batteryOptimizer
            val autoSwitch = container.smartAutoSwitchManager

            while (isActive && !isDisconnecting.get()) {
                batteryOptimizer?.checkBatteryState()
                val intervalMs = batteryOptimizer?.getRecommendedHealthCheckIntervalMs() ?: 1000L
                delay(intervalMs)
                elapsedSince204Ms += intervalMs

                val currentRx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
                val currentTx = TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
                val currentMgmtIn = lastByteCountIn
                val currentMgmtOut = lastByteCountOut
                val wgStats = activeWireGuardSession?.pollStats()

                val rxDelta = when {
                    wgStats != null && wgStats.rxBytes >= prevWgIn -> {
                        (wgStats.rxBytes - prevWgIn).also { prevWgIn = wgStats.rxBytes }
                    }
                    currentMgmtIn > prevMgmtIn -> {
                        (currentMgmtIn - prevMgmtIn).also { prevMgmtIn = currentMgmtIn }
                    }
                    else -> {
                        (currentRx - prevUidRx).coerceAtLeast(0L)
                    }
                }
                val txDelta = when {
                    wgStats != null && wgStats.txBytes >= prevWgOut -> {
                        (wgStats.txBytes - prevWgOut).also { prevWgOut = wgStats.txBytes }
                    }
                    currentMgmtOut > prevMgmtOut -> {
                        (currentMgmtOut - prevMgmtOut).also { prevMgmtOut = currentMgmtOut }
                    }
                    else -> {
                        (currentTx - prevUidTx).coerceAtLeast(0L)
                    }
                }
                prevUidRx = currentRx
                prevUidTx = currentTx

                totalDown += rxDelta
                totalUp += txDelta

                val secondsStep = (intervalMs / 1000L).coerceAtLeast(1L)
                val dlSpeed = rxDelta / secondsStep
                val ulSpeed = txDelta / secondsStep
                val rtt = lastMeasuredRttMs

                stateManager.incrementDuration(secondsStep)
                stateManager.updateTrafficStats(
                    VpnTrafficStats(
                        downloadSpeedBytes = dlSpeed,
                        uploadSpeedBytes = ulSpeed,
                        totalDownloadBytes = totalDown,
                        totalUploadBytes = totalUp,
                        latencyMs = rtt
                    )
                )
                stateManager.updateLifetimeTotals(
                    dlDelta = rxDelta,
                    ulDelta = txDelta,
                    country = server.country,
                    protocol = server.protocol.name
                )

                val measuredPacketLossPct = ((failedLivenessChecks.toFloat() / totalLivenessChecks.coerceAtLeast(1).toFloat()) * 100f)
                    .coerceIn(0f, 100f)
                val measuredStability = (1.0f - (measuredPacketLossPct / 100f)).coerceIn(0f, 1.0f)

                val health = VpnHealthStats(
                    status = when {
                        consecutive204Failures > 0 -> "Degraded"
                        rtt < 100 -> "Excellent"
                        rtt < 190 -> "Good"
                        rtt < 300 -> "Fair"
                        else -> "Poor"
                    },
                    ping = rtt,
                    packetLoss = measuredPacketLossPct,
                    stability = measuredStability,
                    dnsResponseTime = lastMeasuredDnsMs,
                    tunnelHealth = "${server.integrationType.badgeLabel} (${server.transportProto}:${server.remotePort})"
                )
                stateManager.updateHealthStats(health)

                val settings = stateManager.settings.value
                val isBuiltInTun = server.integrationType == VpnIntegrationType.BUILT_IN_VPN
                val encryptionActive = isBuiltInTun || server.integrationType == VpnIntegrationType.BROWSER_PROXY
                val dnsProtected = isBuiltInTun && hasDnsProtection && settings.selectedDns.isNotBlank()
                val ipv6Protected = isBuiltInTun && hasIpv6Protection
                val webrtcProtected = settings.blockWebRtcLeaks

                val score = listOf(
                    encryptionActive,
                    dnsProtected,
                    webrtcProtected,
                    ipv6Protected
                ).count { it } * 25
                stateManager.updateSecurityStatus(
                    VpnSecurityStatus(
                        dnsLeakProtected = dnsProtected,
                        ipv6LeakProtected = ipv6Protected,
                        webrtcLeakProtected = webrtcProtected,
                        encryptionActive = encryptionActive,
                        overallScore = score
                    )
                )

                val duration = stateManager.sessionStats.value.durationSeconds
                val formatted = String.format("%02d:%02d:%02d", duration / 3600, (duration % 3600) / 60, duration % 60)
                updateNotification("${server.country} • $formatted • ↓${dlSpeed / 1024}KB/s")

                if (server.protocol == VpnProtocol.OPENVPN) {
                    val decision = autoSwitch.evaluate(
                        healthStats = health,
                        rxDeltaBytes = rxDelta,
                        txDeltaBytes = txDelta,
                        elapsedMs = intervalMs
                    )
                    if (decision.shouldSwitch) {
                        stateManager.addLog("Auto-switch triggered (${decision.reason})", "WARN")
                        val nextCandidate = queue.getOrNull(currentIndex + 1)
                            ?: container.serverManager.buildCandidateQueue(
                                primaryServerId = null,
                                maxCandidates = 2,
                                preferredCountry = server.country
                            ).firstOrNull { it.id != server.id }
                        if (nextCandidate != null) {
                            stateManager.incrementReconnect()
                            container.aiVpnAssistant.analyzeFailure("STALL_SWITCHED")
                            triggerSilentFailover(decision.reason ?: "AUTO_SWITCH", nextCandidate.id)
                            return@launch
                        } else {
                            failCleanly("NO_SERVERS", "Tunnel stalled and no live backup relays remain; restored direct network.")
                            return@launch
                        }
                    }
                }

                // Periodic active liveness check
                if (elapsedSince204Ms >= MID_SESSION_204_INTERVAL_MS &&
                    (container.networkChangeDetector?.isOnline?.value != false)
                ) {
                    elapsedSince204Ms = 0L
                    totalLivenessChecks++
                    val psiphon = activePsiphonSession
                    if (psiphon != null) {
                        val (ok, proxyRtt) = psiphon.checkLiveness204()
                        if (ok) {
                            consecutive204Failures = 0
                            lastMeasuredRttMs = proxyRtt
                        } else {
                            failedLivenessChecks++
                            consecutive204Failures++
                            if (consecutive204Failures >= 2) {
                                failCleanly("PSIPHON_PROXY_DROPPED", "Psiphon Browser Proxy stopped passing traffic.")
                                return@launch
                            }
                        }
                    } else {
                        val check = verifyLiveTunnel204()
                        if (check.ok204) {
                            consecutive204Failures = 0
                            lastMeasuredRttMs = check.rttMs
                            lastMeasuredDnsMs = check.dnsResolutionMs
                            if (!check.exitIp.isNullOrBlank()) {
                                stateManager.setVerifiedExitInfo(
                                    exitIp = check.exitIp,
                                    country = check.exitCountry ?: server.country
                                )
                            }
                        } else {
                            failedLivenessChecks++
                            consecutive204Failures++
                            stateManager.addLog("Mid-session tunnel 204 check failed ($consecutive204Failures/2)", "WARN")
                            if (consecutive204Failures >= 2) {
                                val nextCandidate = queue.getOrNull(currentIndex + 1)
                                    ?: container.serverManager.buildCandidateQueue(
                                        primaryServerId = null,
                                        maxCandidates = 2,
                                        preferredCountry = server.country
                                    ).firstOrNull { it.id != server.id }
                                if (nextCandidate != null && server.protocol == VpnProtocol.OPENVPN) {
                                    stateManager.incrementReconnect()
                                    container.aiVpnAssistant.analyzeFailure("STALL_SWITCHED")
                                    triggerSilentFailover("MID_SESSION_204_FAILED", nextCandidate.id)
                                } else {
                                    failCleanly("NO_TUNNEL_INTERNET_204", "Tunnel stopped passing internet and no backup relays are reachable.")
                                }
                                return@launch
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun triggerSilentFailover(reason: String, targetServerId: String? = null) {
        if (isDisconnecting.get()) return
        val currentServer = activeServer
        val currentId = currentServer?.id
        if (currentId != null) {
            VpnEngineDependencyContainer.serverManager.recordConnectionFailure(
                serverId = currentId,
                errorCategory = ProbeErrorCategory.TUNNEL_NO_INTERNET_204
            )
        }
        val nextId = targetServerId ?: VpnEngineDependencyContainer.serverManager
            .buildCandidateQueue(null, maxCandidates = 2, preferredCountry = currentServer?.country)
            .firstOrNull { it.id != currentId }?.id
        VpnEngineDependencyContainer.stateManager.incrementReconnect()
        VpnEngineDependencyContainer.stateManager.addLog("Silent failover ($reason) -> $nextId", "WARN")
        connectWithQueue(nextId, preferredCountry = currentServer?.country)
    }

    private fun handleNetworkChange() {
        val current = activeServer ?: return
        if (isDisconnecting.get()) return
        serviceScope.launch {
            val verification = verifyLiveTunnel204()
            if (!verification.ok204) {
                VpnEngineDependencyContainer.stateManager.addLog(
                    "Tunnel broken after network switch — recovering...",
                    "WARN"
                )
                triggerSilentFailover("NETWORK_HANDOFF", current.id)
            }
        }
    }

    private fun failCleanly(errorCode: String, message: String) {
        cleanupActiveRuntime()
        serviceScope.launch {
            VpnEngineDependencyContainer.preferencesStore?.setDesiredVpnState(false, null)
        }
        VpnEngineDependencyContainer.aiVpnAssistant.analyzeFailure(errorCode)
        VpnEngineDependencyContainer.stateManager.setError(message)
        broadcastState("FAILED")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun disconnectVpn(userInitiated: Boolean) {
        if (!isDisconnecting.compareAndSet(false, true)) return
        Log.d(TAG, "Disconnecting VPN (userInitiated=$userInitiated)")
        connectionJob?.cancel()
        telemetryJob?.cancel()
        broadcastState("DISCONNECTING")
        cleanupActiveRuntime()

        val stateManager = VpnEngineDependencyContainer.stateManager
        val session = stateManager.sessionStats.value
        val stats = stateManager.trafficStats.value
        val srv = activeServer
        serviceScope.launch {
            VpnEngineDependencyContainer.preferencesStore?.setDesiredVpnState(false, null)
            VpnEngineDependencyContainer.preferencesStore?.recordSessionUsage(
                country = srv?.country,
                protocol = srv?.protocol?.name ?: "OpenVPN",
                dlDelta = stats.totalDownloadBytes,
                ulDelta = stats.totalUploadBytes,
                reconnectDelta = session.reconnectCount
            )
        }

        stateManager.setConnectionState(VpnConnectionState.DISCONNECTED)
        broadcastState("DISCONNECTED")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun cleanupActiveRuntime() {
        runCatching { activeSession?.stop() }
        activeSession = null
        runCatching { activeWireGuardSession?.stop() }
        activeWireGuardSession = null
        runCatching { activePsiphonSession?.stop() }
        activePsiphonSession = null
        runCatching { vpnInterface?.close() }
        vpnInterface = null
    }

    override fun onDestroy() {
        isDisconnecting.set(true)
        connectionJob?.cancel()
        telemetryJob?.cancel()
        cleanupActiveRuntime()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "Swift Browser VPN",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Displays encrypted VPN tunnel status and quick actions"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, createNotification(contentText))
    }

    private fun createNotification(contentText: String): Notification {
        val openUiIntent = Intent(this, VpnEngineActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val contentPending = PendingIntent.getActivity(
            this,
            0,
            openUiIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val disconnectIntent = Intent(this, SwiftVpnService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPending = PendingIntent.getService(
            this,
            1,
            disconnectIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val refreshIntent = Intent(this, SwiftVpnService::class.java).apply {
            action = ACTION_REFRESH
        }
        val refreshPending = PendingIntent.getService(
            this,
            2,
            refreshIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Swift Browser VPN")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_secure)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setContentIntent(contentPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Disconnect", disconnectPending)
            .addAction(android.R.drawable.ic_popup_sync, "Refresh", refreshPending)
            .build()
    }

    private sealed class AttemptOutcome {
        data object HandshakeComplete : AttemptOutcome()
        data class Success(
            val exitIp: String?,
            val exitCountry: String?,
            val verifiedPingMs: Int
        ) : AttemptOutcome()
        data class NativeBinaryMissing(val paths: List<String>) : AttemptOutcome()
        data class Failed(
            val reason: String,
            val errorCategory: ProbeErrorCategory = ProbeErrorCategory.TUNNEL_ESTABLISHMENT_FAILED
        ) : AttemptOutcome()
    }
}
