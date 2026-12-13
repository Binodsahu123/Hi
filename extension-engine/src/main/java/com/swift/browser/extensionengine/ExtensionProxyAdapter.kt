package com.swift.browser.extensionengine

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executor

/**
 * Chrome `chrome.proxy` API adapter backed by `androidx.webkit.ProxyController` on
 * WebView-supported Android 7–15+ devices (`WebViewFeature.PROXY_OVERRIDE`), with
 * persisted state and graceful fallback when `PROXY_OVERRIDE` is unavailable.
 */
class ExtensionProxyAdapter(
    private val context: Context,
    private val permissionManager: PermissionManager,
    private val registry: ExtensionRegistry,
    private val eventManager: EventManager? = null
) {
    companion object {
        private const val TAG = "ExtensionProxyAdapter"
        private const val PREFS_NAME = "swift_extension_proxy_settings"
    }

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val directExecutor = Executor { r -> r.run() }

    private fun verifyProxyPermission(sender: ExtensionSender) {
        val ext = registry.getExtension(sender.extensionId)
            ?: throw SecurityException("SecurityError: Extension ${sender.extensionId} not found")
        if (!registry.isExtensionEnabled(sender.extensionId)) {
            throw SecurityException("SecurityError: Extension ${sender.extensionId} is disabled")
        }
        if (!permissionManager.hasApiPermission(sender.extensionId, ext.permissions, "proxy")) {
            throw SecurityException("SecurityError: Extension does not have 'proxy' permission")
        }
    }

    fun isProxyOverrideSupported(): Boolean = runCatching {
        WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
    }.getOrDefault(false)

    fun getSettings(sender: ExtensionSender, details: JSONObject?): JSONObject {
        verifyProxyPermission(sender)
        val raw = prefs.getString("config_${sender.extensionId}", null)
            ?: prefs.getString("active_config", null)
        val valueObj = if (!raw.isNullOrBlank()) {
            runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject().put("mode", "system")
        } else {
            JSONObject().put("mode", "system")
        }
        return JSONObject().apply {
            put("value", valueObj)
            put("levelOfControl", "controlled_by_this_extension")
            put("proxyOverrideSupported", isProxyOverrideSupported())
        }
    }

    fun setSettings(sender: ExtensionSender, details: JSONObject): JSONObject {
        verifyProxyPermission(sender)
        val value = details.optJSONObject("value") ?: details
        val mode = value.optString("mode", "system").lowercase()
        prefs.edit()
            .putString("config_${sender.extensionId}", value.toString())
            .putString("active_config", value.toString())
            .putString("active_owner", sender.extensionId)
            .apply()

        val appliedToWebView = applyProxyConfigToWebView(sender.extensionId, mode, value)
        return JSONObject().apply {
            put("status", "success")
            put("mode", mode)
            put("appliedToWebView", appliedToWebView)
        }
    }

    fun clearSettings(sender: ExtensionSender, details: JSONObject?): JSONObject {
        verifyProxyPermission(sender)
        prefs.edit()
            .remove("config_${sender.extensionId}")
            .apply()
        if (prefs.getString("active_owner", null) == sender.extensionId) {
            prefs.edit().remove("active_config").remove("active_owner").apply()
            clearWebViewProxyOverride()
        }
        return JSONObject().put("status", "success")
    }

    private fun applyProxyConfigToWebView(extensionId: String, mode: String, value: JSONObject): Boolean {
        if (!isProxyOverrideSupported()) {
            Log.i(TAG, "WebViewFeature.PROXY_OVERRIDE not supported on this WebView APK; retaining fallback config")
            return false
        }
        return try {
            when (mode) {
                "direct", "system", "auto_detect" -> {
                    clearWebViewProxyOverride()
                    true
                }
                "fixed_servers" -> {
                    val rules = value.optJSONObject("rules") ?: JSONObject()
                    val singleProxy = rules.optJSONObject("singleProxy")
                        ?: rules.optJSONObject("proxyForHttp")
                        ?: rules.optJSONObject("proxyForHttps")
                        ?: rules.optJSONObject("fallbackProxy")
                    if (singleProxy == null) {
                        clearWebViewProxyOverride()
                        return true
                    }
                    val scheme = singleProxy.optString("scheme", "http").lowercase()
                    val host = singleProxy.optString("host", "127.0.0.1").trim()
                    val port = singleProxy.optInt("port", 8080)
                    if (host.isBlank() || port <= 0) {
                        throw IllegalArgumentException("Invalid proxy host or port")
                    }
                    val proxyUrl = when (scheme) {
                        "socks4", "socks5", "socks" -> "socks://$host:$port"
                        "https" -> "https://$host:$port"
                        else -> "http://$host:$port"
                    }
                    val builder = ProxyConfig.Builder()
                        .addProxyRule(proxyUrl)
                        .addBypassRule("<local>")
                        .addBypassRule("127.0.0.1")
                        .addBypassRule("localhost")
                        .addBypassRule("*.chromiumapp.org")
                        .addBypassRule("*.extension.orion.invalid")

                    val bypassList = rules.optJSONArray("bypassList") ?: JSONArray()
                    for (i in 0 until bypassList.length()) {
                        val pattern = bypassList.optString(i, "").trim()
                        if (pattern.isNotEmpty()) builder.addBypassRule(pattern)
                    }
                    ProxyController.getInstance().setProxyOverride(
                        builder.build(),
                        directExecutor
                    ) { Log.i(TAG, "ProxyController override applied for $extensionId -> $proxyUrl") }
                    true
                }
                else -> {
                    clearWebViewProxyOverride()
                    false
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to apply ProxyController override", t)
            eventManager?.triggerEventForExtension(
                extensionId,
                "proxy.onProxyError",
                JSONObject().apply {
                    put("fatal", false)
                    put("error", "net::ERR_PROXY_CONNECTION_FAILED")
                    put("details", t.message ?: "Proxy override failed")
                }
            )
            false
        }
    }

    private fun clearWebViewProxyOverride() {
        if (!isProxyOverrideSupported()) return
        runCatching {
            ProxyController.getInstance().clearProxyOverride(directExecutor) {
                Log.d(TAG, "ProxyController override cleared")
            }
        }
    }
}
