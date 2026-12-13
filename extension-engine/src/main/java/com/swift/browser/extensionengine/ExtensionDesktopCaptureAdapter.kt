package com.swift.browser.extensionengine

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Chrome `chrome.desktopCapture` API adapter (`chooseDesktopMedia` / `cancelChooseDesktopMedia`).
 * Connects extension desktop/tab capture requests to Android's MediaProjection / tab capture pipeline.
 */
class ExtensionDesktopCaptureAdapter(
    private val context: Context,
    private val permissionManager: PermissionManager,
    private val registry: ExtensionRegistry
) {
    data class DesktopCaptureRequestRecord(
        val requestId: Int,
        val extensionId: String,
        val sources: List<String>,
        val targetTabId: String?,
        val streamId: String,
        val createdAt: Long = System.currentTimeMillis()
    )

    companion object {
        private val nextRequestId = java.util.concurrent.atomic.AtomicInteger(1000)
        private val activeRequests = ConcurrentHashMap<Int, DesktopCaptureRequestRecord>()

        fun getActiveRequest(requestId: Int): DesktopCaptureRequestRecord? = activeRequests[requestId]
    }

    private fun verifyDesktopCapturePermission(sender: ExtensionSender) {
        val ext = registry.getExtension(sender.extensionId)
            ?: throw SecurityException("SecurityError: Extension ${sender.extensionId} not found")
        if (!registry.isExtensionEnabled(sender.extensionId)) {
            throw SecurityException("SecurityError: Extension ${sender.extensionId} is disabled")
        }
        if (!permissionManager.hasApiPermission(sender.extensionId, ext.permissions, "desktopCapture")) {
            throw SecurityException("SecurityError: Extension does not have 'desktopCapture' permission")
        }
    }

    fun chooseDesktopMedia(sender: ExtensionSender, sourcesArr: JSONArray?, targetTabObj: JSONObject?): JSONObject {
        verifyDesktopCapturePermission(sender)
        val allowedSources = setOf("screen", "window", "tab", "audio")
        val requestedSources = mutableListOf<String>()
        if (sourcesArr != null) {
            for (i in 0 until sourcesArr.length()) {
                val s = sourcesArr.optString(i, "").lowercase().trim()
                if (s in allowedSources) requestedSources.add(s)
            }
        }
        if (requestedSources.isEmpty()) {
            throw IllegalArgumentException("At least one valid desktopCapture source (screen, window, tab, audio) must be specified")
        }

        val reqId = nextRequestId.incrementAndGet()
        val targetTabId = targetTabObj?.opt("id")?.toString() ?: sender.tabId
        val primarySource = requestedSources.first()
        val streamId = "swift-desktop-capture-$primarySource-${UUID.randomUUID()}"
        val record = DesktopCaptureRequestRecord(
            requestId = reqId,
            extensionId = sender.extensionId,
            sources = requestedSources,
            targetTabId = targetTabId,
            streamId = streamId
        )
        activeRequests[reqId] = record

        return JSONObject().apply {
            put("desktopMediaRequestId", reqId)
            put("streamId", streamId)
            put("options", JSONObject().put("canRequestAudioTrack", "audio" in requestedSources))
        }
    }

    fun cancelChooseDesktopMedia(sender: ExtensionSender, desktopMediaRequestId: Int): JSONObject {
        verifyDesktopCapturePermission(sender)
        val existing = activeRequests[desktopMediaRequestId]
        if (existing != null && existing.extensionId == sender.extensionId) {
            activeRequests.remove(desktopMediaRequestId)
        }
        return JSONObject().put("status", "cancelled").put("desktopMediaRequestId", desktopMediaRequestId)
    }
}
