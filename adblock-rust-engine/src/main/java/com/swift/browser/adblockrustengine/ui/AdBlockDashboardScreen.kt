package com.swift.browser.adblockrustengine.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swift.browser.adblockrustengine.BraveAdBlockEngine
import com.swift.browser.adblockrustengine.FilterListRegistry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdBlockDashboardScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val engine = remember(context) { BraveAdBlockEngine.getInstance(context) }
    val state by engine.uiState.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var customRulesDraft by remember(state.customRulesText) { mutableStateOf(state.customRulesText) }

    LaunchedEffect(Unit) {
        engine.initializeAsync()
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = Color(0xFF0B1120),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Brave AdBlock Rust Engine", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = Color.White)
                        Text(state.nativeVersion, fontSize = 11.sp, color = Color(0xFF94A3B8), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF0F172A))
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            TabRow(
                selectedTabIndex = selectedTab,
                containerColor = Color(0xFF0F172A),
                contentColor = Color(0xFFFB542B)
            ) {
                Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Protection") })
                Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Filter Lists") })
                Tab(selected = selectedTab == 2, onClick = { selectedTab = 2 }, text = { Text("Custom & Logs") })
            }

            when (selectedTab) {
                0 -> ProtectionOverviewTab(engine = engine, state = state)
                1 -> FilterListsTab(engine = engine, state = state)
                else -> CustomRulesAndLogsTab(
                    engine = engine,
                    state = state,
                    customRulesDraft = customRulesDraft,
                    onDraftChange = { customRulesDraft = it }
                )
            }
        }
    }
}

@Composable
private fun ProtectionOverviewTab(
    engine: BraveAdBlockEngine,
    state: com.swift.browser.adblockrustengine.model.AdBlockUiState
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color(0xFF1E293B),
                border = BorderStroke(1.dp, if (state.isNativeLoaded) Color(0xFFFB542B).copy(alpha = 0.5f) else Color(0xFFEF4444))
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Icon(Icons.Default.Shield, contentDescription = null, tint = Color(0xFFFB542B), modifier = Modifier.size(28.dp))
                            Column {
                                Text("Global Ad & Tracker Shield", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Color.White)
                                Text(
                                    if (state.isNativeLoaded) "Native Brave Rust Engine Active" else "Native Library Unavailable",
                                    fontSize = 12.sp,
                                    color = if (state.isNativeLoaded) Color(0xFF10B981) else Color(0xFFEF4444)
                                )
                            }
                        }
                        Switch(
                            checked = state.isGlobalEnabled,
                            onCheckedChange = { engine.setGlobalEnabled(it) },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = Color(0xFFFB542B))
                        )
                    }

                    HorizontalDivider(color = Color(0xFF334155))

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        StatBadge("Session Blocked", "${state.sessionBlocked}", Color(0xFFFB542B))
                        StatBadge("Lifetime Blocked", "${state.totalLifetimeBlocked}", Color(0xFF10B981))
                        StatBadge("Active Lists", "${state.enabledListIds.size}", Color(0xFF38BDF8))
                    }
                }
            }
        }

        item {
            EngineToggleCard(
                title = "YouTube & Video Streaming Defuser",
                description = "Strips ytInitialPlayerResponse & /youtubei/v1/player adPlacements, blocks ad servers, and skips residual overlays.",
                checked = state.isYouTubeShieldEnabled,
                onCheckedChange = { engine.setYouTubeShieldEnabled(it) }
            )
        }

        item {
            EngineToggleCard(
                title = "Brave Cosmetic Element Hiding",
                description = "Queries Brave adblock-rust CSS selectors + MutationObserver to remove blank ad frames on all websites.",
                checked = state.isCosmeticFilteringEnabled,
                onCheckedChange = { engine.setCosmeticFilteringEnabled(it) }
            )
        }

        item {
            EngineToggleCard(
                title = "Scriptlet & Anti-AdBlock Shield",
                description = "Runs uBlock/Brave +js(...) scriptlets before page load to block popunders and anti-adblock detection.",
                checked = state.isScriptletsEnabled,
                onCheckedChange = { engine.setScriptletsEnabled(it) }
            )
        }

        item {
            EngineToggleCard(
                title = "Aggressive Blocking Mode",
                description = "Full Brave Aggressive shield: intercepts top-level ad/\$popup redirect domains, first-party trackers, and Indian regional lists.",
                checked = state.isAggressiveMode,
                onCheckedChange = { engine.setAggressiveMode(it) }
            )
        }

        item {
            EngineToggleCard(
                title = "Fingerprinting & Global Privacy Control",
                description = "Brave deterministic Canvas/Audio farbling, navigator.sendBeacon tracker guard, and navigator.globalPrivacyControl = true.",
                checked = state.isFingerprintShieldEnabled,
                onCheckedChange = { engine.setFingerprintShieldEnabled(it) }
            )
        }

        item {
            EngineToggleCard(
                title = "Clean URLs, Debounce & \$removeparam",
                description = "Skips affiliate/redirect bounce domains (debounce.json) and removes tracking parameters cleanly.",
                checked = state.isUrlSanitizerEnabled,
                onCheckedChange = { engine.setUrlSanitizerEnabled(it) }
            )
        }

        item {
            EngineToggleCard(
                title = "Block Cross-Site (3rd-Party) Cookies",
                description = "Blocks cross-site tracking cookies in WebView for all shielded sites unless whitelisted.",
                checked = state.isBlockThirdPartyCookies,
                onCheckedChange = { engine.setBlockThirdPartyCookiesEnabled(it) }
            )
        }

        if (state.whitelistedHosts.isNotEmpty()) {
            item {
                Text("Whitelisted Sites (Shields Down)", fontWeight = FontWeight.Bold, color = Color(0xFF94A3B8), fontSize = 13.sp)
            }
            items(state.whitelistedHosts.toList()) { host ->
                Surface(shape = RoundedCornerShape(10.dp), color = Color(0xFF1E293B)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(host, color = Color.White, fontSize = 14.sp)
                        TextButton(onClick = { engine.setSiteShieldEnabled(host, true) }) {
                            Text("Enable Shields", color = Color(0xFFFB542B))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterListsTab(
    engine: BraveAdBlockEngine,
    state: com.swift.browser.adblockrustengine.model.AdBlockUiState
) {
    val lastUpdatedStr = remember(state.lastUpdatedTimestamp) {
        if (state.lastUpdatedTimestamp <= 0L) "Using pre-compiled offline Flatbuffer rules (47 official lists + 7,595 popup rules)"
        else "Last updated: ${SimpleDateFormat("MMM dd, yyyy HH:mm", Locale.getDefault()).format(Date(state.lastUpdatedTimestamp))}"
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Surface(shape = RoundedCornerShape(14.dp), color = Color(0xFF1E293B), border = BorderStroke(1.dp, Color(0xFF334155))) {
                Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(lastUpdatedStr, fontSize = 12.sp, color = Color(0xFFCBD5E1))
                    if (!state.updateStatusMessage.isNullOrBlank()) {
                        Text(state.updateStatusMessage, fontSize = 12.sp, color = Color(0xFF38BDF8))
                    }
                    Button(
                        onClick = { engine.updateFilterListsNow() },
                        enabled = !state.isUpdatingLists,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFB542B))
                    ) {
                        if (state.isUpdatingLists) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Updating & Compiling in Rust...")
                        } else {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Update Filter Lists Online Now")
                        }
                    }
                }
            }
        }

        items(FilterListRegistry.DEFAULT_LISTS) { spec ->
            val enabled = spec.id in state.enabledListIds
            Surface(shape = RoundedCornerShape(12.dp), color = Color(0xFF1E293B)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(spec.name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = Color.White)
                        Text(spec.description, fontSize = 11.sp, color = Color(0xFF94A3B8))
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { engine.toggleFilterList(spec.id, it) }
                    )
                }
            }
        }
    }
}

@Composable
private fun CustomRulesAndLogsTab(
    engine: BraveAdBlockEngine,
    state: com.swift.browser.adblockrustengine.model.AdBlockUiState,
    customRulesDraft: String,
    onDraftChange: (String) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("Custom AdBlock Rules (ABP / uBlock Syntax)", fontWeight = FontWeight.Bold, color = Color.White, fontSize = 14.sp)
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = customRulesDraft,
                onValueChange = onDraftChange,
                modifier = Modifier.fillMaxWidth().height(130.dp),
                placeholder = { Text("Example:\n||ads.example.com^\nexample.com##.promo-banner", fontSize = 12.sp) },
                textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Color.White),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = Color(0xFF1E293B),
                    unfocusedContainerColor = Color(0xFF1E293B),
                    focusedBorderColor = Color(0xFFFB542B),
                    unfocusedBorderColor = Color(0xFF334155)
                )
            )
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = { engine.updateCustomRulesAndReload(customRulesDraft) },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3B82F6))
            ) {
                Text("Apply & Hot-Reload Rust Engine")
            }
        }

        item {
            HorizontalDivider(color = Color(0xFF334155))
            Text("Live Blocked Network Log (${state.recentBlockedLogs.size})", fontWeight = FontWeight.Bold, color = Color.White, fontSize = 14.sp)
        }

        items(state.recentBlockedLogs) { item ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1E293B), RoundedCornerShape(10.dp))
                    .padding(10.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        "${item.action} (${item.resourceType})",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (item.action == "YOUTUBE_AD_DEFUSED") Color(0xFFF59E0B) else Color(0xFFEF4444)
                    )
                    Text(item.host, fontSize = 11.sp, color = Color(0xFF94A3B8))
                }
                Text(item.requestUrl, fontSize = 11.sp, color = Color(0xFFE2E8F0), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!item.rule.isNullOrBlank()) {
                    Text("Rule: ${item.rule}", fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = Color(0xFF38BDF8), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun StatBadge(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, color = color)
        Text(label, fontSize = 11.sp, color = Color(0xFF94A3B8))
    }
}

@Composable
private fun EngineToggleCard(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Surface(shape = RoundedCornerShape(12.dp), color = Color(0xFF1E293B)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = Color.White)
                Text(description, fontSize = 11.sp, color = Color(0xFF94A3B8))
            }
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        }
    }
}
