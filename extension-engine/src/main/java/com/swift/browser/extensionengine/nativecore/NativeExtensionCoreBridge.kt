package com.swift.browser.extensionengine.nativecore

import android.util.Log
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Browser-engine native bridge hosting Kiwi/Chromium-style C/C++17 subsystems
 * (`libswift_extension_core.so`: CRX streaming parser, URLPattern matcher,
 * ScriptInjectionEngine, DNR matcher, and ExtensionService lifecycle state).
 */
object NativeExtensionCoreBridge {
    private const val TAG = "NativeExtensionCoreBridge"
    private const val LIB = "swift_extension_core"
    private val loadAttempted = AtomicBoolean(false)
    @Volatile private var loaded = false

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        if (loadAttempted.compareAndSet(false, true)) {
            loaded = try {
                System.loadLibrary(LIB)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "Native extension core unavailable; retaining Kotlin/WebView provider", t)
                false
            }
        }
        return loaded
    }

    fun worldName(extensionId: String): String? =
        if (!ensureLoaded()) null else runCatching { nativeGetWorldName(extensionId) }.getOrNull()

    fun validateMainWorldScript(code: String): Boolean {
        val trimmed = code.trimStart()
        if (trimmed.isEmpty()) return false
        if (!ensureLoaded()) return !trimmed.startsWith("javascript:", ignoreCase = true)
        return runCatching { nativeValidateMainWorldScript(code) }.getOrDefault(false)
    }

    fun registerExtensionLifecycle(
        extensionId: String,
        manifestVersion: Int,
        hasServiceWorker: Boolean,
        enabled: Boolean
    ): Int {
        if (extensionId.isBlank() || !ensureLoaded()) return 0
        return runCatching {
            nativeRegisterExtensionLifecycle(extensionId, manifestVersion, hasServiceWorker, enabled)
        }.getOrDefault(0)
    }

    fun disableExtensionImmediately(extensionId: String): Boolean {
        if (extensionId.isBlank() || !ensureLoaded()) return false
        return runCatching { nativeDisableExtensionImmediately(extensionId) }.getOrDefault(false)
    }

    fun removeExtensionImmediately(extensionId: String): Boolean {
        if (extensionId.isBlank() || !ensureLoaded()) return false
        return runCatching { nativeRemoveExtensionImmediately(extensionId) }.getOrDefault(false)
    }

    fun matchesUrlPattern(pattern: String, url: String): Boolean? {
        if (pattern.isBlank() || url.isBlank() || !ensureLoaded()) return null
        return runCatching { nativeMatchesUrlPattern(pattern, url) }.getOrNull()
    }

    fun inspectPackageFile(filePath: String): JSONObject? {
        if (filePath.isBlank() || !ensureLoaded()) return null
        return runCatching { JSONObject(nativeInspectPackageFile(filePath)) }.getOrNull()
    }

    fun registerScriptRule(
        extensionId: String,
        scriptId: String,
        runAt: String,
        world: String,
        allFrames: Boolean,
        matchAboutBlank: Boolean,
        cssOnly: Boolean,
        matches: List<String>,
        excludeMatches: List<String>,
        includeGlobs: List<String>,
        excludeGlobs: List<String>
    ) {
        if (extensionId.isBlank() || scriptId.isBlank() || !ensureLoaded()) return
        runCatching {
            nativeRegisterScriptRule(
                extId = extensionId,
                scriptId = scriptId,
                runAt = runAt,
                world = world,
                allFrames = allFrames,
                matchAboutBlank = matchAboutBlank,
                cssOnly = cssOnly,
                matchesJoined = matches.joinToString("\n"),
                excludeMatchesJoined = excludeMatches.joinToString("\n"),
                includeGlobsJoined = includeGlobs.joinToString("\n"),
                excludeGlobsJoined = excludeGlobs.joinToString("\n")
            )
        }
    }

    fun matchScripts(
        url: String,
        runAt: String,
        isMainFrame: Boolean,
        frameWidthPx: Int = -1,
        frameHeightPx: Int = -1
    ): List<String>? {
        if (url.isBlank() || !ensureLoaded()) return null
        return runCatching {
            nativeMatchScripts(url, runAt, isMainFrame, frameWidthPx, frameHeightPx)
                .split('\n')
                .filter { it.isNotBlank() }
        }.getOrNull()
    }

    fun getCoreStatusJson(): String {
        if (!ensureLoaded()) return "{}"
        return runCatching { nativeGetCoreStatusJson() }.getOrDefault("{}")
    }

    private external fun nativeGetWorldName(extensionId: String): String
    private external fun nativeValidateMainWorldScript(code: String): Boolean
    private external fun nativeRegisterExtensionLifecycle(
        extId: String,
        manifestVersion: Int,
        hasServiceWorker: Boolean,
        enabled: Boolean
    ): Int
    private external fun nativeDisableExtensionImmediately(extId: String): Boolean
    private external fun nativeRemoveExtensionImmediately(extId: String): Boolean
    private external fun nativeMatchesUrlPattern(pattern: String, url: String): Boolean
    private external fun nativeInspectPackageFile(filePath: String): String
    private external fun nativeRegisterScriptRule(
        extId: String,
        scriptId: String,
        runAt: String,
        world: String,
        allFrames: Boolean,
        matchAboutBlank: Boolean,
        cssOnly: Boolean,
        matchesJoined: String,
        excludeMatchesJoined: String,
        includeGlobsJoined: String,
        excludeGlobsJoined: String
    )
    private external fun nativeMatchScripts(
        url: String,
        runAt: String,
        isMainFrame: Boolean,
        frameWidthPx: Int,
        frameHeightPx: Int
    ): String
    private external fun nativeGetCoreStatusJson(): String
}
