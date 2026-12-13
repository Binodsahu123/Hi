package com.swift.browser.adblockrustengine.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swift.browser.adblockrustengine.BraveAdBlockEngine
import com.swift.browser.adblockrustengine.model.BlockedRequestLog

/**
 * Brave-style per-site Shield bottom sheet.
 * Displays live blocked counters, global/site UP-DOWN switch, granular protections
 * (Cosmetic filtering, Scriptlets, YouTube shield), and blocked request inspection.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdBlockShieldBottomSheet(
    show: Boolean,
    pageUrl: String,
    tabId: String?,
    engine: BraveAdBlockEngine,
    onDismiss: () -> Unit,
    onReloadPage: () -> Unit,
    onOpenDashboard: () -> Unit
) {
    if (!show) return

    val uiState by engine.uiState.collectAsState()
    val tabVersion by engine.tabBlockCountVersion.collectAsState()
    val host = remember(pageUrl) { engine.extractHost(pageUrl) ?: "This page" }
    val isSiteShieldUp = remember(uiState.isGlobalEnabled, uiState.whitelistedHosts, pageUrl) {
        engine.isShieldActiveForPage(pageUrl)
    }
    val tabBlockedCount = remember(tabId, tabVersion) { engine.getBlockedCountForTab(tabId) }
    val tabLogs = remember(tabId, tabVersion) { engine.getBlockedLogsForTab(tabId) }
    var showBlockedDetails by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0F172A),
        contentColor = Color.White,
        dragHandle = { BottomSheetDefaults.DragHandle(color = Color(0xFF475569)) }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header + Shield Status
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(
                                if (isSiteShieldUp) Color(0xFFFB542B).copy(alpha = 0.2f)
                                else Color(0xFF64748B).copy(alpha = 0.2f)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isSiteShieldUp) Icons.Default.Shield else Icons.Default.RemoveModerator,
                            contentDescription = "Brave AdBlock Shield",
                            tint = if (isSiteShieldUp) Color(0xFFFB542B) else Color(0xFF94A3B8),
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Column {
                        Text(
                            text = host,
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = Color.White
                        )
                        Text(
                            text = if (isSiteShieldUp) "Brave Rust Shields are UP" else "Shields are DOWN for this site",
                            fontSize = 12.sp,
                            color = if (isSiteShieldUp) Color(0xFFFB542B) else Color(0xFF94A3B8)
                        )
                    }
                }

                Switch(
                    checked = isSiteShieldUp,
                    onCheckedChange = { enabled ->
                        if (!uiState.isGlobalEnabled && enabled) {
                            engine.setGlobalEnabled(true)
                        }
                        engine.setSiteShieldEnabled(pageUrl, enabled)
                        onReloadPage()
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = Color(0xFFFB542B)
                    )
                )
            }

            // Counter Card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color(0xFF1E293B),
                border = BorderStroke(1.dp, Color(0xFF334155))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text(
                            text = "$tabBlockedCount",
                            fontSize = 32.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFFFB542B)
                        )
                        Text(
                            text = "Trackers & Ads blocked on this page",
                            fontSize = 12.sp,
                            color = Color(0xFFCBD5E1)
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = "${uiState.totalLifetimeBlocked}",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF10B981)
                        )
                        Text(
                            text = "Total Lifetime",
                            fontSize = 11.sp,
                            color = Color(0xFF94A3B8)
                        )
                    }
                }
            }

            // Feature Switches
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color(0xFF1E293B).copy(alpha = 0.7f),
                border = BorderStroke(1.dp, Color(0xFF334155))
            ) {
                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                    ShieldFeatureRow(
                        title = "YouTube & Media Ad Defuser",
                        subtitle = "Prunes player adPlacements + auto-skips overlays",
                        checked = uiState.isYouTubeShieldEnabled,
                        onCheckedChange = {
                            engine.setYouTubeShieldEnabled(it)
                            onReloadPage()
                        }
                    )
                    HorizontalDivider(color = Color(0xFF334155), modifier = Modifier.padding(horizontal = 16.dp))
                    ShieldFeatureRow(
                        title = "Cosmetic Element Hiding",
                        subtitle = "Collapses empty ad containers via DOM CSS rules",
                        checked = uiState.isCosmeticFilteringEnabled,
                        onCheckedChange = {
                            engine.setCosmeticFilteringEnabled(it)
                            onReloadPage()
                        }
                    )
                    HorizontalDivider(color = Color(0xFF334155), modifier = Modifier.padding(horizontal = 16.dp))
                    ShieldFeatureRow(
                        title = "Anti-AdBlock & Popup Scriptlets",
                        subtitle = "Runs uBlock/Brave +js() scriptlets, \$popup & CSP guards",
                        checked = uiState.isScriptletsEnabled,
                        onCheckedChange = {
                            engine.setScriptletsEnabled(it)
                            onReloadPage()
                        }
                    )
                    HorizontalDivider(color = Color(0xFF334155), modifier = Modifier.padding(horizontal = 16.dp))
                    ShieldFeatureRow(
                        title = "Brave Aggressive Blocking Mode",
                        subtitle = "Blocks 3p trackers, first-party ads & click redirects",
                        checked = uiState.isAggressiveMode,
                        onCheckedChange = {
                            engine.setAggressiveMode(it)
                            onReloadPage()
                        }
                    )
                    HorizontalDivider(color = Color(0xFF334155), modifier = Modifier.padding(horizontal = 16.dp))
                    ShieldFeatureRow(
                        title = "Fingerprint & GPC Farbling Shield",
                        subtitle = "Randomizes Canvas/Audio fingerprints & sends GPC",
                        checked = uiState.isFingerprintShieldEnabled,
                        onCheckedChange = {
                            engine.setFingerprintShieldEnabled(it)
                            onReloadPage()
                        }
                    )
                    HorizontalDivider(color = Color(0xFF334155), modifier = Modifier.padding(horizontal = 16.dp))
                    ShieldFeatureRow(
                        title = "Clean URLs & Bounce Redirect Skipper",
                        subtitle = "Strips fbclid/gclid/utm & skips ad tracker bounces",
                        checked = uiState.isUrlSanitizerEnabled,
                        onCheckedChange = {
                            engine.setUrlSanitizerEnabled(it)
                            onReloadPage()
                        }
                    )
                    HorizontalDivider(color = Color(0xFF334155), modifier = Modifier.padding(horizontal = 16.dp))
                    ShieldFeatureRow(
                        title = "Block Cross-Site (3rd-Party) Cookies",
                        subtitle = "Blocks third-party tracking cookies on shielded sites",
                        checked = uiState.isBlockThirdPartyCookies,
                        onCheckedChange = {
                            engine.setBlockThirdPartyCookiesEnabled(it)
                            onReloadPage()
                        }
                    )
                }
            }

            // Blocked Items Expandable Section
            if (tabLogs.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFF1E293B),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { showBlockedDetails = !showBlockedDetails }
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "View ${tabLogs.size} blocked requests on $host",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xFF38BDF8)
                            )
                            Icon(
                                imageVector = if (showBlockedDetails) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null,
                                tint = Color(0xFF38BDF8)
                            )
                        }
                        if (showBlockedDetails) {
                            Spacer(modifier = Modifier.height(8.dp))
                            LazyColumn(
                                modifier = Modifier.heightIn(max = 180.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                items(tabLogs.take(25)) { log ->
                                    BlockedRequestRowCompact(log)
                                }
                            }
                        }
                    }
                }
            }

            // Open Full Dashboard Button
            Button(
                onClick = {
                    onDismiss()
                    onOpenDashboard()
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFB542B))
            ) {
                Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Brave Rust Engine Settings & Filter Lists", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun ShieldFeatureRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Color.White)
            Text(subtitle, fontSize = 11.sp, color = Color(0xFF94A3B8))
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = Color(0xFF3B82F6)
            )
        )
    }
}

@Composable
private fun BlockedRequestRowCompact(log: BlockedRequestLog) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF0F172A), RoundedCornerShape(8.dp))
            .padding(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "${log.action} • ${log.resourceType.uppercase()}",
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = if (log.action == "YOUTUBE_AD_DEFUSED") Color(0xFFF59E0B) else Color(0xFFEF4444)
            )
            if (!log.rule.isNullOrBlank()) {
                Text(
                    text = log.rule.take(36),
                    fontSize = 10.sp,
                    color = Color(0xFF94A3B8),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Text(
            text = log.requestUrl,
            fontSize = 11.sp,
            color = Color(0xFFCBD5E1),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
