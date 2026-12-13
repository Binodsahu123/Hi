package com.swift.browser.extensionengine

import android.content.Context

class ExtensionRuntime(
    val parsedExtension: ParsedExtension,
    private val context: Context,
    private val backgroundScriptManager: BackgroundScriptManager,
    private val contentScriptManager: ContentScriptManager,
    private val popupManager: PopupManager,
    private val bootstrapScript: String
) {
    var isActive: Boolean = false
        private set

    fun start() {
        if (isActive) return
        isActive = true
        // MV2 is the only runtime owned by BackgroundScriptManager. MV3 extensions without
        // a service worker (popup-only, content-script-only, DNR-only) must never enter
        // BackgroundScriptManager or it throws IllegalArgumentException.
        if (parsedExtension.manifestVersion != 2) return
        backgroundScriptManager.registerExtension(parsedExtension)
        backgroundScriptManager.startBackgroundWorker(parsedExtension, bootstrapScript)
    }

    fun stop() {
        if (!isActive) return
        isActive = false
        if (parsedExtension.manifestVersion != 2) return
        backgroundScriptManager.stopBackgroundWorker(parsedExtension.id)
        backgroundScriptManager.unregisterExtension(parsedExtension.id)
    }

    fun matchAndInjectContentScripts(evaluator: ScriptEvaluator, url: String, runAt: String = "document_idle") {
        if (!isActive) return
        contentScriptManager.matchAndInject(
            evaluator = evaluator,
            url = url,
            parsedExtensions = listOf(parsedExtension),
            runAtFilter = runAt,
            bootstrapScriptProvider = { bootstrapScript }
        )
    }

    fun getActionPopupUrl(): String? {
        return popupManager.getPopupUrl(context, parsedExtension.id, parsedExtension.actionPopup)
    }
}
