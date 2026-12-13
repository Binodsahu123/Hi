package com.swift.browser.vpnengine.presentation.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swift.browser.vpnengine.data.model.ServerHealthState
import com.swift.browser.vpnengine.data.model.VpnIntegrationType
import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnServer
import com.swift.browser.vpnengine.domain.NativeEngineStatus
import com.swift.browser.vpnengine.domain.VpnConnectionState
import com.swift.browser.vpnengine.domain.VpnSessionStats
import com.swift.browser.vpnengine.domain.VpnTrafficStats
import com.swift.browser.vpnengine.presentation.VpnUiState
import com.swift.browser.vpnengine.presentation.VpnViewModel
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VpnEngineScreen(
    viewModel: VpnViewModel,
    onBack: () -> Unit,
    onConnectRequest: (String) -> Unit,
    onConnectProfileRequest: (String) -> Unit = {},
    onDisconnectRequest: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    var selectedTab by remember { mutableStateOf(0) }
    val tabs = listOf("Dashboard", "Locations", "Profiles", "Stats", "Logs")

    val context = LocalContext.current
    val cacheDir = context.cacheDir

    LaunchedEffect(uiState.statusMessage) {
        val msg = uiState.statusMessage
        if (!msg.isNullOrBlank()) {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            viewModel.clearStatusMessage()
        }
    }

    val ovpnLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
            val content = context.contentResolver.openInputStream(it)?.bufferedReader()?.use { r -> r.readText() }
            if (content != null) {
                val displayName = resolveDisplayFileName(context, it) ?: "Imported OVPN"
                val file = File(cacheDir, "imported_${System.currentTimeMillis()}.ovpn")
                file.writeText(content)
                viewModel.importProfile(displayName.substringBeforeLast("."), file, VpnProtocol.OPENVPN)
            }
        }
    }

    val confLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
            val content = context.contentResolver.openInputStream(it)?.bufferedReader()?.use { r -> r.readText() }
            if (content != null) {
                val displayName = resolveDisplayFileName(context, it) ?: "Imported WireGuard"
                val file = File(cacheDir, "imported_${System.currentTimeMillis()}.conf")
                file.writeText(content)
                viewModel.importProfile(displayName.substringBeforeLast("."), file, VpnProtocol.WIREGUARD)
            }
        }
    }

    val restoreLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
            val content = context.contentResolver.openInputStream(it)?.bufferedReader()?.use { r -> r.readText() }
            if (content != null) {
                val file = File(cacheDir, "restore_${System.currentTimeMillis()}.json")
                file.writeText(content)
                viewModel.restoreBackup(file)
            }
        }
    }

    var showSettings by remember { mutableStateOf(false) }

    BackHandler(enabled = !showSettings && selectedTab != 0) {
        selectedTab = 0
    }

    if (showSettings) {
        BackHandler { showSettings = false }
        VpnSettingsScreen(
            settings = uiState.settings,
            selectedDns = uiState.selectedDns,
            dnsProviders = uiState.dnsProviders,
            onSettingsChanged = { viewModel.updateSettings(it) },
            onDnsChanged = { viewModel.setDnsProvider(it) },
            onConnectionModeChanged = { viewModel.setConnectionMode(it) },
            onGenerateDiagnostics = { viewModel.generateDiagnostics() },
            onBack = { showSettings = false }
        )
        return
    }

    var selectedServer by remember { mutableStateOf<VpnServer?>(null) }
    LaunchedEffect(uiState.connectedServerId, uiState.servers, uiState.recommendedServer) {
        val connectedId = uiState.connectedServerId
        if (connectedId != null) {
            val srv = uiState.servers.find { it.id == connectedId }
            if (srv != null) selectedServer = srv
        } else if (selectedServer == null || uiState.servers.none { it.id == selectedServer?.id }) {
            selectedServer = uiState.recommendedServer ?: uiState.servers.firstOrNull()
        } else {
            val refreshedMatch = uiState.servers.find { it.id == selectedServer?.id }
            if (refreshedMatch != null) selectedServer = refreshedMatch
        }
    }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = { Text("Swift VPN") },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                    actions = {
                        var showAccountMenu by remember { mutableStateOf(false) }
                        IconButton(onClick = { showAccountMenu = true }) {
                            Icon(Icons.Default.AccountCircle, contentDescription = "Profile")
                        }
                        DropdownMenu(expanded = showAccountMenu, onDismissRequest = { showAccountMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("Profile: " + (uiState.currentUser?.name ?: "Local Browser User")) },
                                onClick = { showAccountMenu = false }
                            )
                            DropdownMenuItem(
                                text = { Text("Switch to Local Profile") },
                                onClick = {
                                    viewModel.switchAccount("Local User")
                                    showAccountMenu = false
                                }
                            )
                        }
                        IconButton(onClick = { showSettings = true }) {
                            Icon(Icons.Default.Settings, contentDescription = "Settings")
                        }
                    }
                )

                ScrollableTabRow(
                    selectedTabIndex = selectedTab,
                    edgePadding = 16.dp,
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.primary
                ) {
                    tabs.forEachIndexed { index, title ->
                        Tab(
                            selected = selectedTab == index,
                            onClick = { selectedTab = index },
                            text = { Text(title) }
                        )
                    }
                }

                val openVpnReady = uiState.nativeDiagnostics.openVpnStatus == NativeEngineStatus.READY
                val wireGuardReady = uiState.nativeDiagnostics.wireGuardStatus == NativeEngineStatus.READY
                if (uiState.nativeCoreAvailable == false || !openVpnReady || !wireGuardReady) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                        shape = RoundedCornerShape(0.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "Native Engine Diagnostics (${uiState.nativeDiagnostics.primaryAbi}): " +
                                    "OpenVPN=${uiState.nativeDiagnostics.openVpnStatus.displayLabel}, " +
                                    "WireGuard=${uiState.nativeDiagnostics.wireGuardStatus.displayLabel}",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                lineHeight = 14.sp
                            )
                        }
                    }
                }
            }
        }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            when (selectedTab) {
                0 -> {
                    DashboardTab(
                        uiState = uiState,
                        viewModel = viewModel,
                        selectedServer = selectedServer,
                        onConnect = {
                            val target = selectedServer ?: uiState.recommendedServer
                            if (target != null) {
                                onConnectRequest(target.id)
                            } else {
                                viewModel.refreshServers(force = true)
                            }
                        },
                        onQuickConnectServerId = { srvId ->
                            val found = uiState.servers.find { it.id == srvId }
                            if (found != null) selectedServer = found
                            onConnectRequest(srvId)
                        },
                        onDisconnect = onDisconnectRequest,
                        onChangeServer = { selectedTab = 1 }
                    )
                }
                1 -> {
                    ServerSelectorScreen(
                        servers = uiState.filteredServers,
                        favorites = uiState.favoriteServerIds,
                        deadServers = uiState.deadServers,
                        liveServerCount = uiState.liveServerCount,
                        deadServerCount = uiState.deadServerCount,
                        probeProgress = uiState.probeProgress,
                        countrySummaries = uiState.countrySummaries,
                        searchQuery = uiState.searchQuery,
                        onSearchQueryChange = { viewModel.setSearchQuery(it) },
                        selectedCountry = uiState.selectedCountry,
                        availableCountries = uiState.availableCountries,
                        onCountryFilterChange = { viewModel.setCountryFilter(it) },
                        selectedTransportProto = uiState.selectedTransportProto,
                        onTransportFilterChange = { viewModel.setTransportFilter(it) },
                        verifiedOnly = uiState.verifiedOnlyFilter,
                        onVerifiedOnlyChange = { viewModel.setVerifiedOnlyFilter(it) },
                        isRefreshing = uiState.isRefreshing,
                        isProbing = uiState.isProbing,
                        onRefreshServers = { viewModel.refreshServers(force = true) },
                        onRunProbe = { viewModel.runPreFlightProbe() },
                        onQuickConnectCountry = { summary ->
                            val found = uiState.servers.find { it.id == summary.bestServerId }
                            if (found != null) selectedServer = found
                            selectedTab = 0
                            onConnectRequest(summary.bestServerId)
                        },
                        onSaveServerOvpn = { srv -> viewModel.saveServerAsCustomProfile(srv) },
                        onServerSelected = { srv ->
                            selectedServer = srv
                            selectedTab = 0
                            onConnectRequest(srv.id)
                        },
                        onToggleFavorite = { viewModel.toggleFavorite(it) },
                        onBack = { selectedTab = 0 }
                    )
                }
                2 -> {
                    ProfilesTab(
                        uiState = uiState,
                        viewModel = viewModel,
                        onImportOvpn = { ovpnLauncher.launch("*/*") },
                        onImportConf = { confLauncher.launch("*/*") },
                        onRestoreBackup = { restoreLauncher.launch("*/*") },
                        onConnectProfile = onConnectProfileRequest
                    )
                }
                3 -> {
                    StatsTab(uiState = uiState)
                }
                4 -> {
                    LogsTab(uiState = uiState, viewModel = viewModel)
                }
            }
        }
    }
}

@Composable
fun DashboardTab(
    uiState: VpnUiState,
    viewModel: VpnViewModel,
    selectedServer: VpnServer?,
    onConnect: () -> Unit,
    onQuickConnectServerId: (String) -> Unit,
    onDisconnect: () -> Unit,
    onChangeServer: () -> Unit
) {
    val scrollState = rememberScrollState()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                val timeStr = if (uiState.lastUpdated > 0L) {
                    val diff = (System.currentTimeMillis() - uiState.lastUpdated) / 60000
                    val freshness = if (uiState.isCatalogStale) "Stale Cache" else "Fresh"
                    if (diff <= 0L) "Just now ($freshness)" else "$diff min ago ($freshness)"
                } else {
                    "Never"
                }
                Text("Last Updated: $timeStr", style = MaterialTheme.typography.labelSmall)
                Text(
                    "Integration: ${uiState.activeIntegrationType.displayName} • Scope: " +
                        if (uiState.activeIntegrationType == VpnIntegrationType.BROWSER_PROXY) {
                            "Browser HTTP Proxy"
                        } else if (uiState.settings.splitTunneling && uiState.settings.browserOnlyMode) {
                            "Browser-Only TUN"
                        } else {
                            "Full Device TUN"
                        } + " • DNS: ${uiState.selectedDns?.id?.uppercase() ?: "AUTO"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "🟢 ${uiState.liveServerCount} Reachable • 🔴 ${uiState.deadServerCount} Offline",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Button(
                onClick = { viewModel.refreshServers(force = true) },
                enabled = !uiState.isRefreshing
            ) {
                if (uiState.isRefreshing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Syncing...")
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh", modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Refresh")
                }
            }
        }

        if (uiState.externalSystemVpnActive && uiState.connectionState != VpnConnectionState.CONNECTED) {
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "External VPN App Active (System TUN Detected). Swift built-in tunnel is on standby so no competing VpnService is started.",
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
            }
        }

        if (uiState.refreshError != null) {
            Text(
                text = uiState.refreshError,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 8.dp)
            )
        }

        if (uiState.errorMessage != null || uiState.aiAdvice != null) {
            Spacer(modifier = Modifier.height(12.dp))
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = uiState.aiAdvice?.title ?: "VPN Notice",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = uiState.errorMessage ?: uiState.aiAdvice?.description.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { viewModel.clearError() }) {
                            Text("Dismiss")
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                ConnectionStatusRing(state = uiState.connectionState)
                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = when (uiState.connectionState) {
                        VpnConnectionState.IDLE, VpnConnectionState.READY -> "Ready to Connect"
                        VpnConnectionState.PERMISSION -> "Requesting Permission..."
                        VpnConnectionState.IMPORTING -> "Importing..."
                        VpnConnectionState.PARSING -> "Parsing Config..."
                        VpnConnectionState.CONNECTING -> "Connecting..."
                        VpnConnectionState.AUTHENTICATING -> "Authenticating..."
                        VpnConnectionState.TUNNEL_READY -> "Verifying Tunnel (204)..."
                        VpnConnectionState.CONNECTED ->
                            if (uiState.activeIntegrationType == VpnIntegrationType.BROWSER_PROXY) {
                                "Browser Proxy Connected"
                            } else {
                                "Connected"
                            }
                        VpnConnectionState.DISCONNECTING -> "Disconnecting..."
                        VpnConnectionState.DISCONNECTED -> "Disconnected"
                        VpnConnectionState.RECOVERING -> "Failover Recovering..."
                        VpnConnectionState.FAILED -> "Connection Failed"
                    },
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (uiState.connectionState == VpnConnectionState.CONNECTED) {
                        Color(0xFF4CAF50)
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )

                Spacer(modifier = Modifier.height(4.dp))
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = MaterialTheme.shapes.small
                ) {
                    val modeBadge = if (uiState.activeIntegrationType == VpnIntegrationType.BROWSER_PROXY && !uiState.activeProxyAddress.isNullOrBlank()) {
                        "${uiState.activeIntegrationType.displayName} (${uiState.activeProxyAddress})"
                    } else {
                        uiState.activeIntegrationType.displayName
                    }
                    Text(
                        text = modeBadge,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                if (uiState.connectionState == VpnConnectionState.CONNECTED) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "Network Quality: ${uiState.networkQuality}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Relay", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val relayText = if (selectedServer != null) {
                            "${countryCodeToFlag(selectedServer.countryShort)} ${selectedServer.country}"
                        } else {
                            "None"
                        }
                        Text(relayText, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Transport", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            if (selectedServer != null) "${selectedServer.transportProto}:${selectedServer.remotePort}" else "N/A",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Latency", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val rttText = when {
                            uiState.connectionState == VpnConnectionState.CONNECTED && uiState.trafficStats.latencyMs > 0 ->
                                "${uiState.trafficStats.latencyMs}ms"
                            selectedServer?.verifiedPingMs != null -> "${selectedServer.verifiedPingMs}ms (live)"
                            (selectedServer?.ping ?: -1) > 0 -> "${selectedServer?.ping}ms"
                            else -> "-"
                        }
                        Text(rttText, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    }
                }

                if (selectedServer != null) {
                    Spacer(modifier = Modifier.height(10.dp))
                    val relayStatusLabel = selectedServer.healthState.displayLabel
                    val relayStatusColor = when (selectedServer.healthState) {
                        ServerHealthState.EXIT_IP_VERIFIED,
                        ServerHealthState.TUNNEL_VERIFIED,
                        ServerHealthState.AUTHENTICATION_VERIFIED -> Color(0xFF1B5E20)
                        ServerHealthState.PROTOCOL_RESPONDED,
                        ServerHealthState.PORT_REACHABLE -> Color(0xFF2E7D32)
                        ServerHealthState.OFFLINE,
                        ServerHealthState.ERROR -> Color(0xFFD32F2F)
                        ServerHealthState.CHECKING,
                        ServerHealthState.STALE -> Color(0xFFFF9800)
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Speed ${selectedServer.speed} Mbps • Up ${formatRelayUptime(selectedServer.uptimeSeconds)} • ${selectedServer.load} sessions",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Surface(
                            color = relayStatusColor.copy(alpha = 0.14f),
                            shape = MaterialTheme.shapes.small
                        ) {
                            Text(
                                text = relayStatusLabel,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = relayStatusColor,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Truthful Exit IP display: NEVER substitute server.remoteIp for verifiedExitIp
                val displayedExitIp = when {
                    uiState.connectionState == VpnConnectionState.CONNECTED && !uiState.verifiedExitIp.isNullOrBlank() ->
                        uiState.verifiedExitIp
                    uiState.connectionState == VpnConnectionState.CONNECTED ->
                        "Not Verified"
                    else -> "Exposed (Local Network)"
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Verified Exit IP", style = MaterialTheme.typography.labelSmall)
                        Text(displayedExitIp, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                    }
                    IconButton(onClick = {
                        clipboard.setText(AnnotatedString(displayedExitIp))
                        Toast.makeText(context, "Copied: $displayedExitIp", Toast.LENGTH_SHORT).show()
                    }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy IP", modifier = Modifier.size(20.dp))
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(18.dp))

        if (uiState.connectionState == VpnConnectionState.CONNECTED) {
            LiveTrafficGraph(
                stats = uiState.trafficStats,
                session = uiState.sessionStats,
                downHistory = uiState.trafficHistoryDown,
                upHistory = uiState.trafficHistoryUp
            )
            Spacer(modifier = Modifier.height(18.dp))
        }

        val showConnectButton = uiState.connectionState in setOf(
            VpnConnectionState.IDLE,
            VpnConnectionState.READY,
            VpnConnectionState.DISCONNECTED,
            VpnConnectionState.FAILED
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            if (showConnectButton) {
                Button(
                    onClick = onConnect,
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                ) {
                    Text(if (selectedServer != null) "CONNECT" else "SYNC & CONNECT")
                }
            } else {
                val isInProgress = uiState.connectionState != VpnConnectionState.CONNECTED
                Button(
                    onClick = onDisconnect,
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(if (isInProgress) "CANCEL" else "DISCONNECT")
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            OutlinedButton(
                onClick = onChangeServer,
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp)
            ) {
                Text("COUNTRIES (${uiState.countrySummaries.size})")
            }
        }

        if (uiState.countrySummaries.isNotEmpty()) {
            Spacer(modifier = Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "1-Tap Country Connect",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Offline nodes auto-pruned",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 2.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                val bestGlobal = uiState.recommendedServer
                if (bestGlobal != null) {
                    item(key = "_auto_fastest") {
                        AssistChip(
                            onClick = { onQuickConnectServerId(bestGlobal.id) },
                            label = {
                                val pingLabel = bestGlobal.effectivePing?.let { " • ${it}ms" }.orEmpty()
                                Text("⚡ Fastest Auto$pingLabel", fontSize = 12.sp)
                            }
                        )
                    }
                }
                items(uiState.countrySummaries.take(10), key = { it.country }) { summary ->
                    val pingLabel = summary.bestPingMs?.let { " • ${it}ms" }.orEmpty()
                    AssistChip(
                        onClick = { onQuickConnectServerId(summary.bestServerId) },
                        label = {
                            Text(
                                "${countryCodeToFlag(summary.countryShort)} ${summary.country}$pingLabel",
                                fontSize = 12.sp
                            )
                        }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(18.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Network & Security", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.small) {
                        Text(
                            uiState.networkQuality,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Active Transport", style = MaterialTheme.typography.labelSmall)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Wifi, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                "${uiState.currentNetworkTransport} (${uiState.healthStats.status})",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("Top SmartScore Pick", style = MaterialTheme.typography.labelSmall)
                        Text(
                            uiState.aiRecommendation.bestCountry,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                if (uiState.connectionState == VpnConnectionState.CONNECTED) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text("Ping", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("${uiState.healthStats.ping} ms", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("Pkt Loss", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("${String.format(Locale.US, "%.1f", uiState.healthStats.packetLoss)}%", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("Stability", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("${String.format(Locale.US, "%.1f", uiState.healthStats.stability * 100)}%", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Leak Protection Center", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    val scoreColor = when {
                        uiState.securityStatus.overallScore >= 90 -> Color(0xFF4CAF50)
                        uiState.securityStatus.overallScore >= 50 -> Color(0xFFFF9800)
                        else -> Color(0xFFF44336)
                    }
                    Text(
                        "Score: ${uiState.securityStatus.overallScore}/100",
                        style = MaterialTheme.typography.labelMedium,
                        color = scoreColor,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))
                SecurityIndicatorRow("Tunnel / Proxy Encryption", uiState.securityStatus.encryptionActive)
                SecurityIndicatorRow("DNS Leak Protection (TUN)", uiState.securityStatus.dnsLeakProtected)
                SecurityIndicatorRow("IPv6 Leak Block (TUN)", uiState.securityStatus.ipv6LeakProtected)
                SecurityIndicatorRow("WebRTC Non-Proxied UDP Lock", uiState.securityStatus.webrtcLeakProtected)
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Text("Quick Toggles", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.Start))
        Spacer(modifier = Modifier.height(8.dp))

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Browser-Only Split Tunnel", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = uiState.settings.splitTunneling && uiState.settings.browserOnlyMode,
                        onCheckedChange = {
                            viewModel.updateSettings(uiState.settings.copy(splitTunneling = it, browserOnlyMode = it))
                        }
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Prefer TCP 443 (Anti-Block)", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = uiState.settings.preferTcp443,
                        onCheckedChange = { viewModel.updateSettings(uiState.settings.copy(preferTcp443 = it)) }
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto-Failover & Stall Switch", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = uiState.settings.autoConnect,
                        onCheckedChange = { viewModel.updateSettings(uiState.settings.copy(autoConnect = it)) }
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Kill Switch", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = uiState.settings.killSwitch,
                        onCheckedChange = { viewModel.updateSettings(uiState.settings.copy(killSwitch = it)) }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("Selected Relay Telemetry", style = MaterialTheme.typography.titleSmall)
                    val preFlight = selectedServer?.healthState?.displayLabel ?: "Not Checked"
                    val pingInfo = selectedServer?.verifiedPingMs?.let { " (${it}ms)" }.orEmpty()
                    Text(
                        "$preFlight$pingInfo • ${selectedServer?.load ?: 0} sessions • ${selectedServer?.speed ?: 0} Mbps",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    Icons.Default.CloudDone,
                    contentDescription = null,
                    tint = if (selectedServer?.isPreFlightVerified == true) Color(0xFF4CAF50) else Color.Gray
                )
            }
        }
    }
}

@Composable
private fun SecurityIndicatorRow(label: String, active: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Icon(
            imageVector = if (active) Icons.Default.CheckCircle else Icons.Default.Warning,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = if (active) Color(0xFF4CAF50) else Color(0xFFFF9800)
        )
    }
}

@Composable
fun LiveTrafficGraph(
    stats: VpnTrafficStats,
    session: VpnSessionStats,
    downHistory: List<Long>,
    upHistory: List<Long>
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Live Tunnel Traffic", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                val duration = session.durationSeconds
                val h = duration / 3600
                val m = (duration % 3600) / 60
                val s = duration % 60
                Text(
                    String.format(Locale.US, "%02d:%02d:%02d", h, m, s),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column {
                    Text("Download", style = MaterialTheme.typography.labelSmall, color = Color(0xFF4CAF50))
                    Text(formatSpeed(stats.downloadSpeedBytes), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold)
                    Text("Total: ${formatBytes(stats.totalDownloadBytes)}", style = MaterialTheme.typography.labelSmall)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("Upload", style = MaterialTheme.typography.labelSmall, color = Color(0xFF2196F3))
                    Text(formatSpeed(stats.uploadSpeedBytes), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold)
                    Text("Total: ${formatBytes(stats.totalUploadBytes)}", style = MaterialTheme.typography.labelSmall)
                }
            }
            Spacer(modifier = Modifier.height(12.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(90.dp)
                    .background(Color.Black.copy(alpha = 0.08f), RoundedCornerShape(8.dp))
            ) {
                Canvas(modifier = Modifier.fillMaxSize().padding(8.dp)) {
                    val w = size.width
                    val h = size.height
                    val samplesDown = if (downHistory.isEmpty()) listOf(0L, 0L) else downHistory
                    val samplesUp = if (upHistory.isEmpty()) listOf(0L, 0L) else upHistory
                    val peak = (samplesDown + samplesUp).maxOrNull()?.coerceAtLeast(1024L) ?: 1024L

                    fun drawSeries(series: List<Long>, color: Color) {
                        val path = Path()
                        val count = (series.size - 1).coerceAtLeast(1)
                        series.forEachIndexed { idx, value ->
                            val x = (idx.toFloat() / count) * w
                            val norm = (value.toFloat() / peak.toFloat()).coerceIn(0f, 1f)
                            val y = h - (norm * (h - 6f)) - 3f
                            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        drawPath(path, color = color, style = Stroke(width = 2.5.dp.toPx()))
                    }

                    drawSeries(samplesDown, Color(0xFF4CAF50))
                    drawSeries(samplesUp, Color(0xFF2196F3))
                }
            }
        }
    }
}

fun formatSpeed(bytesPerSec: Long): String {
    if (bytesPerSec < 1024L) return "$bytesPerSec B/s"
    if (bytesPerSec < 1024L * 1024L) return "${bytesPerSec / 1024L} KB/s"
    val mbPerSec = bytesPerSec / (1024f * 1024f)
    return String.format(Locale.US, "%.2f MB/s", mbPerSec)
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    if (bytes < 1024 * 1024) return "${bytes / 1024} KB"
    val mb = bytes / (1024 * 1024f)
    return String.format(Locale.US, "%.2f MB", mb)
}

@Composable
fun StatsTab(uiState: VpnUiState) {
    val scrollState = rememberScrollState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp)
    ) {
        Text("Usage & Engine Telemetry", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(16.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Text("Current Session", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Session Data", style = MaterialTheme.typography.bodyMedium)
                    Text(formatBytes(uiState.trafficStats.totalDownloadBytes + uiState.trafficStats.totalUploadBytes), fontWeight = FontWeight.Bold)
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Session Duration", style = MaterialTheme.typography.bodyMedium)
                    val dur = uiState.sessionStats.durationSeconds
                    Text("${dur / 3600}h ${(dur % 3600) / 60}m ${dur % 60}s", fontWeight = FontWeight.Bold)
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Text("Persisted Lifetime Totals", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Last / Top Country", style = MaterialTheme.typography.bodyMedium)
                    Text(uiState.sessionStats.mostUsedCountry, fontWeight = FontWeight.Bold)
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Active Protocol", style = MaterialTheme.typography.bodyMedium)
                    Text(uiState.sessionStats.mostUsedProtocol, fontWeight = FontWeight.Bold)
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Total Data Routed", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        formatBytes(uiState.sessionStats.lifetimeDownloadBytes + uiState.sessionStats.lifetimeUploadBytes),
                        fontWeight = FontWeight.Bold
                    )
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Total Failover Reconnects", style = MaterialTheme.typography.bodyMedium)
                    Text("${uiState.sessionStats.reconnectCount}", fontWeight = FontWeight.Bold)
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Text("Real Subsystem & ABI Status", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(8.dp))

                val diag = uiState.nativeDiagnostics
                val openVpnAbis = if (diag.openVpnVerifiedAbis.isNotEmpty()) diag.openVpnVerifiedAbis.joinToString("/") else diag.primaryAbi
                val wgAbis = if (diag.wireGuardVerifiedAbis.isNotEmpty()) diag.wireGuardVerifiedAbis.joinToString("/") else diag.primaryAbi

                val scopeLabel = when {
                    uiState.activeIntegrationType == VpnIntegrationType.BROWSER_PROXY -> "Browser Proxy"
                    uiState.settings.splitTunneling && uiState.settings.browserOnlyMode -> "Browser-Only TUN"
                    else -> "Full Device TUN"
                }

                val modules = listOf(
                    "Device Primary ABI" to diag.primaryAbi,
                    "OpenVPN Native Engine" to "${diag.openVpnStatus.displayLabel} ($openVpnAbis)",
                    "WireGuard Native Engine" to "${diag.wireGuardStatus.displayLabel} (${diag.wireGuardVersion ?: wgAbis})",
                    "Active Integration Type" to uiState.activeIntegrationType.displayName,
                    "VPN Gate Room Cache" to "${uiState.servers.size} relays (${if (uiState.isCatalogStale) "Stale" else "Fresh"})",
                    "Reachable Relays" to "${uiState.liveServerCount} reachable",
                    "Offline / Cooldown Relays" to "${uiState.deadServerCount} offline",
                    "Tunnel Scope" to scopeLabel,
                    "Optimization Mode" to uiState.settings.connectionMode.name,
                    "DNS Resolver" to (uiState.selectedDns?.name ?: "Automatic"),
                    "Transport Monitor" to uiState.currentNetworkTransport
                )

                modules.forEachIndexed { index, (name, status) ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(name, style = MaterialTheme.typography.bodySmall)
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = MaterialTheme.shapes.small
                        ) {
                            Text(
                                status,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                    if (index < modules.size - 1) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f))
                    }
                }
            }
        }
    }
}

@Composable
fun LogsTab(uiState: VpnUiState, viewModel: VpnViewModel) {
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("System Logs (Auto-Redacted)", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            TextButton(onClick = { viewModel.clearLogs() }) {
                Text("Clear")
            }
        }
        Spacer(modifier = Modifier.height(12.dp))

        LazyColumn(modifier = Modifier.fillMaxSize()) {
            items(uiState.logs) { log ->
                val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(log.timestamp))
                val color = when (log.type) {
                    "ERROR" -> MaterialTheme.colorScheme.error
                    "WARN" -> Color(0xFFFF9800)
                    "SUCCESS" -> Color(0xFF4CAF50)
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(
                    text = "[$timeStr] ${log.type}: ${log.message}",
                    style = MaterialTheme.typography.bodySmall,
                    color = color,
                    modifier = Modifier.padding(vertical = 4.dp)
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            }
            if (uiState.logs.isEmpty()) {
                item {
                    Text("No logs available.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
fun ProfilesTab(
    uiState: VpnUiState,
    viewModel: VpnViewModel,
    onImportOvpn: () -> Unit,
    onImportConf: () -> Unit,
    onRestoreBackup: () -> Unit,
    onConnectProfile: (String) -> Unit
) {
    var configUrl by remember { mutableStateOf("") }
    var psiphonHost by remember { mutableStateOf("127.0.0.1") }
    var psiphonPortText by remember { mutableStateOf("8080") }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Text("Multi-Provider & External VPN Integrations", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "Strict capability separation: Built-in VPN (OpenVPN & WireGuard via SwiftVpnService), Browser Proxy (Psiphon local HTTP proxy), and verified External VPN Apps.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))

            // Psiphon Browser Proxy card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Psiphon Browser Proxy", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = MaterialTheme.shapes.small
                        ) {
                            Text(
                                VpnIntegrationType.BROWSER_PROXY.displayName,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "Routes Swift Browser HTTP/HTTPS traffic via a local Psiphon HTTP proxy listener. Does not claim full-device TUN, DNS, or IPv6 tunnel protection. WebRTC non-proxied UDP is locked.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = psiphonHost,
                            onValueChange = { psiphonHost = it },
                            label = { Text("Proxy Host") },
                            singleLine = true,
                            modifier = Modifier.weight(1.6f)
                        )
                        OutlinedTextField(
                            value = psiphonPortText,
                            onValueChange = { psiphonPortText = it.filter { ch -> ch.isDigit() } },
                            label = { Text("HTTP Port") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val port = psiphonPortText.toIntOrNull()?.coerceIn(1, 65535) ?: 8080
                                val profileId = viewModel.preparePsiphonBrowserProxyProfile(
                                    proxyHost = psiphonHost.ifBlank { "127.0.0.1" },
                                    httpPort = port
                                )
                                onConnectProfile(profileId)
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Verify & Connect Proxy", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = { viewModel.launchExternalVpnProvider("psiphon") },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Psiphon App", fontSize = 12.sp)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            val externalProviders = uiState.providerDescriptors.filter {
                it.integrationType == VpnIntegrationType.EXTERNAL_VPN_APP
            }
            externalProviders.forEach { ext ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(ext.name, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium)
                                Surface(
                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                    shape = MaterialTheme.shapes.small
                                ) {
                                    Text(
                                        ext.integrationType.displayName,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                            Text(
                                ext.statusSummary,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = { viewModel.launchExternalVpnProvider(ext.id) },
                            enabled = ext.isAvailable
                        ) {
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (ext.isAvailable) "Open App" else "Not Installed", fontSize = 11.sp)
                        }
                    }
                }
            }
        }

        item {
            Text("Backup & Restore", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { viewModel.createBackup() }, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Default.Backup, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Backup")
                }
                OutlinedButton(onClick = onRestoreBackup, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Default.Restore, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Restore JSON")
                }
            }
        }

        item {
            Text("Live VPN Gate Files (.json / .ovpn)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                "Export the current live/dead VPN Gate pool as a .json snapshot or save the top live relay as a local .ovpn profile.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { viewModel.exportLiveJsonSnapshot() },
                    enabled = uiState.servers.isNotEmpty() || uiState.deadServers.isNotEmpty(),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.CloudDone, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Export Live .json", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = {
                        val candidate = uiState.recommendedServer ?: uiState.servers.firstOrNull()
                        if (candidate != null) viewModel.saveServerAsCustomProfile(candidate)
                    },
                    enabled = (uiState.recommendedServer ?: uiState.servers.firstOrNull()) != null,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.VpnKey, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Save Top .ovpn", fontSize = 12.sp)
                }
            }
        }

        item {
            Text("Download .ovpn / .conf / .json URL (HTTPS Only)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = configUrl,
                onValueChange = { configUrl = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("https://example.com/server.ovpn or wg0.conf") },
                singleLine = true
            )
            Spacer(modifier = Modifier.height(8.dp))
            if (uiState.isDownloading) {
                LinearProgressIndicator(progress = { uiState.downloadProgress }, modifier = Modifier.fillMaxWidth())
                Spacer(modifier = Modifier.height(8.dp))
            }
            Button(
                onClick = { viewModel.downloadProviderConfig(configUrl, "Downloaded Config") },
                modifier = Modifier.fillMaxWidth(),
                enabled = configUrl.isNotBlank() && !uiState.isDownloading
            ) {
                Icon(Icons.Default.CloudDownload, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Download, Sanitize & Import")
            }
        }

        item {
            Text("Import Local File (Built-in VPN)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onImportOvpn, modifier = Modifier.weight(1f)) {
                    Text("Import .ovpn (OpenVPN)")
                }
                Button(onClick = onImportConf, modifier = Modifier.weight(1f)) {
                    Text("Import .conf (WireGuard)")
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(8.dp))
            Text("Saved VPN Profiles (${uiState.profiles.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }

        items(uiState.profiles, key = { it.id }) { profile ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.VpnKey, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(profile.name, fontWeight = FontWeight.Bold)
                        Text(
                            "${profile.integrationType.displayName} • ${profile.protocol.name} • ${profile.city}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (profile.protocol == VpnProtocol.OPENVPN || profile.protocol == VpnProtocol.WIREGUARD) {
                        IconButton(onClick = { viewModel.exportProfile(profile) }) {
                            Icon(Icons.Default.FileUpload, contentDescription = "Export Profile")
                        }
                    }
                    IconButton(onClick = { onConnectProfile(profile.id) }) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Connect Profile", tint = MaterialTheme.colorScheme.primary)
                    }
                    IconButton(onClick = { viewModel.removeProfile(profile.id) }) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete", tint = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

@Composable
fun ConnectionStatusRing(state: VpnConnectionState) {
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.18f,
        animationSpec = infiniteRepeatable(
            animation = tween(1000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )

    val color = when (state) {
        VpnConnectionState.CONNECTED -> Color(0xFF4CAF50)
        VpnConnectionState.CONNECTING,
        VpnConnectionState.AUTHENTICATING,
        VpnConnectionState.TUNNEL_READY,
        VpnConnectionState.RECOVERING,
        VpnConnectionState.PERMISSION -> Color(0xFFFF9800)
        VpnConnectionState.FAILED -> Color(0xFFF44336)
        else -> Color.Gray
    }

    Box(
        modifier = Modifier.size(150.dp),
        contentAlignment = Alignment.Center
    ) {
        if (state in setOf(
                VpnConnectionState.CONNECTING,
                VpnConnectionState.AUTHENTICATING,
                VpnConnectionState.TUNNEL_READY,
                VpnConnectionState.RECOVERING
            )
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawCircle(
                    color = color.copy(alpha = 0.3f),
                    radius = size.minDimension / 2 * pulseScale,
                    style = Stroke(width = 4.dp.toPx())
                )
            }
        }

        Box(
            modifier = Modifier
                .size(116.dp)
                .clip(CircleShape)
                .background(color.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (state == VpnConnectionState.CONNECTED) Icons.Default.Shield else Icons.Default.Security,
                contentDescription = null,
                modifier = Modifier.size(60.dp),
                tint = color
            )
        }
    }
}

private fun resolveDisplayFileName(context: Context, uri: Uri): String? {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return cursor.getString(idx)
            }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
}
