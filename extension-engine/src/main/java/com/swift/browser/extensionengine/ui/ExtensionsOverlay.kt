package com.swift.browser.extensionengine.ui

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.swift.browser.extensionengine.ExtensionEngineApi
import com.swift.browser.extensionengine.ParsedExtension

@Composable
fun ExtensionsOverlay(
    show: Boolean,
    api: ExtensionEngineApi,
    onDismiss: () -> Unit
) {
    if (!show) return
    val context = LocalContext.current
    val state by api.uiState.collectAsState()
    val isDark = isSystemInDarkTheme()

    var activeTabIdx by remember { mutableIntStateOf(0) }
    val tabs = remember {
        listOf(
            "Extensions Hub",
            "ZIP Extension Installer",
            "Developer Console"
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = if (isDark) Color(0xFF0F172A) else MaterialTheme.colorScheme.background,
            contentColor = if (isDark) Color.White else MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.fillMaxSize()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .padding(16.dp)
            ) {
                // Exact OLD Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back",
                                tint = if (isDark) Color.White else LocalContentColor.current
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Icon(
                            imageVector = Icons.Default.Extension,
                            contentDescription = null,
                            tint = Color(0xFF6366F1),
                            modifier = Modifier.size(26.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Chrome Extensions",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // TabRow
                TabRow(
                    selectedTabIndex = activeTabIdx,
                    containerColor = Color.Transparent,
                    contentColor = Color(0xFF6366F1),
                    divider = {}
                ) {
                    tabs.forEachIndexed { idx, label ->
                        Tab(
                            selected = activeTabIdx == idx,
                            onClick = { android.os.Handler(android.os.Looper.getMainLooper()).post { activeTabIdx = idx } },
                            text = {
                                Text(
                                    text = label,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Installation Progress Indicator
                if (state.isInstalling) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = Color(0xFF6366F1)
                    )
                    state.installProgressMessage?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF6366F1),
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    }
                }

                // Error alert if present
                state.errorMessage?.let { error ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.Error, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(text = error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            IconButton(onClick = { android.os.Handler(android.os.Looper.getMainLooper()).post { api.dismissError() } }) {
                                Icon(Icons.Default.Close, contentDescription = "Dismiss error")
                            }
                        }
                    }
                }

                // Content area
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    when (activeTabIdx) {
                        0 -> ExtensionsHubList(
                            extensions = state.installedExtensions,
                            api = api
                        )
                        1 -> ZipExtensionInstallerContent(api = api)
                        2 -> DeveloperConsoleContent(api = api)
                    }
                }
            }
        }
    }
}

@Composable
fun ZipExtensionInstallerContent(api: ExtensionEngineApi) {
    val context = LocalContext.current
    val zipPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            api.installFromZip(uri)
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF10B981).copy(alpha = 0.12f)),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF10B981).copy(alpha = 0.25f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .background(Color(0xFF10B981).copy(alpha = 0.2f), shape = CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.FolderZip,
                    contentDescription = null,
                    tint = Color(0xFF10B981),
                    modifier = Modifier.size(28.dp)
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "ZIP Extension Installer",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Select a local WebExtension archive (.zip or .crx) containing manifest.json to install.",
                fontSize = 12.sp,
                color = Color.Gray
            )
            Spacer(modifier = Modifier.height(16.dp))
            Button(
                onClick = {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        zipPickerLauncher.launch(
                            arrayOf(
                                "application/zip",
                                "application/x-zip-compressed",
                                "application/x-chrome-extension",
                                "application/octet-stream",
                                "*/*"
                            )
                        )
                    }
                },
                modifier = Modifier.testTag("select_zip_crx_button"),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981))
            ) {
                Icon(Icons.Default.FileUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Select ZIP / CRX")
            }
        }
    }
}

@Composable
fun DeveloperConsoleContent(api: ExtensionEngineApi) {
    DeveloperConsolePanel(show = true, api = api, onDismiss = {})
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExtensionManagerCard(
    extension: ParsedExtension,
    onToggle: (Boolean) -> Unit,
    onOpenPopup: () -> Unit,
    onOpenSidePanel: () -> Unit = {},
    onOpenOptions: () -> Unit = {},
    onOpenDevTools: () -> Unit = {},
    onLaunch: () -> Unit = {},
    onDetails: () -> Unit,
    onExport: () -> Unit,
    onShare: () -> Unit,
    onUninstall: () -> Unit
) {
    val hasSidePanel = extension.sidePanelPath.isNotBlank()
    val hasPopup = extension.actionPopup.isNotBlank() || extension.popupPath.isNotBlank() || extension.actionSpec.defaultPopup.isNotBlank()
    val hasOptions = extension.optionsPage.isNotBlank()
    val hasDevTools = extension.devtoolsPagePath.isNotBlank()
    val hasUrlOverrides = extension.urlOverrides.isNotEmpty()
    val hasServiceWorker = extension.isServiceWorker || extension.backgroundScripts.isNotEmpty() || extension.backgroundPath.isNotBlank() || extension.backgroundSpec.page.isNotBlank()
    val hasContentScripts = extension.contentScripts.isNotEmpty()

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        ),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                val cardContext = androidx.compose.ui.platform.LocalContext.current
                val cardApi = remember(cardContext) { ExtensionEngineApi.getInstance(cardContext) }
                ExtensionBrandIcon(
                    extension = extension,
                    api = cardApi,
                    tint = if (extension.isEnabled) MaterialTheme.colorScheme.primary else Color.Gray,
                    modifier = Modifier.size(32.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = extension.name,
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                text = "v${extension.version}",
                                fontSize = 10.sp,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Text(
                                text = "MV${extension.manifestVersion}",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                            )
                        }
                    }
                    if (extension.description.isNotBlank()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = extension.description,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (hasSidePanel) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f)
                            ) {
                                Text(
                                    text = "Side Panel",
                                    fontSize = 9.sp,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                        if (hasPopup) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                            ) {
                                Text(
                                    text = "Popup UI",
                                    fontSize = 9.sp,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                        if (hasOptions) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                            ) {
                                Text(
                                    text = "Options",
                                    fontSize = 9.sp,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                        if (hasDevTools) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f)
                            ) {
                                Text(
                                    text = "DevTools",
                                    fontSize = 9.sp,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                        if (hasUrlOverrides) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            ) {
                                Text(
                                    text = "URL Override",
                                    fontSize = 9.sp,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                        if (hasServiceWorker) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                            ) {
                                Text(
                                    text = if (extension.isServiceWorker) "Service Worker" else "Background",
                                    fontSize = 9.sp,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                        if (hasContentScripts) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Text(
                                    text = "Content Scripts",
                                    fontSize = 9.sp,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = extension.isEnabled,
                    onCheckedChange = onToggle
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onDetails,
                    modifier = Modifier.testTag("extension_card_details_button")
                ) {
                    Icon(Icons.Default.Info, contentDescription = "Details", tint = MaterialTheme.colorScheme.primary)
                }
                if (extension.isEnabled) {
                    if (hasSidePanel) {
                        IconButton(
                            onClick = onOpenSidePanel,
                            modifier = Modifier.testTag("extension_card_sidepanel_button")
                        ) {
                            Icon(Icons.Default.ViewSidebar, contentDescription = "Open Side Panel", tint = MaterialTheme.colorScheme.tertiary)
                        }
                    }
                    if (hasPopup) {
                        IconButton(
                            onClick = onOpenPopup,
                            modifier = Modifier.testTag("extension_card_popup_button")
                        ) {
                            Icon(Icons.Default.Launch, contentDescription = "Open Popup", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                    if (hasOptions) {
                        IconButton(
                            onClick = onOpenOptions,
                            modifier = Modifier.testTag("extension_card_options_button")
                        ) {
                            Icon(Icons.Default.Settings, contentDescription = "Open Settings", tint = MaterialTheme.colorScheme.secondary)
                        }
                    }
                    if (hasDevTools) {
                        IconButton(
                            onClick = onOpenDevTools,
                            modifier = Modifier.testTag("extension_card_devtools_button")
                        ) {
                            Icon(Icons.Default.Code, contentDescription = "Open DevTools Panel", tint = MaterialTheme.colorScheme.tertiary)
                        }
                    }
                    if (!hasSidePanel && !hasPopup && !hasOptions && !hasDevTools) {
                        IconButton(
                            onClick = onLaunch,
                            modifier = Modifier.testTag("extension_card_launch_button")
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = "Launch", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                IconButton(
                    onClick = onExport,
                    modifier = Modifier.testTag("extension_card_export_button")
                ) {
                    Icon(Icons.Default.Download, contentDescription = "Export ZIP", tint = MaterialTheme.colorScheme.secondary)
                }
                IconButton(
                    onClick = onShare,
                    modifier = Modifier.testTag("extension_card_share_button")
                ) {
                    Icon(Icons.Default.Share, contentDescription = "Share", tint = MaterialTheme.colorScheme.tertiary)
                }
                IconButton(
                    onClick = onUninstall,
                    modifier = Modifier.testTag("extension_card_uninstall_button")
                ) {
                    Icon(Icons.Default.Delete, contentDescription = "Uninstall", tint = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
