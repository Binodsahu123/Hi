package com.swift.browser.vpnengine.presentation.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swift.browser.vpnengine.data.model.ProbeErrorCategory
import com.swift.browser.vpnengine.data.model.ProbeStatus
import com.swift.browser.vpnengine.data.model.ServerHealthState
import com.swift.browser.vpnengine.data.model.VpnServer
import com.swift.browser.vpnengine.domain.CountrySummary
import com.swift.browser.vpnengine.domain.ProbeProgress

fun countryCodeToFlag(countryShort: String): String {
    val clean = countryShort.trim().uppercase()
    if (clean.length != 2 || clean.any { it !in 'A'..'Z' }) return "🌐"
    val first = Character.codePointAt(clean, 0) - 0x41 + 0x1F1E6
    val second = Character.codePointAt(clean, 1) - 0x41 + 0x1F1E6
    return String(Character.toChars(first)) + String(Character.toChars(second))
}

fun formatRelayUptime(uptimeSeconds: Long): String {
    if (uptimeSeconds <= 0L) return "-"
    val days = uptimeSeconds / 86400L
    val hours = (uptimeSeconds % 86400L) / 3600L
    val mins = (uptimeSeconds % 3600L) / 60L
    return when {
        days > 0L -> "${days}d ${hours}h"
        hours > 0L -> "${hours}h ${mins}m"
        else -> "${mins.coerceAtLeast(1)}m"
    }
}

fun formatRelativeTimestamp(timestampMs: Long): String {
    if (timestampMs <= 0L) return "Not checked"
    val diffSec = ((System.currentTimeMillis() - timestampMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "${diffSec}s ago"
        diffSec < 3600L -> "${diffSec / 60L}m ago"
        diffSec < 86400L -> "${diffSec / 3600L}h ago"
        else -> "${diffSec / 86400L}d ago"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerSelectorScreen(
    servers: List<VpnServer>,
    favorites: Set<String>,
    deadServers: List<VpnServer> = emptyList(),
    liveServerCount: Int = 0,
    deadServerCount: Int = 0,
    probeProgress: ProbeProgress = ProbeProgress(),
    countrySummaries: List<CountrySummary> = emptyList(),
    searchQuery: String = "",
    onSearchQueryChange: (String) -> Unit = {},
    selectedCountry: String? = null,
    availableCountries: List<String> = emptyList(),
    onCountryFilterChange: (String?) -> Unit = {},
    selectedTransportProto: String? = null,
    onTransportFilterChange: (String?) -> Unit = {},
    verifiedOnly: Boolean = false,
    onVerifiedOnlyChange: (Boolean) -> Unit = {},
    isRefreshing: Boolean = false,
    isProbing: Boolean = false,
    onRefreshServers: () -> Unit = {},
    onRunProbe: () -> Unit = {},
    onQuickConnectCountry: (CountrySummary) -> Unit = {},
    onSaveServerOvpn: (VpnServer) -> Unit = {},
    onServerSelected: (VpnServer) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onBack: () -> Unit
) {
    var localSearchQuery by remember(searchQuery) { mutableStateOf(searchQuery) }
    var filterTab by remember { mutableStateOf("All") }
    var showCountryMenu by remember { mutableStateOf(false) }

    val liveTabLabel = "Live ($liveServerCount)"
    val deadTabLabel = "Dead (${deadServers.size})"
    val tabs = remember(liveServerCount, deadServers.size) {
        listOf("All", liveTabLabel, "Fastest", deadTabLabel, "Favorites")
    }

    val displayedServers = remember(
        servers,
        deadServers,
        localSearchQuery,
        favorites,
        filterTab,
        selectedCountry,
        selectedTransportProto,
        verifiedOnly
    ) {
        val sourceList = if (filterTab.startsWith("Dead")) {
            deadServers
        } else {
            servers.filter { !it.isBlacklisted() && it.probeStatus != ProbeStatus.DEAD }
        }

        var result = sourceList

        if (!selectedCountry.isNullOrBlank()) {
            result = result.filter {
                it.country.equals(selectedCountry, ignoreCase = true) ||
                    it.countryShort.equals(selectedCountry, ignoreCase = true)
            }
        }
        if (!selectedTransportProto.isNullOrBlank()) {
            result = result.filter { it.transportProto.equals(selectedTransportProto, ignoreCase = true) }
        }
        if (verifiedOnly && !filterTab.startsWith("Dead")) {
            result = result.filter { it.probeStatus == ProbeStatus.LIVE || it.isPreFlightVerified }
        }

        if (localSearchQuery.isNotBlank()) {
            val q = localSearchQuery.trim()
            result = result.filter {
                it.country.contains(q, true) ||
                    it.countryShort.contains(q, true) ||
                    it.name.contains(q, true) ||
                    it.city.contains(q, true) ||
                    it.remoteIp.contains(q, true) ||
                    it.transportProto.contains(q, true) ||
                    it.providerName.contains(q, true)
            }
        }

        when {
            filterTab.startsWith("Dead") -> result = result.sortedByDescending { it.smartScore }
            filterTab.startsWith("Live") -> result = result
                .filter { it.probeStatus == ProbeStatus.LIVE || it.isPreFlightVerified }
                .sortedBy { it.verifiedPingMs ?: Int.MAX_VALUE }
            filterTab == "Favorites" -> result = result.filter { favorites.contains(it.id) }
            filterTab == "Fastest" -> result = result
                .filter { (it.effectivePing ?: -1) > 0 }
                .sortedWith(
                    compareByDescending<VpnServer> { it.probeStatus == ProbeStatus.LIVE || it.isPreFlightVerified }
                        .thenBy { it.effectivePing ?: Int.MAX_VALUE }
                )
            else -> result = result.sortedWith(
                compareByDescending<VpnServer> { it.probeStatus == ProbeStatus.LIVE || it.isPreFlightVerified }
                    .thenByDescending { it.smartScore }
            )
        }
        result
    }

    Column(modifier = Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = localSearchQuery,
            onValueChange = {
                localSearchQuery = it
                onSearchQueryChange(it)
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            placeholder = { Text("Search country, hostname, IP, TCP/UDP, provider") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (localSearchQuery.isNotEmpty()) {
                    IconButton(onClick = {
                        localSearchQuery = ""
                        onSearchQueryChange("")
                    }) {
                        Icon(Icons.Default.Close, contentDescription = "Clear")
                    }
                }
            },
            singleLine = true
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = onRefreshServers,
                enabled = !isRefreshing,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                modifier = Modifier.height(34.dp)
            ) {
                if (isRefreshing) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Syncing...", fontSize = 12.sp)
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Refresh", fontSize = 12.sp)
                }
            }

            OutlinedButton(
                onClick = onRunProbe,
                enabled = !isProbing && !probeProgress.isRunning,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                modifier = Modifier.height(34.dp)
            ) {
                if (isProbing || probeProgress.isRunning) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(modifier = Modifier.width(6.dp))
                    val progText = if (probeProgress.totalCount > 0) {
                        "${probeProgress.checkedCount}/${probeProgress.totalCount}"
                    } else {
                        "Checking..."
                    }
                    Text(progText, fontSize = 12.sp)
                } else {
                    Icon(Icons.Default.VerifiedUser, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Check All Live/Dead", fontSize = 12.sp)
                }
            }

            Box {
                FilterChip(
                    selected = !selectedCountry.isNullOrBlank(),
                    onClick = { showCountryMenu = true },
                    label = { Text(selectedCountry ?: "All Countries", fontSize = 12.sp) }
                )
                DropdownMenu(
                    expanded = showCountryMenu,
                    onDismissRequest = { showCountryMenu = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("All Countries") },
                        onClick = {
                            onCountryFilterChange(null)
                            showCountryMenu = false
                        }
                    )
                    availableCountries.forEach { country ->
                        DropdownMenuItem(
                            text = { Text(country) },
                            onClick = {
                                onCountryFilterChange(country)
                                showCountryMenu = false
                            }
                        )
                    }
                }
            }

            FilterChip(
                selected = selectedTransportProto == "TCP",
                onClick = {
                    onTransportFilterChange(if (selectedTransportProto == "TCP") null else "TCP")
                },
                label = { Text("TCP", fontSize = 12.sp) }
            )

            FilterChip(
                selected = selectedTransportProto == "UDP",
                onClick = {
                    onTransportFilterChange(if (selectedTransportProto == "UDP") null else "UDP")
                },
                label = { Text("UDP", fontSize = 12.sp) }
            )

            FilterChip(
                selected = verifiedOnly,
                onClick = { onVerifiedOnlyChange(!verifiedOnly) },
                label = { Text("Verified Only", fontSize = 12.sp) }
            )
        }

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.small
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "🟢 $liveServerCount Reachable  •  🔴 $deadServerCount Offline  •  ${servers.size} Active",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (probeProgress.isRunning || isProbing) {
                        Text(
                            text = "Scanning ${probeProgress.checkedCount}/${probeProgress.totalCount}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                if ((probeProgress.isRunning || isProbing) && probeProgress.totalCount > 0) {
                    Spacer(modifier = Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = {
                            (probeProgress.checkedCount.toFloat() / probeProgress.totalCount.toFloat())
                                .coerceIn(0f, 1f)
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        if (countrySummaries.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                items(countrySummaries.take(12), key = { it.country }) { summary ->
                    val pingHint = summary.bestPingMs?.let { " • ${it}ms" }.orEmpty()
                    AssistChip(
                        onClick = { onQuickConnectCountry(summary) },
                        label = {
                            Text(
                                "${countryCodeToFlag(summary.countryShort)} ${summary.country} (${summary.availableCount})$pingHint",
                                fontSize = 12.sp
                            )
                        }
                    )
                }
            }
        }

        val selectedTabIndex = tabs.indexOfFirst {
            it == filterTab ||
                (filterTab.startsWith("Dead") && it.startsWith("Dead")) ||
                (filterTab.startsWith("Live") && it.startsWith("Live"))
        }.coerceAtLeast(0)

        ScrollableTabRow(
            selectedTabIndex = selectedTabIndex,
            edgePadding = 16.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            tabs.forEachIndexed { index, tab ->
                Tab(
                    selected = index == selectedTabIndex,
                    onClick = { filterTab = tab },
                    text = { Text(tab) }
                )
            }
        }

        if (displayedServers.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    if (filterTab.startsWith("Dead")) "No offline relays recorded" else "No matching VPN relays",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "Try clearing filters, running Check All Live/Dead, or refreshing the server list.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedButton(onClick = onBack) {
                    Text("Back to Dashboard")
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(displayedServers, key = { it.id }) { server ->
                    val isFav = favorites.contains(server.id)
                    val isLive = server.probeStatus == ProbeStatus.LIVE || server.isPreFlightVerified
                    val isDead = server.probeStatus == ProbeStatus.DEAD || server.healthState == ServerHealthState.OFFLINE
                    val healthBadgeText = server.healthState.displayLabel
                    val statusColor = when (server.healthState) {
                        ServerHealthState.EXIT_IP_VERIFIED,
                        ServerHealthState.TUNNEL_VERIFIED,
                        ServerHealthState.AUTHENTICATION_VERIFIED -> Color(0xFF1B5E20)
                        ServerHealthState.PROTOCOL_RESPONDED,
                        ServerHealthState.PORT_REACHABLE -> Color(0xFF2E7D32)
                        ServerHealthState.CHECKING -> Color(0xFFEF6C00)
                        ServerHealthState.STALE -> Color(0xFFF57C00)
                        ServerHealthState.OFFLINE,
                        ServerHealthState.ERROR -> Color(0xFFD32F2F)
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onServerSelected(server) },
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = countryCodeToFlag(server.countryShort),
                                    fontSize = 24.sp
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = if (server.countryShort.isNotBlank()) "${server.country} (${server.countryShort})" else server.country,
                                            fontWeight = FontWeight.SemiBold,
                                            style = MaterialTheme.typography.titleMedium
                                        )
                                        if (isLive) {
                                            Icon(
                                                Icons.Default.CheckCircle,
                                                contentDescription = "Reachable Relay",
                                                tint = Color(0xFF4CAF50),
                                                modifier = Modifier.size(15.dp)
                                            )
                                        }
                                        Surface(
                                            color = statusColor.copy(alpha = 0.14f),
                                            shape = MaterialTheme.shapes.small
                                        ) {
                                            Text(
                                                text = healthBadgeText,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = statusColor,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                    Text(
                                        "${server.name} • ${server.remoteIp}:${server.remotePort} (${server.transportProto}) • ${server.providerName}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(onClick = { onToggleFavorite(server.id) }) {
                                    Icon(
                                        imageVector = if (isFav) Icons.Default.Favorite else Icons.Outlined.FavoriteBorder,
                                        contentDescription = "Favorite",
                                        tint = if (isFav) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Speed, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    val pingLabel = when {
                                        server.verifiedPingMs != null -> "${server.verifiedPingMs}ms (measured)"
                                        server.ping > 0 -> "${server.ping}ms (feed)"
                                        else -> "-"
                                    }
                                    Text(pingLabel, style = MaterialTheme.typography.labelMedium)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Group, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("${server.load} sessions", style = MaterialTheme.typography.labelMedium)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.NetworkCheck, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("${server.speed} Mbps", style = MaterialTheme.typography.labelMedium)
                                }
                                Text(
                                    text = "Up ${formatRelayUptime(server.uptimeSeconds)}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            Spacer(modifier = Modifier.height(6.dp))

                            val probeTimeText = "Checked: ${formatRelativeTimestamp(server.lastProbeAtMs)}"
                            val tunnelTimeText = if (server.lastTunnelVerifiedAtMs > 0L) {
                                " • Tunnel Verified: ${formatRelativeTimestamp(server.lastTunnelVerifiedAtMs)}"
                            } else {
                                ""
                            }
                            val failureInfoText = if (server.consecutiveFailures > 0 || server.lastErrorCategory != ProbeErrorCategory.NONE) {
                                " • Failures: ${server.consecutiveFailures} (${server.lastErrorCategory.displayReason})"
                            } else {
                                ""
                            }
                            Text(
                                text = "$probeTimeText$tunnelTimeText$failureInfoText",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (server.consecutiveFailures > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Spacer(modifier = Modifier.height(10.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Surface(
                                        color = if (isLive) Color(0xFF4CAF50).copy(alpha = 0.15f)
                                        else MaterialTheme.colorScheme.secondaryContainer,
                                        shape = MaterialTheme.shapes.small
                                    ) {
                                        Text(
                                            text = "Score ${server.smartScore.toInt()}",
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                    server.tags.take(4).forEach { tag ->
                                        Surface(
                                            color = MaterialTheme.colorScheme.primaryContainer,
                                            shape = MaterialTheme.shapes.small
                                        ) {
                                            Text(
                                                tag,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer
                                            )
                                        }
                                    }
                                }

                                Spacer(modifier = Modifier.width(8.dp))

                                if (!server.openVpnConfigBase64.isNullOrBlank()) {
                                    OutlinedButton(
                                        onClick = { onSaveServerOvpn(server) },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                        modifier = Modifier.height(32.dp)
                                    ) {
                                        Text(".ovpn", fontSize = 11.sp)
                                    }
                                    Spacer(modifier = Modifier.width(6.dp))
                                }

                                Button(
                                    onClick = { onServerSelected(server) },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                    modifier = Modifier.height(32.dp)
                                ) {
                                    Text(if (isDead) "Retry" else "Connect", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
