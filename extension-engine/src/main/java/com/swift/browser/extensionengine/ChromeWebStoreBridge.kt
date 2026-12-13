package com.swift.browser.extensionengine

import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * JavaScript interface injected into Chrome Web Store and related extension pages.
 * Enables the webpage to query extension status and trigger native installation dialogs.
 */
class ChromeWebStoreBridge(
    private val context: Context,
    private val api: ExtensionEngineApi,
    private val webView: WebView?
) {
    private val mainScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main + CoroutineExceptionHandler { _, t ->
            android.util.Log.e("ChromeWebStoreBridge", "Uncaught coroutine exception", t)
        }
    )

    @JavascriptInterface
    fun promptInstall(extensionId: String, name: String?, iconUrl: String?) {
        promptInstallWithPermissions(extensionId, name, iconUrl, null)
    }

    @JavascriptInterface
    fun promptInstallWithPermissions(
        extensionId: String,
        name: String?,
        iconUrl: String?,
        permissionsJson: String?
    ) {
        val cleanId = ExtensionWebStoreManager.extractExtensionId(extensionId) ?: extensionId.trim().lowercase()
        if (cleanId.length == 32) {
            val parsedPerms = parsePermissionsArray(permissionsJson)
            mainScope.launch {
                runCatching {
                    api.promptWebStoreInstall(
                        extensionId = cleanId,
                        name = name?.takeIf { it.isNotBlank() } ?: "Chrome Extension",
                        iconUrl = iconUrl,
                        permissions = parsedPerms
                    )
                }.onFailure { t ->
                    android.util.Log.e("ChromeWebStoreBridge", "promptInstallWithPermissions failed for $cleanId", t)
                }
            }
        }
    }

    /**
     * Kiwi Browser / Chromium chrome.webstorePrivate.beginInstallWithManifest3 bridge.
     * Enforces pre-install policy/blocklist checks and parses manifest JSON to show permissions.
     */
    @JavascriptInterface
    fun beginInstallWithManifest3(
        extensionId: String,
        manifestJson: String?,
        iconUrl: String?,
        localizedName: String?
    ): String {
        val cleanId = ExtensionWebStoreManager.extractExtensionId(extensionId) ?: extensionId.trim().lowercase()
        if (cleanId.length != 32 || !Regex("^[a-p]{32}$").matches(cleanId)) {
            return "invalid_id"
        }
        val alreadyInstalled = api.uiState.value.installedExtensions.any { it.id.equals(cleanId, ignoreCase = true) }
        if (alreadyInstalled && !ExtensionInstallPolicy.isCorrupted(context, cleanId)) {
            return "already_installed"
        }
        val decision = ExtensionInstallPolicy.evaluatePreInstallPolicy(
            context = context,
            extensionId = cleanId,
            source = ExtensionInstallPolicy.InstallSource.CHROME_WEB_STORE,
            manifestJson = manifestJson
        )
        if (!decision.allowed) {
            return decision.status.installResult.ifBlank { "blocked_by_policy" }
        }

        val perms = mutableListOf<String>()
        var manifestName: String? = null
        if (!manifestJson.isNullOrBlank()) {
            try {
                val obj = org.json.JSONObject(manifestJson)
                val rawName = obj.optString("name", "")
                if (rawName.isNotBlank() && !rawName.startsWith("__MSG_")) {
                    manifestName = rawName
                }
                obj.optJSONArray("permissions")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val p = arr.optString(i).trim()
                        if (p.isNotBlank()) perms.add(p)
                    }
                }
                obj.optJSONArray("host_permissions")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val h = arr.optString(i).trim()
                        if (h.isNotBlank()) perms.add(h)
                    }
                }
            } catch (_: Throwable) {}
        }
        val resolvedName = localizedName?.takeIf { it.isNotBlank() }
            ?: manifestName
            ?: "Chrome Extension"
        mainScope.launch {
            runCatching {
                api.promptWebStoreInstall(
                    extensionId = cleanId,
                    name = resolvedName,
                    iconUrl = iconUrl,
                    permissions = perms.distinct()
                )
            }.onFailure { t ->
                android.util.Log.e("ChromeWebStoreBridge", "beginInstallWithManifest3 failed for $cleanId", t)
            }
        }
        return ""
    }

    @JavascriptInterface
    fun completeInstall(extensionId: String): String {
        val cleanId = ExtensionWebStoreManager.extractExtensionId(extensionId) ?: extensionId.trim().lowercase()
        if (cleanId.length != 32 || !Regex("^[a-p]{32}$").matches(cleanId)) return "invalid_id"
        val decision = ExtensionInstallPolicy.evaluatePreInstallPolicy(
            context = context,
            extensionId = cleanId,
            source = ExtensionInstallPolicy.InstallSource.CHROME_WEB_STORE
        )
        if (!decision.allowed) {
            return decision.status.installResult.ifBlank { "blocked_by_policy" }
        }
        return ""
    }

    @JavascriptInterface
    fun getExtensionStatus(extensionId: String): String {
        return getExtensionStatus(extensionId, null)
    }

    @JavascriptInterface
    fun getExtensionStatus(extensionId: String, manifestJson: String?): String {
        val cleanId = ExtensionWebStoreManager.extractExtensionId(extensionId) ?: extensionId.trim().lowercase()
        val ext = api.uiState.value.installedExtensions.find { it.id.equals(cleanId, ignoreCase = true) }
        val baseStatus = ExtensionInstallPolicy.getWebStoreStatus(context, cleanId, ext)
        if (baseStatus == ExtensionInstallPolicy.WebStoreStatus.INSTALLABLE && !manifestJson.isNullOrBlank()) {
            val manifestPolicy = ExtensionInstallPolicy.evaluatePreInstallPolicy(
                context = context,
                extensionId = cleanId,
                source = ExtensionInstallPolicy.InstallSource.CHROME_WEB_STORE,
                manifestJson = manifestJson
            )
            if (!manifestPolicy.allowed) {
                return manifestPolicy.status.wireValue
            }
        }
        return baseStatus.wireValue
    }

    @JavascriptInterface
    fun isInstalled(extensionId: String): Boolean {
        val cleanId = ExtensionWebStoreManager.extractExtensionId(extensionId) ?: extensionId.trim().lowercase()
        return api.uiState.value.installedExtensions.any { it.id.equals(cleanId, ignoreCase = true) }
    }

    @JavascriptInterface
    fun setExtensionEnabled(extensionId: String, enabled: Boolean): Boolean {
        val cleanId = ExtensionWebStoreManager.extractExtensionId(extensionId) ?: extensionId.trim().lowercase()
        if (cleanId.isBlank()) return false
        mainScope.launch {
            runCatching { api.setEnabled(cleanId, enabled) }
                .onFailure { t -> android.util.Log.e("ChromeWebStoreBridge", "setExtensionEnabled failed for $cleanId", t) }
        }
        return true
    }

    @JavascriptInterface
    fun uninstallExtension(extensionId: String): Boolean {
        val cleanId = ExtensionWebStoreManager.extractExtensionId(extensionId) ?: extensionId.trim().lowercase()
        if (cleanId.isBlank()) return false
        mainScope.launch {
            runCatching { api.uninstallExtension(cleanId) }
                .onFailure { t -> android.util.Log.e("ChromeWebStoreBridge", "uninstallExtension failed for $cleanId", t) }
        }
        return true
    }

    @JavascriptInterface
    fun getInstalledExtensionsJson(): String {
        val array = org.json.JSONArray()
        api.uiState.value.installedExtensions.forEach { ext ->
            val obj = org.json.JSONObject().apply {
                put("id", ext.id)
                put("name", ext.name)
                put("version", ext.version)
                put("enabled", ext.isEnabled)
            }
            array.put(obj)
        }
        return array.toString()
    }

    private fun parsePermissionsArray(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val arr = org.json.JSONArray(json)
            val list = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val item = arr.optString(i).trim()
                if (item.isNotBlank()) list.add(item)
            }
            list.distinct()
        } catch (_: Throwable) {
            emptyList()
        }
    }
}
