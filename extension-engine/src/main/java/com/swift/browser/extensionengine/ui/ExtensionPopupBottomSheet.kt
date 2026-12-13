package com.swift.browser.extensionengine.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ViewSidebar
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.swift.browser.extensionengine.ExtensionEngineApi
import com.swift.browser.extensionengine.ParsedExtension

/**
 * Responsive bottom-anchored / modal extension popup host.
 * Uses an opaque Dialog surface instead of a translucent animated sheet layer so Android Chromium
 * WebView keeps a valid hardware surface without black frames.
 */
@Composable
fun ExtensionPopupBottomSheet(
    show: Boolean,
    extension: ParsedExtension?,
    popupUrl: String?,
    api: ExtensionEngineApi,
    onDismiss: () -> Unit
) {
    if (!show || extension == null || popupUrl == null) return

    var isLoading by remember(extension.id, popupUrl) { mutableStateOf(true) }
    var reloadNonce by remember(extension.id, popupUrl) { mutableIntStateOf(0) }
    val activeTabId = remember(extension.id, popupUrl) { api.getActiveTabId() }
    val hasSidePanel = extension.sidePanelPath.isNotBlank()
    val hasOptions = extension.optionsPage.isNotBlank()

    BackHandler(enabled = true, onBack = onDismiss)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                ),
            contentAlignment = Alignment.BottomCenter
        ) {
            val isWideScreen = maxWidth >= 600.dp
            val sheetModifier = if (isWideScreen) {
                Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .fillMaxHeight(0.86f)
                    .padding(bottom = 16.dp)
            } else {
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.84f)
            }
            val sheetShape = if (isWideScreen) {
                RoundedCornerShape(20.dp)
            } else {
                RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
            }

            Surface(
                modifier = sheetModifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    ),
                shape = sheetShape,
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 4.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .navigationBarsPadding()
                        .imePadding()
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp, bottom = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .width(36.dp)
                                .height(4.dp)
                                .background(
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                                    RoundedCornerShape(2.dp)
                                )
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ExtensionBrandIcon(
                                extension = extension,
                                api = api,
                                tabId = activeTabId,
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = extension.name,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Extension popup",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        if (hasSidePanel) {
                            IconButton(
                                onClick = {
                                    onDismiss()
                                    api.openSidePanel(extension.id, activeTabId)
                                },
                                modifier = Modifier.testTag("extension_popup_side_panel_button")
                            ) {
                                Icon(Icons.Default.ViewSidebar, contentDescription = "Open side panel")
                            }
                        }
                        if (hasOptions) {
                            IconButton(
                                onClick = {
                                    onDismiss()
                                    api.openOptionsPage(extension.id)
                                },
                                modifier = Modifier.testTag("extension_popup_options_button")
                            ) {
                                Icon(Icons.Default.Settings, contentDescription = "Extension options")
                            }
                        }
                        IconButton(
                            onClick = {
                                if (api.openUrlInTab(popupUrl)) {
                                    onDismiss()
                                }
                            },
                            modifier = Modifier.testTag("extension_popup_open_tab_button")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "Open popup in new tab")
                        }
                        IconButton(
                            onClick = {
                                isLoading = true
                                reloadNonce++
                            },
                            modifier = Modifier.testTag("extension_popup_reload_button")
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "Reload popup")
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("extension_popup_close_button")
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "Close popup")
                        }
                    }

                    if (isLoading) {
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
                        key(reloadNonce) {
                            val actionHost = remember(extension.id, popupUrl, activeTabId, reloadNonce) {
                                ExtensionUiHost.ActionHost(
                                    extensionId = extension.id,
                                    actionUrl = popupUrl,
                                    tabId = activeTabId
                                )
                            }

                            GenericExtensionPageView(
                                extensionId = extension.id,
                                pageUrl = popupUrl,
                                api = api,
                                tabId = activeTabId,
                                uiHost = actionHost,
                                onPageFinished = { isLoading = false },
                                onCloseWindow = onDismiss,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
            }
        }
    }
}
