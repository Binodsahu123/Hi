package com.swift.browser.extensionengine.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ViewSidebar
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swift.browser.extensionengine.ExtensionEngineApi
import com.swift.browser.extensionengine.ExtensionSurfaceType
import com.swift.browser.extensionengine.ParsedExtension

/**
 * Chrome-style persistent extension side panel surface.
 * Rendered either docked side-by-side on wide screens or as a responsive end overlay sheet on phones.
 * Reacts live to tab switches, chrome.sidePanel.setOptions(), and supports switching between
 * installed extensions that expose a side panel.
 */
@Composable
fun ExtensionSidePanelSurface(
    extension: ParsedExtension,
    panelUrl: String,
    api: ExtensionEngineApi,
    tabId: String? = null,
    isPrivate: Boolean = false,
    onSelectExtension: ((String) -> Unit)? = null,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sidePanelVersion by api.sidePanelStateVersion.collectAsState()
    val uiState by api.uiState.collectAsState()
    val resolvedSurface = remember(extension.id, panelUrl, tabId, sidePanelVersion) {
        api.resolveSidePanelSurface(extension.id, tabId)
    }
    val effectivePanelUrl = when {
        resolvedSurface == null -> panelUrl
        resolvedSurface.surfaceType == ExtensionSurfaceType.SIDE_PANEL && resolvedSurface.fullUrl.isNotBlank() -> resolvedSurface.fullUrl
        else -> ""
    }
    val isPanelEnabledForTab = effectivePanelUrl.isNotBlank()
    val sidePanelExtensions = remember(uiState.enabledExtensions, tabId, sidePanelVersion) {
        api.getExtensionsWithSidePanel(tabId)
    }
    val hasOptions = extension.optionsPage.isNotBlank()

    var isLoading by remember(extension.id, effectivePanelUrl, tabId) { mutableStateOf(isPanelEnabledForTab) }
    var reloadNonce by remember(extension.id, effectivePanelUrl, tabId) { mutableIntStateOf(0) }
    var showSwitcherMenu by remember { mutableStateOf(false) }

    LaunchedEffect(tabId, sidePanelVersion) {
        api.syncActiveSidePanelForTab(tabId)
    }

    BackHandler(enabled = true, onBack = onClose)

    Surface(
        modifier = modifier
            .fillMaxHeight()
            .widthIn(max = 420.dp),
        tonalElevation = 4.dp,
        shadowElevation = 8.dp,
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .then(
                                if (sidePanelExtensions.size > 1) {
                                    Modifier
                                        .clickable { showSwitcherMenu = true }
                                        .testTag("extension_side_panel_switcher_button")
                                } else {
                                    Modifier
                                }
                            )
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ExtensionBrandIcon(
                            extension = extension,
                            api = api,
                            tabId = tabId,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f, fill = false)) {
                            Text(
                                text = extension.name,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (isPanelEnabledForTab) "Side panel" else "Disabled on this tab",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                        if (sidePanelExtensions.size > 1) {
                            Icon(
                                imageVector = Icons.Default.ArrowDropDown,
                                contentDescription = "Switch side panel extension",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = showSwitcherMenu,
                        onDismissRequest = { showSwitcherMenu = false }
                    ) {
                        sidePanelExtensions.forEach { candidate ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = candidate.name,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        fontWeight = if (candidate.id == extension.id) FontWeight.Bold else FontWeight.Normal
                                    )
                                },
                                leadingIcon = {
                                    ExtensionBrandIcon(
                                        extension = candidate,
                                        api = api,
                                        tabId = tabId,
                                        modifier = Modifier.size(20.dp)
                                    )
                                },
                                onClick = {
                                    showSwitcherMenu = false
                                    if (candidate.id != extension.id) {
                                        if (onSelectExtension != null) {
                                            onSelectExtension(candidate.id)
                                        } else {
                                            api.openSidePanel(candidate.id, tabId)
                                        }
                                    }
                                }
                            )
                        }
                    }
                }

                if (hasOptions) {
                    IconButton(
                        onClick = { api.openOptionsPage(extension.id) },
                        modifier = Modifier.testTag("extension_side_panel_options_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Extension Options"
                        )
                    }
                }
                if (isPanelEnabledForTab) {
                    IconButton(
                        onClick = {
                            if (api.openUrlInTab(effectivePanelUrl)) {
                                onClose()
                            }
                        },
                        modifier = Modifier.testTag("extension_side_panel_open_tab_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                            contentDescription = "Open Side Panel in Tab"
                        )
                    }
                    IconButton(
                        onClick = {
                            isLoading = true
                            reloadNonce++
                        },
                        modifier = Modifier.testTag("extension_side_panel_reload_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Reload Side Panel"
                        )
                    }
                }
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("extension_side_panel_close_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close Side Panel"
                    )
                }
            }

            if (isLoading && isPanelEnabledForTab) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(MaterialTheme.colorScheme.surface)
            ) {
                if (isPanelEnabledForTab) {
                    val sidePanelHost = remember(extension.id, effectivePanelUrl, tabId, isPrivate, reloadNonce) {
                        ExtensionUiHost.SidePanelHost(
                            extensionId = extension.id,
                            panelUrl = effectivePanelUrl,
                            isPrivate = isPrivate,
                            tabId = tabId
                        )
                    }

                    key(reloadNonce, effectivePanelUrl, tabId) {
                        GenericExtensionPageView(
                            extensionId = extension.id,
                            pageUrl = effectivePanelUrl,
                            api = api,
                            isPrivate = isPrivate,
                            tabId = tabId,
                            uiHost = sidePanelHost,
                            onPageFinished = { isLoading = false },
                            onCloseWindow = onClose,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.ViewSidebar,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(40.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Side panel unavailable for this tab",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "${extension.name} disabled its side panel on the current tab. Switch tabs or pick another extension above.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }
}
