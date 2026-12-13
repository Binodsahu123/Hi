package com.swift.browser.vpnengine.presentation.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.swift.browser.vpnengine.data.model.VpnConnectionMode
import com.swift.browser.vpnengine.domain.DnsConfig
import com.swift.browser.vpnengine.domain.VpnSettings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VpnSettingsScreen(
    settings: VpnSettings,
    selectedDns: DnsConfig? = null,
    dnsProviders: List<DnsConfig> = emptyList(),
    onSettingsChanged: (VpnSettings) -> Unit,
    onDnsChanged: (String) -> Unit = {},
    onConnectionModeChanged: (VpnConnectionMode) -> Unit = { mode ->
        onSettingsChanged(settings.copy(connectionMode = mode))
    },
    onGenerateDiagnostics: () -> Unit = {},
    onBack: () -> Unit
) {
    var showRefreshDialog by remember { mutableStateOf(false) }
    var showDnsDialog by remember { mutableStateOf(false) }
    var showModeDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("VPN Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
            contentPadding = PaddingValues(vertical = 16.dp)
        ) {
            item {
                SectionHeader("Tunnel & Routing")
            }
            item {
                SettingSwitchItem(
                    title = "Browser-Only Split Tunneling",
                    description = "Route only Swift Browser through VPN so banking and background apps stay fast",
                    checked = settings.splitTunneling && settings.browserOnlyMode,
                    onCheckedChange = { enabled ->
                        onSettingsChanged(
                            settings.copy(
                                splitTunneling = enabled,
                                browserOnlyMode = enabled
                            )
                        )
                    }
                )
            }
            item {
                SettingSwitchItem(
                    title = "Prefer TCP 443 (Anti-Block)",
                    description = "Boost HTTPS-port OpenVPN relays when networks block UDP",
                    checked = settings.preferTcp443,
                    onCheckedChange = { onSettingsChanged(settings.copy(preferTcp443 = it)) }
                )
            }
            item {
                SettingSwitchItem(
                    title = "WebRTC IP Leak Lock",
                    description = "Restrict non-proxied WebRTC UDP ICE discovery inside browser tabs while connected",
                    checked = settings.blockWebRtcLeaks,
                    onCheckedChange = { onSettingsChanged(settings.copy(blockWebRtcLeaks = it)) }
                )
            }
            item {
                SettingSwitchItem(
                    title = "Smart Auto-Connect & Failover",
                    description = "Auto-switch stalled relays (10s zero RX) and auto-connect on verified relays",
                    checked = settings.autoConnect,
                    onCheckedChange = { onSettingsChanged(settings.copy(autoConnect = it)) }
                )
            }
            item {
                SettingSwitchItem(
                    title = "Connect on Wi-Fi",
                    description = "Automatically start VPN when joining Wi-Fi networks",
                    checked = settings.connectOnWifi,
                    onCheckedChange = { onSettingsChanged(settings.copy(connectOnWifi = it)) }
                )
            }
            item {
                SettingSwitchItem(
                    title = "Connect on Mobile Data",
                    description = "Automatically start VPN when switching to cellular",
                    checked = settings.connectOnMobile,
                    onCheckedChange = { onSettingsChanged(settings.copy(connectOnMobile = it)) }
                )
            }
            item {
                SettingSwitchItem(
                    title = "Kill Switch (Strict Route)",
                    description = "Disallow bypass outside VPN tunnel while active",
                    checked = settings.killSwitch,
                    onCheckedChange = { onSettingsChanged(settings.copy(killSwitch = it)) }
                )
            }
            item {
                SettingSwitchItem(
                    title = "Always-On Preference",
                    description = "Request persistent service continuity across network changes",
                    checked = settings.alwaysOn,
                    onCheckedChange = { onSettingsChanged(settings.copy(alwaysOn = it)) }
                )
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }

            item {
                SectionHeader("DNS & Optimization Mode")
            }
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showDnsDialog = true }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Dns, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Tunnel DNS Resolver", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = selectedDns?.let {
                                if (it.primary.isNotBlank()) "${it.name} (${it.primary})" else it.name
                            } ?: settings.selectedDns,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showModeDialog = true }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Speed, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("SmartScore Optimization Mode", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = settings.connectionMode.name.replace('_', ' '),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }

            item {
                SectionHeader("Server Feed Sync")
            }
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showRefreshDialog = true }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Auto Refresh Servers", style = MaterialTheme.typography.titleMedium)
                        val text = when (settings.autoRefreshInterval) {
                            0L -> "OFF (Manual Only)"
                            15 * 60000L -> "15 Minutes"
                            30 * 60000L -> "30 Minutes"
                            60 * 60000L -> "1 Hour"
                            else -> "${settings.autoRefreshInterval / 60000L} Minutes"
                        }
                        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            item {
                SettingSwitchItem(
                    title = "Refresh on App Open",
                    description = "Sync VPN Gate servers at browser startup",
                    checked = settings.refreshOnAppOpen,
                    onCheckedChange = { onSettingsChanged(settings.copy(refreshOnAppOpen = it)) }
                )
            }
            item {
                SettingSwitchItem(
                    title = "Refresh on VPN Screen Open",
                    description = "Sync & probe top relays when opening VPN screen",
                    checked = settings.refreshOnVpnScreenOpen,
                    onCheckedChange = { onSettingsChanged(settings.copy(refreshOnVpnScreenOpen = it)) }
                )
            }
            item {
                SettingSwitchItem(
                    title = "Refresh on Wi-Fi Only",
                    description = "Avoid fetching server lists over metered cellular connections",
                    checked = settings.refreshOnWifiOnly,
                    onCheckedChange = { onSettingsChanged(settings.copy(refreshOnWifiOnly = it)) }
                )
            }
            item {
                SettingSwitchItem(
                    title = "Background WorkManager Sync",
                    description = "Keep cached VPN Gate feed fresh periodically in background",
                    checked = settings.backgroundRefresh,
                    onCheckedChange = { onSettingsChanged(settings.copy(backgroundRefresh = it)) }
                )
            }

            item { HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp)) }

            item {
                SectionHeader("Diagnostics")
            }
            item {
                Button(
                    onClick = onGenerateDiagnostics,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Icon(Icons.Default.BugReport, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Export Diagnostics Report")
                }
            }
        }
    }

    if (showRefreshDialog) {
        val options = listOf(
            0L to "OFF (Manual Only)",
            15 * 60000L to "15 Minutes",
            30 * 60000L to "30 Minutes",
            60 * 60000L to "1 Hour"
        )
        AlertDialog(
            onDismissRequest = { showRefreshDialog = false },
            title = { Text("Auto Refresh Servers") },
            text = {
                Column {
                    options.forEach { (value, label) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onSettingsChanged(settings.copy(autoRefreshInterval = value))
                                    showRefreshDialog = false
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = settings.autoRefreshInterval == value, onClick = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(label)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showRefreshDialog = false }) { Text("Close") }
            }
        )
    }

    if (showDnsDialog) {
        AlertDialog(
            onDismissRequest = { showDnsDialog = false },
            title = { Text("Select Tunnel DNS") },
            text = {
                Column {
                    dnsProviders.forEach { provider ->
                        val isSelected = selectedDns?.id == provider.id || settings.selectedDns == provider.id
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onDnsChanged(provider.id)
                                    showDnsDialog = false
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = isSelected, onClick = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text(provider.name, fontWeight = FontWeight.Medium)
                                if (provider.primary.isNotBlank()) {
                                    Text(
                                        "${provider.primary} / ${provider.secondary}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDnsDialog = false }) { Text("Close") }
            }
        )
    }

    if (showModeDialog) {
        AlertDialog(
            onDismissRequest = { showModeDialog = false },
            title = { Text("Optimization Mode") },
            text = {
                Column {
                    VpnConnectionMode.entries.forEach { mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onConnectionModeChanged(mode)
                                    showModeDialog = false
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = settings.connectionMode == mode, onClick = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(mode.name.replace('_', ' '))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showModeDialog = false }) { Text("Close") }
            }
        )
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
    )
}

@Composable
fun SettingSwitchItem(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(modifier = Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
