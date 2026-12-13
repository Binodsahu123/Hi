package com.swift.browser.adblockrustengine.nativebridge

import android.util.Log

/**
 * Low-level JNI bridge directly interfacing with Brave's open-source `adblock-rust`
 * engine compiled to native `libadblock_rust_jni.so`.
 *
 * All read queries acquire a shared Rust `RwLock` read lock, enabling concurrent evaluation
 * across Android WebView network IO threads. Hot reloads atomically acquire a write lock.
 */
object BraveAdBlockNativeBridge {
    private const val TAG = "BraveAdBlockJNI"

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    var loadError: String? = null
        private set

    init {
        try {
            System.loadLibrary("adblock_rust_jni")
            isLoaded = true
            Log.i(TAG, "Loaded native Brave adblock-rust engine: ${safeGetVersion()}")
        } catch (t: Throwable) {
            isLoaded = false
            loadError = "${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "Failed to load libadblock_rust_jni.so", t)
        }
    }

    fun safeGetVersion(): String = if (isLoaded) {
        runCatching { nativeGetEngineVersion() }.getOrDefault("brave-adblock-rust (unknown)")
    } else {
        "unavailable ($loadError)"
    }

    external fun nativeGetEngineVersion(): String

    external fun nativeCreateEngineFromLists(
        lists: Array<String>,
        resourcesJson: String?,
        optimize: Boolean
    ): Long

    external fun nativeCreateEngineFromDat(
        datBytes: ByteArray,
        resourcesJson: String?
    ): Long

    external fun nativeHotSwapFromLists(
        handle: Long,
        lists: Array<String>,
        customRules: String?,
        resourcesJson: String?,
        optimize: Boolean
    ): Boolean

    external fun nativeHotSwapFromDatAndCustomRules(
        handle: Long,
        datBytes: ByteArray,
        resourcesJson: String?
    ): Boolean

    external fun nativeSerializeEngine(handle: Long): ByteArray?

    external fun nativeLoadPopupDat(
        handle: Long,
        popupDatBytes: ByteArray
    ): Boolean

    external fun nativeSerializePopupEngine(handle: Long): ByteArray?

    external fun nativeCheckPopupRequest(
        handle: Long,
        url: String,
        sourceUrl: String,
        isPopupWindow: Boolean
    ): String?

    external fun nativeGetCspDirectives(
        handle: Long,
        url: String,
        sourceUrl: String,
        requestType: String
    ): String?

    external fun nativeUseResourcesJson(
        handle: Long,
        resourcesJson: String
    ): Boolean

    /**
     * Evaluates a network request against Brave's engine.
     * Returns null immediately if allowed with no redirect or URL rewrite (zero-alloc fast path).
     * Otherwise returns a 6-element String array:
     * [0] shouldBlock ("1"/"0")
     * [1] important ("1"/"0")
     * [2] redirectDataUri (or "")
     * [3] rewrittenUrl (or "")
     * [4] matchedFilterRule (or "")
     * [5] exceptionRule (or "")
     */
    external fun nativeCheckNetworkRequest(
        handle: Long,
        url: String,
        sourceUrl: String,
        requestType: String,
        method: String
    ): Array<String>?

    /**
     * Queries hostname-specific cosmetic CSS rules, scriptlets, and procedural actions.
     * Returns a 6-element String array:
     * [0] hideSelectors newline-separated
     * [1] injectedScript (ready-to-execute JS)
     * [2] generichide ("1"/"0")
     * [3] proceduralActionsJson (JSON array string or "")
     * [4] exceptions newline-separated
     * [5] scriptletCallsJson (JSON array of [name, ...args] for CSP-free dispatch)
     */
    external fun nativeGetUrlCosmeticResources(
        handle: Long,
        url: String
    ): Array<String>?

    /**
     * Queries generic hide selectors matching observed DOM classes and IDs.
     * Returns newline-separated CSS selectors or null when no selectors match.
     */
    external fun nativeHiddenClassIdSelectors(
        handle: Long,
        classes: Array<String>,
        ids: Array<String>,
        exceptionsJoined: String
    ): String?

    external fun nativeDestroyEngine(handle: Long)
}
