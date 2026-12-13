package com.swift.browser.extensionengine

import android.content.Context
import com.swift.browser.developertoolsengine.DevToolsExtensionPanelDescriptor
import com.swift.browser.developertoolsengine.DevToolsExtensionPanelRegistry
import com.swift.browser.tabengine.api.TabEngineApi
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Chrome `chrome.devtools.*` API adapter (`devtools.panels.create`, `devtools.inspectedWindow.eval`,
 * `devtools.inspectedWindow.reload`, `devtools.network.getHAR`).
 * Publishes registered extension DevTools panels to `DevToolsExtensionPanelRegistry` in
 * `:developer-tools-engine` so `DeveloperToolsPanel` renders them directly in the DevTools UI bar.
 */
class ExtensionDevToolsAdapter(
    private val context: Context,
    private val registry: ExtensionRegistry,
    private val tabEngine: TabEngineApi
) {
    private fun verifyExtensionEnabled(sender: ExtensionSender): ParsedExtension {
        val ext = registry.getExtension(sender.extensionId)
            ?: throw SecurityException("SecurityError: Extension ${sender.extensionId} not found")
        if (!registry.isExtensionEnabled(sender.extensionId)) {
            throw SecurityException("SecurityError: Extension ${sender.extensionId} is disabled")
        }
        return ext
    }

    fun createPanel(sender: ExtensionSender, title: String, iconPath: String, pagePath: String): JSONObject {
        val ext = verifyExtensionEnabled(sender)
        if (title.isBlank() || pagePath.isBlank()) {
            throw IllegalArgumentException("devtools.panels.create requires non-empty title and pagePath")
        }
        val cleanPage = pagePath.trim().removePrefix("/").removePrefix("./")
        val panelId = "${ext.id}_${cleanPage.replace(Regex("[^A-Za-z0-9_]"), "_")}"
        val fullUrl = "chrome-extension://${ext.id}/$cleanPage"
        val cleanIcon = iconPath.trim().removePrefix("/").removePrefix("./")

        DevToolsExtensionPanelRegistry.registerPanel(
            DevToolsExtensionPanelDescriptor(
                panelId = panelId,
                extensionId = ext.id,
                extensionName = ext.name,
                title = title.trim(),
                iconPath = cleanIcon,
                pagePath = cleanPage,
                pageUrl = fullUrl
            )
        )

        return JSONObject().apply {
            put("panelId", panelId)
            put("extensionId", ext.id)
            put("title", title.trim())
            put("iconPath", cleanIcon)
            put("pagePath", cleanPage)
            put("url", fullUrl)
        }
    }

    suspend fun evalInInspectedWindow(sender: ExtensionSender, expression: String, options: JSONObject?): JSONArray {
        verifyExtensionEnabled(sender)
        if (expression.isBlank()) {
            return JSONArray().put(JSONObject.NULL).put(JSONObject().put("isException", false))
        }
        val targetTab = sender.tabId?.let { tabEngine.getTab(TabIdMapper.getUuidFromString(it)) }
            ?: tabEngine.getActiveTab()
            ?: return JSONArray().put(JSONObject.NULL).put(
                JSONObject().put("isError", true).put("code", "E_NO_INSPECTED_TAB").put("description", "No active inspected tab")
            )
        val webView = tabEngine.getWebView(targetTab.id)
            ?: return JSONArray().put(JSONObject.NULL).put(
                JSONObject().put("isError", true).put("code", "E_NO_WEBVIEW").put("description", "Inspected WebView unavailable")
            )

        val wrappedJs = """
            (function() {
                try {
                    const value = (0, eval)(${JSONObject.quote(expression)});
                    return JSON.stringify({ ok: true, value: value === undefined ? null : value });
                } catch (e) {
                    return JSON.stringify({
                        ok: false,
                        isException: true,
                        value: e && (e.stack || e.message) ? String(e.stack || e.message) : String(e)
                    });
                }
            })();
        """.trimIndent()

        return suspendCancellableCoroutine { continuation ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try {
                    webView.evaluateJavascript(wrappedJs) { raw ->
                        if (!continuation.isActive) return@evaluateJavascript
                        val unquoted = raw?.trim()?.let {
                            if (it.startsWith("\"") && it.endsWith("\"")) {
                                runCatching { JSONArray("[$it]").getString(0) }.getOrNull() ?: it.removeSurrounding("\"")
                            } else it
                        }
                        val parsed = runCatching { JSONObject(unquoted ?: "{}") }.getOrNull()
                        val out = JSONArray()
                        if (parsed != null && parsed.optBoolean("ok", false)) {
                            out.put(parsed.opt("value") ?: JSONObject.NULL)
                            out.put(JSONObject().put("isException", false))
                        } else {
                            out.put(JSONObject.NULL)
                            out.put(JSONObject().apply {
                                put("isException", true)
                                put("value", parsed?.optString("value", "Evaluation failed") ?: "Evaluation failed")
                            })
                        }
                        continuation.resume(out)
                    }
                } catch (t: Throwable) {
                    if (continuation.isActive) {
                        val out = JSONArray()
                            .put(JSONObject.NULL)
                            .put(JSONObject().put("isException", true).put("value", t.message ?: "Evaluation error"))
                        continuation.resume(out)
                    }
                }
            }
        }
    }

    fun reloadInspectedWindow(sender: ExtensionSender, reloadOptions: JSONObject?): JSONObject {
        verifyExtensionEnabled(sender)
        val targetTab = sender.tabId?.let { tabEngine.getTab(TabIdMapper.getUuidFromString(it)) }
            ?: tabEngine.getActiveTab()
        val webView = targetTab?.let { tabEngine.getWebView(it.id) }
        if (webView != null) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching { webView.reload() }
            }
        }
        return JSONObject().put("status", "reloaded")
    }

    fun getInspectedTabId(sender: ExtensionSender): Int {
        verifyExtensionEnabled(sender)
        val targetTab = sender.tabId?.let { tabEngine.getTab(TabIdMapper.getUuidFromString(it)) }
            ?: tabEngine.getActiveTab()
        return if (targetTab != null) TabIdMapper.getIntId(targetTab.id) else -1
    }
}
