package com.swift.browser.extensionengine

import android.content.Context
import android.util.Log

/**
 * Owns backend selection only; lifecycle policy stays in Mv3ServiceWorkerLifecycleCoordinator.
 *
 * Architecture:
 * - MV3 Service Workers run exclusively on the isolated `:v8worker` Native V8 runtime.
 * - MV2 background/event pages and all DOM extension UI surfaces (Popup, Side Panel, Options,
 *   Extension Pages, Content Scripts, DevTools) are owned by BackgroundScriptManager / WebView.
 */
class ServiceWorkerBackendSelector(
    private val context: Context,
    val v8Backend: V8ServiceWorkerBackend
) {
    companion object {
        private const val TAG = "ServiceWorkerBackendSelector"
    }

    fun selectBackendForExtension(parsedExtension: ParsedExtension): ServiceWorkerExecutionBackend {
        require(parsedExtension.manifestVersion >= 3) {
            "selectBackendForExtension() is MV3-only; MV2 must use BackgroundScriptManager"
        }

        val isModuleWorker = parsedExtension.backgroundSpec.type.equals("module", ignoreCase = true)
        val mode = if (isModuleWorker) "Native V8 (ES Module)" else "Native V8"
        Log.i(TAG, "Extension ${parsedExtension.id} is MV3; selecting $mode service-worker backend")
        return v8Backend
    }

    fun selectLegacyBackendForMv2(parsedExtension: ParsedExtension): ServiceWorkerExecutionBackend {
        require(parsedExtension.manifestVersion < 3) {
            "selectLegacyBackendForMv2() is MV2-only"
        }
        throw IllegalStateException("MV2 background pages are owned by BackgroundScriptManager, not ServiceWorkerBackendSelector")
    }
}
