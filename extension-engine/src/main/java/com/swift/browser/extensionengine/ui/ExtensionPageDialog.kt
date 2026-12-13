package com.swift.browser.extensionengine.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.swift.browser.extensionengine.ExtensionEngineApi
import com.swift.browser.extensionengine.ExtensionSurfaceType
import com.swift.browser.extensionengine.ParsedExtension

/** Full-screen host for options pages, DevTools panels, and other user-visible extension pages. */
@Composable
fun ExtensionPageDialog(
    show: Boolean,
    extension: ParsedExtension?,
    pageUrl: String?,
    api: ExtensionEngineApi,
    title: String = "Extension page",
    surfaceType: ExtensionSurfaceType = ExtensionSurfaceType.EXTENSION_PAGE,
    onDismiss: () -> Unit
) {
    if (!show || extension == null || pageUrl.isNullOrBlank()) return

    var isLoading by remember(extension.id, pageUrl) { mutableStateOf(true) }
    var reloadKey by remember(extension.id, pageUrl) { mutableIntStateOf(0) }
    val activeTabId = remember(extension.id, pageUrl) { api.getActiveTabId() }

    BackHandler(enabled = true, onBack = onDismiss)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
            ) {
                Surface(
                    tonalElevation = 3.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ExtensionBrandIcon(
                            extension = extension,
                            api = api,
                            tabId = activeTabId,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = extension.name,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = title,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.sp
                            )
                        }
                        IconButton(
                            onClick = {
                                if (api.openUrlInTab(pageUrl)) {
                                    onDismiss()
                                }
                            },
                            modifier = Modifier.testTag("extension_page_open_tab_button")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "Open in new tab")
                        }
                        IconButton(
                            onClick = {
                                isLoading = true
                                reloadKey++
                            },
                            modifier = Modifier.testTag("extension_page_reload_button")
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "Reload Page")
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("extension_page_close_button")
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "Close")
                        }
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
                    key(reloadKey) {
                        val pageHost = remember(extension.id, pageUrl, surfaceType, activeTabId, reloadKey) {
                            when (surfaceType) {
                                ExtensionSurfaceType.OPTIONS_PAGE -> ExtensionUiHost.OptionsHost(
                                    extensionId = extension.id,
                                    optionsUrl = pageUrl
                                )
                                ExtensionSurfaceType.DEVTOOLS_PANEL -> ExtensionUiHost.DevToolsHost(
                                    extensionId = extension.id,
                                    devtoolsUrl = pageUrl,
                                    tabId = activeTabId
                                )
                                else -> ExtensionUiHost.ExtensionPageHost(
                                    extensionId = extension.id,
                                    pageUrl = pageUrl,
                                    tabId = activeTabId
                                )
                            }
                        }

                        GenericExtensionPageView(
                            extensionId = extension.id,
                            pageUrl = pageUrl,
                            api = api,
                            tabId = activeTabId,
                            uiHost = pageHost,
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
