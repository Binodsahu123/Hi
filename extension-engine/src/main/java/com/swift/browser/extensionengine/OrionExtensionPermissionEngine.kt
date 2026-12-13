package com.swift.browser.extensionengine

import android.content.Context
import android.Manifest
import com.swift.browser.permissionengine.AndroidRuntimePermissionManager

data class ExtensionPermissionInfo(
    val name: String,
    val description: String,
    val riskLevel: String, // "Low", "Medium", "High"
    val requiredAndroidPermission: String? = null
)

interface ExtensionPermissionPromptHandler {
    fun showPrompt(extId: String, extName: String, permission: String, onResult: (String) -> Unit)
}

object SwiftExtensionPermissionEngine {
    var promptHandler: ExtensionPermissionPromptHandler? = null
    
    val permissionsCatalog = mapOf(
        "tabs" to ExtensionPermissionInfo("Tabs Access", "Read your browsing activity and manage browser tabs, URLs, and titles.", "Medium"),
        "activeTab" to ExtensionPermissionInfo("Active Tab", "Access the currently active tab when you interact with the extension.", "Low"),
        "storage" to ExtensionPermissionInfo("Extension Storage", "Store settings and extension data locally in an isolated sandbox.", "Low"),
        "unlimitedStorage" to ExtensionPermissionInfo("Unlimited Storage", "Store unlimited amounts of extension data locally.", "Low"),
        "downloads" to ExtensionPermissionInfo("Downloads Manager", "Manage your downloads and initiate or cancel file downloads.", "Medium"),
        "downloads.open" to ExtensionPermissionInfo("Open Downloaded Files", "Open downloaded files using system applications.", "High"),
        "notifications" to ExtensionPermissionInfo("Notifications", "Display desktop and system notifications.", "Low"),
        "clipboard" to ExtensionPermissionInfo("Clipboard Access", "Read and modify data you copy and paste.", "Medium"),
        "clipboardRead" to ExtensionPermissionInfo("Read Clipboard", "Read data you copy and paste from the system clipboard.", "High"),
        "clipboardWrite" to ExtensionPermissionInfo("Modify Clipboard", "Modify data you copy and paste to the system clipboard.", "Medium"),
        "microphone" to ExtensionPermissionInfo("Microphone Access", "Record audio from your device microphone.", "High", Manifest.permission.RECORD_AUDIO),
        "audioCapture" to ExtensionPermissionInfo("Audio Capture", "Capture audio input from your microphone.", "High", Manifest.permission.RECORD_AUDIO),
        "camera" to ExtensionPermissionInfo("Camera Access", "Capture photos and video from your device camera.", "High", Manifest.permission.CAMERA),
        "videoCapture" to ExtensionPermissionInfo("Video Capture", "Capture video from your camera.", "High", Manifest.permission.CAMERA),
        "location" to ExtensionPermissionInfo("Physical Location", "Detect your physical location using GPS/network.", "High", Manifest.permission.ACCESS_FINE_LOCATION),
        "geolocation" to ExtensionPermissionInfo("Geolocation Access", "Detect your physical location.", "High", Manifest.permission.ACCESS_FINE_LOCATION),
        "scripting" to ExtensionPermissionInfo("Scripting Engine", "Inject and execute JavaScript and CSS on websites you visit.", "High"),
        "userScripts" to ExtensionPermissionInfo("User Scripts Engine", "Run custom user scripts on websites.", "High"),
        "runtime" to ExtensionPermissionInfo("Runtime Context", "Communicate with background workers and extension pages.", "Low"),
        "background" to ExtensionPermissionInfo("Background Service", "Run background tasks and service workers.", "Medium"),
        "cookies" to ExtensionPermissionInfo("Cookies & Site Data", "Read and change cookies and authentication tokens on websites.", "High"),
        "webRequest" to ExtensionPermissionInfo("Network Request Inspector", "Observe and analyze network traffic from visited websites.", "High"),
        "webRequestBlocking" to ExtensionPermissionInfo("Network Request Blocker", "Block or modify network requests in real time.", "High"),
        "declarativeNetRequest" to ExtensionPermissionInfo("Declarative Content Blocker", "Block or modify network requests using declarative rulesets.", "Medium"),
        "declarativeNetRequestWithHostAccess" to ExtensionPermissionInfo("Host-Scoped Content Blocker", "Block or redirect network requests on permitted hosts.", "Medium"),
        "declarativeNetRequestFeedback" to ExtensionPermissionInfo("Rule Match Diagnostics", "Inspect matched declarative network blocking rules.", "Medium"),
        "webNavigation" to ExtensionPermissionInfo("Navigation Monitor", "Observe page navigation events and frame transitions.", "Medium"),
        "bookmarks" to ExtensionPermissionInfo("Bookmarks Manager", "Read and change your saved bookmarks.", "Medium"),
        "history" to ExtensionPermissionInfo("Browsing History", "Read and change your browsing history on all signed-in devices.", "High"),
        "topSites" to ExtensionPermissionInfo("Top Visited Websites", "Read a list of your most frequently visited websites.", "Medium"),
        "browsingData" to ExtensionPermissionInfo("Clear Browsing Data", "Clear browsing history, cache, cookies, and site data.", "High"),
        "sessions" to ExtensionPermissionInfo("Recently Closed Tabs", "View and restore recently closed tabs and sessions.", "Medium"),
        "tabGroups" to ExtensionPermissionInfo("Tab Groups", "Organize and manage browser tab groups.", "Low"),
        "contextMenus" to ExtensionPermissionInfo("Context Menus", "Add custom items to the browser long-press/context menu.", "Low"),
        "sidePanel" to ExtensionPermissionInfo("Side Panel UI", "Display an extension companion panel alongside web pages.", "Low"),
        "offscreen" to ExtensionPermissionInfo("Offscreen Document", "Create hidden offscreen documents for DOM/audio processing.", "Low"),
        "alarms" to ExtensionPermissionInfo("Scheduled Alarms", "Schedule periodic background wakeups and timers.", "Low"),
        "management" to ExtensionPermissionInfo("Extension Management", "Manage your installed apps and extensions.", "High"),
        "identity" to ExtensionPermissionInfo("Identity & OAuth", "Know your email address and authenticate via OAuth tokens.", "High"),
        "privacy" to ExtensionPermissionInfo("Privacy Settings", "Change your privacy-related browser settings.", "High"),
        "contentSettings" to ExtensionPermissionInfo("Site Content Settings", "Change settings that control websites' access to cookies, JS, and plugins.", "High"),
        "proxy" to ExtensionPermissionInfo("Proxy Configuration", "Read and change your browser's network proxy settings.", "High"),
        "tts" to ExtensionPermissionInfo("Text-to-Speech", "Speak text aloud using the system speech synthesizer.", "Low"),
        "idle" to ExtensionPermissionInfo("Idle Detection", "Detect when your device is active, idle, or locked.", "Low"),
        "power" to ExtensionPermissionInfo("Power Management", "Keep the screen or system awake during tasks.", "Low"),
        "search" to ExtensionPermissionInfo("Search Engine Query", "Perform searches using your default search provider.", "Low"),
        "debugger" to ExtensionPermissionInfo("DevTools Debugger", "Access the page debugger backend and inspect all tabs.", "High"),
        "desktopCapture" to ExtensionPermissionInfo("Screen Capture", "Capture content of your screen or browser window.", "High"),
        "file_access" to ExtensionPermissionInfo("File System Access", "Read or manage local workspace files.", "High"),
        "host_permissions" to ExtensionPermissionInfo("Website Hosts Control", "Read and change your data on permitted websites.", "High")
    )

    private val lowercaseCatalog: Map<String, ExtensionPermissionInfo> by lazy {
        permissionsCatalog.entries.associate { (k, v) -> k.lowercase() to v }
    }

    fun getCatalogInfo(permission: String): ExtensionPermissionInfo? {
        val clean = permission.trim()
        return permissionsCatalog[clean] ?: lowercaseCatalog[clean.lowercase()]
    }

    private fun repository(context: Context) =
        com.swift.browser.permissionengine.PermissionEngineProvider.get(context)
            .getExtensionPermissionRepository()

    // Compatibility facade. Persisted extension decisions are owned by the canonical
    // permission-engine repository; this class no longer maintains a second SharedPreferences store.
    fun getPermissionDecision(context: Context, extId: String, permission: String): String =
        repository(context).getApiDecision(extId, permission, false)

    fun setPermissionDecision(context: Context, extId: String, permission: String, decision: String) {
        repository(context).setApiDecision(extId, permission, decision, false)
    }

    fun resetExtensionPermissions(context: Context, extId: String) {
        repository(context).removeAllForExtension(extId)
    }

    // Host decision compatibility facade backed by the canonical repository.
    fun getHostDecision(context: Context, extId: String, hostPattern: String): String =
        repository(context).getHostDecision(extId, hostPattern, false)

    fun setHostDecision(context: Context, extId: String, hostPattern: String, decision: String) {
        repository(context).setHostDecision(extId, hostPattern, decision, false)
    }

    // Reset permissions for extension
    // Compatibility checks are delegated to the canonical permission repository.
    fun isPermissionGranted(context: Context, extId: String, permission: String): Boolean {
        val decision = getPermissionDecision(context, extId, permission)
        if (decision == "BLOCK" || decision == "DEFAULT") return false
        val info = permissionsCatalog[permission]
        return info?.requiredAndroidPermission?.let {
            AndroidRuntimePermissionManager.hasPermission(context, it)
        } ?: true
    }

    fun isHostPermissionGranted(context: Context, extId: String, url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return repository(context).hasHostPermission(extId, url, false)
    }

    fun matchesPattern(pattern: String, url: String): Boolean {
        val p = pattern.trim()
        if (p == "<all_urls>" || p == "*://*/*" || p == "*://*" || p == "*" || p == "http://*/*" || p == "https://*/*") {
            return true
        }
        return try {
            val glob = p
            var cleanGlob = glob
            val schemeRegex = when {
                cleanGlob.startsWith("*://") -> {
                    cleanGlob = cleanGlob.substring(4)
                    "https?://"
                }
                cleanGlob.startsWith("http://") -> {
                    cleanGlob = cleanGlob.substring(7)
                    "http://"
                }
                cleanGlob.startsWith("https://") -> {
                    cleanGlob = cleanGlob.substring(8)
                    "https://"
                }
                else -> "https?://"
            }
            val parts = cleanGlob.split("/", limit = 2)
            var host = parts[0]
            val path = if (parts.size > 1) parts[1] else "*"
            
            val escapedHost = if (host.startsWith("*.")) {
                val domain = host.substring(2).replace(".", "\\.")
                "(.*\\.)?$domain"
            } else {
                host.replace(".", "\\.").replace("*", ".*")
            }
            val escapedPath = path.replace(".", "\\.").replace("*", ".*").replace("?", "\\?")
            val fullRegex = "^$schemeRegex$escapedHost/$escapedPath$"
            val compiled = java.util.regex.Pattern.compile(fullRegex, java.util.regex.Pattern.CASE_INSENSITIVE)
            compiled.matcher(url).matches()
        } catch (e: Exception) {
            false
        }
    }
}
