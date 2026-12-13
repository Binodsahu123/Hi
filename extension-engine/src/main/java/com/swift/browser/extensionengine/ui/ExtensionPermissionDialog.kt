package com.swift.browser.extensionengine.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.swift.browser.extensionengine.ExtensionEngineApi
import com.swift.browser.extensionengine.PendingExtensionPermissionRequest

@Composable
fun ExtensionPermissionDialog(
    show: Boolean,
    request: PendingExtensionPermissionRequest?,
    api: ExtensionEngineApi? = null,
    onDismiss: () -> Unit
) {
    if (!show || request == null) return

    val permInfo = api?.getPermissionInfo(request.permission)
    val permTitle = permInfo?.name ?: request.permission
    val permDesc = permInfo?.description ?: "Extension requested access to '${request.permission}'."
    val riskLevel = permInfo?.riskLevel ?: "Medium"

    val (riskColor, riskBgColor) = when (riskLevel) {
        "High" -> Color(0xFFD32F2F) to Color(0xFFFFEBEE)
        "Medium" -> Color(0xFFED6C02) to Color(0xFFFFF4E5)
        else -> Color(0xFF2E7D32) to Color(0xFFE8F5E9)
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            tonalElevation = 10.dp,
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .wrapContentHeight()
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                // Extension header
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = ExtensionIconMapper.getIconForExtension(request.extId, request.extName),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            text = request.extName,
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp
                        )
                        Text(
                            text = "Permission Request",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Permission detail box
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = permTitle,
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp
                            )
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = riskBgColor
                            ) {
                                Text(
                                    text = "$riskLevel Risk",
                                    color = riskColor,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = permDesc,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))

                // Actions
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { android.os.Handler(android.os.Looper.getMainLooper()).post {
                            request.onResult("ALLOW_ALWAYS")
                        } },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Allow Always")
                    }

                    OutlinedButton(
                        onClick = { android.os.Handler(android.os.Looper.getMainLooper()).post {
                            request.onResult("ALLOW_ONCE")
                        } },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Allow This Session Only")
                    }

                    TextButton(
                        onClick = { android.os.Handler(android.os.Looper.getMainLooper()).post {
                            request.onResult("BLOCK")
                        } },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) {
                        Text("Block Permission")
                    }
                }
            }
        }
    }
}

@Composable
fun RuntimeExtensionPermissionPromptDialog(
    api: ExtensionEngineApi? = null
) {
    val activeExtPromptState by com.swift.browser.permissionengine.PermissionDialogEngine.activeExtensionPrompt.collectAsState()
    val activeExtPrompt = activeExtPromptState ?: return

    Dialog(
        onDismissRequest = {
            activeExtPrompt.onResponse(false)
        }
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            tonalElevation = 10.dp,
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .wrapContentHeight()
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = ExtensionIconMapper.getIconForExtension(
                            activeExtPrompt.extensionId,
                            activeExtPrompt.extensionName
                        ),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            text = activeExtPrompt.extensionName.ifBlank { activeExtPrompt.extensionId },
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp
                        )
                        Text(
                            text = "requests additional permissions",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = "It wants to:",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )

                Spacer(modifier = Modifier.height(8.dp))

                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    activeExtPrompt.permissions.forEach { perm ->
                        val info = com.swift.browser.extensionengine.SwiftExtensionPermissionEngine.getCatalogInfo(perm)
                            ?: api?.getPermissionInfo(perm)
                        val title = info?.name ?: perm
                        val desc = info?.description ?: "Access browser capability '$perm'."
                        val risk = info?.riskLevel ?: "Medium"
                        val (riskColor, riskBg) = when (risk) {
                            "High" -> Color(0xFFD32F2F) to Color(0xFFFFEBEE)
                            "Medium" -> Color(0xFFED6C02) to Color(0xFFFFF4E5)
                            else -> Color(0xFF2E7D32) to Color(0xFFE8F5E9)
                        }

                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                            ),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = title,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 14.sp
                                    )
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = riskBg
                                    ) {
                                        Text(
                                            text = "$risk Risk",
                                            color = riskColor,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = desc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    activeExtPrompt.origins.forEach { origin ->
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                            ),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(
                                    text = "Site Access: $origin",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = if (origin == "<all_urls>" || origin == "*://*/*") {
                                        "Read and change your data on all websites."
                                    } else {
                                        "Read and change your data on sites matching $origin."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = { activeExtPrompt.onResponse(false) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Deny")
                    }
                    Button(
                        onClick = { activeExtPrompt.onResponse(true) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Allow")
                    }
                }
            }
        }
    }
}

