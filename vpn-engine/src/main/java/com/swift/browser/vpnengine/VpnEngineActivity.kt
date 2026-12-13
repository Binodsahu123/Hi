package com.swift.browser.vpnengine

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.swift.browser.vpnengine.data.model.VpnIntegrationType
import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.domain.VpnConnectionState
import com.swift.browser.vpnengine.presentation.VpnViewModel
import com.swift.browser.vpnengine.presentation.ui.VpnEngineScreen
import com.swift.browser.vpnengine.service.SwiftVpnService

class VpnEngineActivity : ComponentActivity() {
    private lateinit var viewModel: VpnViewModel

    private var pendingServerId: String? = null
    private var pendingProfileId: String? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Non-blocking: VPN tunnel still runs even if user declines notification permission */ }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val serverId = pendingServerId
            val profileId = pendingProfileId
            pendingServerId = null
            pendingProfileId = null
            when {
                !profileId.isNullOrBlank() -> dispatchConnectProfile(profileId)
                !serverId.isNullOrBlank() -> dispatchConnectServer(serverId)
                else -> {
                    val fallbackId = viewModel.uiState.value.recommendedServer?.id
                    if (!fallbackId.isNullOrBlank()) {
                        dispatchConnectServer(fallbackId)
                    } else {
                        VpnEngineDependencyContainer.stateManager.setConnectionState(VpnConnectionState.READY)
                    }
                }
            }
        } else {
            pendingServerId = null
            pendingProfileId = null
            Toast.makeText(this, "VPN permission denied", Toast.LENGTH_SHORT).show()
            VpnEngineDependencyContainer.aiVpnAssistant.analyzeFailure("PERMISSION_DENIED")
            VpnEngineDependencyContainer.stateManager.setConnectionState(VpnConnectionState.DISCONNECTED)
        }
    }

    private val vpnStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val stateStr = intent?.getStringExtra(SwiftVpnService.EXTRA_STATE) ?: return
            val serverId = intent.getStringExtra(SwiftVpnService.EXTRA_SERVER_ID)
            val state = when (stateStr) {
                "CONNECTING" -> VpnConnectionState.CONNECTING
                "RECOVERING" -> VpnConnectionState.RECOVERING
                "CONNECTED" -> VpnConnectionState.CONNECTED
                "DISCONNECTING" -> VpnConnectionState.DISCONNECTING
                "FAILED" -> VpnConnectionState.FAILED
                else -> VpnConnectionState.DISCONNECTED
            }
            VpnEngineDependencyContainer.stateManager.setConnectionState(state, serverId)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        VpnEngineDependencyContainer.initSubsystems(this)

        viewModel = VpnViewModel(
            serverManager = VpnEngineDependencyContainer.serverManager,
            stateManager = VpnEngineDependencyContainer.stateManager,
            providerManager = VpnEngineDependencyContainer.providerManager,
            accountManager = VpnEngineDependencyContainer.accountManager,
            downloadManager = VpnEngineDependencyContainer.downloadManager,
            profileValidator = VpnEngineDependencyContainer.profileValidator,
            backupManager = VpnEngineDependencyContainer.backupManager,
            diagnosticsManager = VpnEngineDependencyContainer.diagnosticsManager,
            aiVpnAssistant = VpnEngineDependencyContainer.aiVpnAssistant,
            dnsManager = VpnEngineDependencyContainer.dnsManager,
            preferencesStore = VpnEngineDependencyContainer.preferencesStore,
            networkChangeDetector = VpnEngineDependencyContainer.networkChangeDetector,
            appContext = applicationContext
        )
        viewModel.onScreenOpened()

        val filter = IntentFilter(SwiftVpnService.ACTION_VPN_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(vpnStateReceiver, filter, RECEIVER_NOT_EXPORTED)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            ContextCompat.registerReceiver(
                this,
                vpnStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }

        setContent {
            val uiState by viewModel.uiState.collectAsState()
            var showRelayDisclosureDialog by remember { mutableStateOf(false) }
            var queuedServerAfterDisclosure by remember { mutableStateOf<String?>(null) }
            var queuedProfileAfterDisclosure by remember { mutableStateOf<String?>(null) }

            MaterialTheme(colorScheme = dynamicLightColorScheme(LocalContext.current)) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    VpnEngineScreen(
                        viewModel = viewModel,
                        onBack = { finish() },
                        onConnectRequest = { serverId ->
                            if (!uiState.hasAcceptedRelayDisclosure) {
                                queuedServerAfterDisclosure = serverId
                                queuedProfileAfterDisclosure = null
                                showRelayDisclosureDialog = true
                            } else {
                                requestVpnPermissionAndConnectServer(serverId)
                            }
                        },
                        onConnectProfileRequest = { profileId ->
                            requestVpnPermissionAndConnectProfile(profileId)
                        },
                        onDisconnectRequest = {
                            VpnEngineDependencyContainer.stateManager.setConnectionState(VpnConnectionState.DISCONNECTING)
                            val stopIntent = Intent(this@VpnEngineActivity, SwiftVpnService::class.java).apply {
                                action = SwiftVpnService.ACTION_DISCONNECT
                            }
                            runCatching { startService(stopIntent) }
                        }
                    )

                    if (showRelayDisclosureDialog) {
                        AlertDialog(
                            onDismissRequest = { showRelayDisclosureDialog = false },
                            title = { Text("VPN Gate Volunteer Relay Disclosure") },
                            text = {
                                Text(
                                    "Swift Browser Free VPN routes encrypted tunnel traffic via public volunteer " +
                                        "relays from the University of Tsukuba VPN Gate Academic Experiment. " +
                                        "Relay operators may log connection timestamps and IP metadata under VPN Gate policy. " +
                                        "For banking or sensitive accounts, use private profiles or Browser-Only mode."
                                )
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    viewModel.acceptRelayDisclosure()
                                    showRelayDisclosureDialog = false
                                    val srvId = queuedServerAfterDisclosure
                                    val profId = queuedProfileAfterDisclosure
                                    queuedServerAfterDisclosure = null
                                    queuedProfileAfterDisclosure = null
                                    if (!srvId.isNullOrBlank()) {
                                        requestVpnPermissionAndConnectServer(srvId)
                                    } else if (!profId.isNullOrBlank()) {
                                        requestVpnPermissionAndConnectProfile(profId)
                                    }
                                }) {
                                    Text("Accept & Connect")
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = {
                                    showRelayDisclosureDialog = false
                                    queuedServerAfterDisclosure = null
                                    queuedProfileAfterDisclosure = null
                                }) {
                                    Text("Cancel")
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    private fun requestVpnPermissionAndConnectServer(serverId: String) {
        pendingServerId = serverId
        pendingProfileId = null
        VpnEngineDependencyContainer.stateManager.setConnectionState(VpnConnectionState.PERMISSION, serverId)
        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent != null) {
            vpnPermissionLauncher.launch(permissionIntent)
        } else {
            pendingServerId = null
            dispatchConnectServer(serverId)
        }
    }

    private fun requestVpnPermissionAndConnectProfile(profileId: String) {
        val profile = VpnEngineDependencyContainer.providerManager.getProfileById(profileId)
        if (profile?.integrationType == VpnIntegrationType.BROWSER_PROXY || profile?.protocol == VpnProtocol.PSIPHON) {
            pendingProfileId = null
            pendingServerId = null
            dispatchConnectProfile(profileId)
            return
        }
        pendingProfileId = profileId
        pendingServerId = null
        VpnEngineDependencyContainer.stateManager.setConnectionState(VpnConnectionState.PERMISSION)
        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent != null) {
            vpnPermissionLauncher.launch(permissionIntent)
        } else {
            pendingProfileId = null
            dispatchConnectProfile(profileId)
        }
    }

    private fun dispatchConnectServer(serverId: String) {
        val server = viewModel.uiState.value.servers.find { it.id == serverId }
            ?: VpnEngineDependencyContainer.serverManager.getServerById(serverId)
        VpnEngineDependencyContainer.stateManager.setConnectionState(VpnConnectionState.CONNECTING, serverId)
        val startIntent = Intent(this, SwiftVpnService::class.java).apply {
            action = SwiftVpnService.ACTION_CONNECT
            putExtra(SwiftVpnService.EXTRA_SERVER_ID, serverId)
            putExtra(SwiftVpnService.EXTRA_PROTOCOL, server?.protocol?.name ?: "OPENVPN")
        }
        ContextCompat.startForegroundService(this, startIntent)
    }

    private fun dispatchConnectProfile(profileId: String) {
        VpnEngineDependencyContainer.stateManager.setConnectionState(VpnConnectionState.CONNECTING)
        val startIntent = Intent(this, SwiftVpnService::class.java).apply {
            action = SwiftVpnService.ACTION_CONNECT_PROFILE
            putExtra(SwiftVpnService.EXTRA_PROFILE_ID, profileId)
        }
        ContextCompat.startForegroundService(this, startIntent)
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(vpnStateReceiver) }
    }
}
