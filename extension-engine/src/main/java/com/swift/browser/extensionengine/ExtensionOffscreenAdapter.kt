package com.swift.browser.extensionengine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.swift.browser.extensionengine.origin.ExtensionUrl
import com.swift.browser.extensionengine.security.ExtensionWebMessageBridge
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Real implementation of Chrome MV3 `chrome.offscreen` API.
 * Hosts hidden extension WebViews on the extension's synthetic HTTPS origin with
 * full resource interception, `RuntimeBridge` / `WebMessageListener` wiring, and
 * bootstrap injection so MV3 offscreen documents can execute DOM parsing, audio,
 * clipboard, and bidirectional `chrome.runtime.sendMessage` with Service Workers.
 */
class ExtensionOffscreenAdapter(
    private val context: Context,
    private val permissionManager: PermissionManager,
    private val registry: ExtensionRegistry,
    private val bridgeProvider: ((WebView, String) -> RuntimeBridge)? = null,
    private val bootstrapProvider: ((String) -> String)? = null
) {
    companion object {
        private const val TAG = "EXT_OFFSCREEN"
        private const val MODERN_BRIDGE_NAME = "__orionExtensionBridge"
    }

    data class OffscreenDocument(
        val extensionId: String,
        val url: String,
        val physicalUrl: String,
        val reasons: List<String>,
        val justification: String,
        var webView: WebView? = null,
        var bridge: RuntimeBridge? = null,
        var docStartScriptHandler: ScriptHandler? = null
    )

    private val activeDocuments = ConcurrentHashMap<String, OffscreenDocument>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun verifyOffscreenPermission(sender: ExtensionSender) {
        val ext = registry.getExtension(sender.extensionId)
            ?: throw SecurityException("SecurityError: Extension ${sender.extensionId} not found.")
        if (!permissionManager.hasApiPermission(sender.extensionId, ext.permissions, "offscreen")) {
            throw SecurityException("SecurityError: Extension does not have 'offscreen' permission.")
        }
    }

    /**
     * Validates and resolves a requested offscreen document URL into its logical
     * `chrome-extension://<extId>/<path>` URL and physical synthetic HTTPS URL.
     */
    fun resolveDocumentUrls(extensionId: String, rawUrl: String): Pair<String, String> {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) {
            throw IllegalArgumentException("Missing required parameter: url")
        }
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("file://", ignoreCase = true) ||
            trimmed.startsWith("data:", ignoreCase = true) ||
            trimmed.startsWith("javascript:", ignoreCase = true)
        ) {
            throw IllegalArgumentException(
                "Offscreen documents must load internal extension resources and cannot load remote or unsafe URLs: $trimmed"
            )
        }

        val cleanPath = if (trimmed.startsWith("chrome-extension://", ignoreCase = true)) {
            val parsed = ExtensionUrl.parseExtensionUrl(trimmed)
                ?: throw SecurityException("Offscreen document URL is invalid: $trimmed")
            if (!parsed.extensionId.equals(extensionId, ignoreCase = true)) {
                throw SecurityException("Offscreen document URL must belong to extension $extensionId")
            }
            parsed.resourcePath.removePrefix("/")
        } else {
            trimmed.removePrefix("./").removePrefix("/")
        }

        if (cleanPath.isBlank() || cleanPath.contains("..")) {
            throw SecurityException("Offscreen document path is invalid or traverses outside extension root: $trimmed")
        }

        val normalizedId = extensionId.lowercase().trim()
        val logicalUrl = "chrome-extension://$normalizedId/$cleanPath"
        val physicalUrl = ExtensionUrl.toWebViewUrl(normalizedId, cleanPath)
        return logicalUrl to physicalUrl
    }

    suspend fun createDocument(sender: ExtensionSender, parameters: JSONObject): JSONObject {
        verifyOffscreenPermission(sender)
        val extId = sender.extensionId
        if (activeDocuments.containsKey(extId)) {
            throw IllegalStateException("Only a single offscreen document may be active per extension.")
        }

        val rawUrl = parameters.optString("url", "")
        val (logicalUrl, physicalUrl) = resolveDocumentUrls(extId, rawUrl)

        val reasonsArray = parameters.optJSONArray("reasons") ?: JSONArray()
        if (reasonsArray.length() == 0) {
            throw IllegalArgumentException("At least one reason must be specified")
        }
        val reasons = mutableListOf<String>()
        for (i in 0 until reasonsArray.length()) {
            reasons.add(reasonsArray.getString(i))
        }

        val justification = parameters.optString("justification", "")
        if (justification.isBlank()) {
            throw IllegalArgumentException("Missing required parameter: justification")
        }

        registry.getExtension(extId) ?: throw IllegalStateException("Extension not found")

        val doc = OffscreenDocument(
            extensionId = extId,
            url = logicalUrl,
            physicalUrl = physicalUrl,
            reasons = reasons,
            justification = justification
        )

        val physicalOrigin = ExtensionUrl.toWebViewOrigin(extId)
        val bootstrapScript = runCatching { bootstrapProvider?.invoke(extId).orEmpty() }.getOrDefault("")
        val urlShimScript = buildOffscreenUrlShim(extId)
        val appContext = context.applicationContext

        kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
            mainHandler.post {
                try {
                    val webView = WebView(context)
                    configureWebViewSettings(webView)

                    webView.webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                            Log.d(
                                TAG,
                                "[OFFSCREEN:$extId] ${consoleMessage.message()} @${consoleMessage.lineNumber()}:${consoleMessage.sourceId()}"
                            )
                            return true
                        }
                    }

                    // Bind RuntimeBridge + origin-scoped WebMessageListener so offscreen document
                    // can exchange chrome.runtime messages with the Service Worker.
                    val bridge = bridgeProvider?.invoke(webView, extId)
                    if (bridge != null) {
                        bridge.updateCurrentUrl(physicalUrl)
                        webView.tag = bridge
                        webView.addJavascriptInterface(bridge, "SwiftExtensionBridge")
                        doc.bridge = bridge

                        if (ExtensionWebMessageBridge.isWebMessageListenerSupported()) {
                            runCatching {
                                ExtensionWebMessageBridge.removeWebMessageListener(webView, MODERN_BRIDGE_NAME)
                                ExtensionWebMessageBridge.setupWebMessageListener(
                                    webView = webView,
                                    listenerName = MODERN_BRIDGE_NAME,
                                    allowedOrigins = setOf(physicalOrigin),
                                    world = null
                                ) { payload, sourceOrigin, isMainFrame, replyProxy ->
                                    if (!sourceOrigin.equals(physicalOrigin, ignoreCase = true)) {
                                        Log.w(TAG, "[OFFSCREEN:$extId] Rejected message from unexpected origin=$sourceOrigin")
                                        return@setupWebMessageListener
                                    }
                                    if (!isMainFrame && !ExtensionUrl.isWebViewExtensionUrl(sourceOrigin)) {
                                        return@setupWebMessageListener
                                    }
                                    runCatching {
                                        val root = JSONObject(payload)
                                        val callbackId = root.optString("callbackId", "")
                                        bridge.postWebMessage(payload, callbackId, replyProxy)
                                    }
                                }
                            }
                        }
                    } else {
                        webView.tag = ExtensionContextType.OFFSCREEN_DOCUMENT
                    }

                    // Register document-start bootstrap when supported so chrome.* exists before any inline/module script.
                    val hasDocStartScript = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
                    if (hasDocStartScript && bootstrapScript.isNotBlank()) {
                        runCatching {
                            val combined = "$urlShimScript\n$bootstrapScript"
                            doc.docStartScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                                webView,
                                combined,
                                setOf(physicalOrigin)
                            )
                        }
                    }

                    var fallbackInjected = false
                    webView.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            val reqUrl = request?.url?.toString() ?: return null
                            if (ExtensionUrl.isExtensionUrl(reqUrl)) {
                                val intercepted = ExtensionDirectoryResolver.handleExtensionRequest(
                                    context = appContext,
                                    urlStr = reqUrl,
                                    isPrivate = sender.isPrivate
                                )
                                if (intercepted != null) return intercepted
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                            super.onPageFinished(view, loadedUrl)
                            if (loadedUrl != null) {
                                doc.bridge?.updateCurrentUrl(loadedUrl)
                            }
                            if (view != null && !hasDocStartScript && !fallbackInjected && bootstrapScript.isNotBlank()) {
                                fallbackInjected = true
                                runCatching {
                                    view.evaluateJavascript("$urlShimScript\n$bootstrapScript", null)
                                }
                            }
                        }
                    }

                    if (hasDocStartScript) {
                        // Genuine HTTPS navigation to synthetic extension origin guarantees
                        // origin-scoped DOCUMENT_START_SCRIPT and WebMessageListener binding.
                        webView.loadUrl(physicalUrl)
                    } else {
                        val interceptedHtml = ExtensionDirectoryResolver.handleExtensionRequest(
                            context = appContext,
                            urlStr = logicalUrl,
                            isPrivate = sender.isPrivate
                        )

                        if (interceptedHtml != null && interceptedHtml.data != null) {
                            val encoding = interceptedHtml.encoding ?: "UTF-8"
                            val rawHtml = interceptedHtml.data.use { stream ->
                                stream.bufferedReader(charset(encoding)).readText()
                            }
                            val inlineHeadScript = buildString {
                                append(urlShimScript)
                                if (bootstrapScript.isNotBlank()) {
                                    append("\n")
                                    append(bootstrapScript)
                                }
                            }.replace(Regex("</script", RegexOption.IGNORE_CASE), "<\\/script")

                            val finalHtml = injectIntoHtmlHead(rawHtml, "<script>\n$inlineHeadScript\n</script>")
                            val baseUrl = physicalUrl.substringBeforeLast("/") + "/"
                            webView.loadDataWithBaseURL(baseUrl, finalHtml, "text/html", encoding, physicalUrl)
                        } else {
                            webView.loadUrl(physicalUrl)
                        }
                    }

                    doc.webView = webView
                    activeDocuments[extId] = doc
                    if (cont.isActive) cont.resume(Unit, onCancellation = null)
                } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }
            }
        }

        return JSONObject().put("status", "success")
    }

    suspend fun closeDocument(sender: ExtensionSender): JSONObject {
        verifyOffscreenPermission(sender)
        val extId = sender.extensionId
        val doc = activeDocuments.remove(extId)
            ?: throw IllegalStateException("No active offscreen document found for extension $extId")

        kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
            mainHandler.post {
                destroyDocumentOnMain(doc)
                if (cont.isActive) cont.resume(Unit, onCancellation = null)
            }
        }

        return JSONObject().put("status", "success")
    }

    fun hasDocument(sender: ExtensionSender): Boolean {
        verifyOffscreenPermission(sender)
        return activeDocuments.containsKey(sender.extensionId)
    }

    fun getActiveDocument(extensionId: String): OffscreenDocument? = activeDocuments[extensionId]

    fun cleanupExtension(extensionId: String) {
        val doc = activeDocuments.remove(extensionId) ?: return
        mainHandler.post {
            destroyDocumentOnMain(doc)
        }
    }

    private fun destroyDocumentOnMain(doc: OffscreenDocument) {
        runCatching { doc.docStartScriptHandler?.remove() }
        doc.docStartScriptHandler = null
        runCatching { doc.bridge?.dispose() }
        doc.bridge = null
        val wv = doc.webView
        doc.webView = null
        if (wv != null) {
            runCatching { wv.stopLoading() }
            runCatching { wv.webViewClient = WebViewClient() }
            runCatching { wv.webChromeClient = null }
            runCatching { wv.removeJavascriptInterface("SwiftExtensionBridge") }
            if (ExtensionWebMessageBridge.isWebMessageListenerSupported()) {
                runCatching { ExtensionWebMessageBridge.removeWebMessageListener(wv, MODERN_BRIDGE_NAME) }
            }
            runCatching { wv.destroy() }
        }
    }

    private fun configureWebViewSettings(webView: WebView) {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            allowFileAccess = false
            allowContentAccess = true
            runCatching {
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
            }
        }
    }

    private fun injectIntoHtmlHead(rawHtml: String, scriptTag: String): String {
        val headMatch = Regex("(?i)<head(\\s[^>]*)?>").find(rawHtml)
        if (headMatch != null) {
            val insertAt = headMatch.range.last + 1
            return rawHtml.substring(0, insertAt) + scriptTag + rawHtml.substring(insertAt)
        }
        val htmlMatch = Regex("(?i)<html(\\s[^>]*)?>").find(rawHtml)
        if (htmlMatch != null) {
            val insertAt = htmlMatch.range.last + 1
            return rawHtml.substring(0, insertAt) + "<head>" + scriptTag + "</head>" + rawHtml.substring(insertAt)
        }
        return "$scriptTag\n$rawHtml"
    }

    private fun buildOffscreenUrlShim(extensionId: String): String {
        val physicalOrigin = ExtensionUrl.toWebViewOrigin(extensionId)
        return """
            (function() {
                if (window.__orionExtUrlShimInstalled) return;
                window.__orionExtUrlShimInstalled = true;
                var physicalOrigin = "$physicalOrigin";
                var ownPrefix = "chrome-extension://$extensionId";
                function rewriteExtUrl(url) {
                    if (typeof url !== "string") return url;
                    if (url.indexOf(ownPrefix) === 0) {
                        return physicalOrigin + url.substring(ownPrefix.length);
                    }
                    if (url.indexOf("chrome-extension://") === 0) {
                        var slashIdx = url.indexOf("/", 19);
                        var targetId = slashIdx > 19 ? url.substring(19, slashIdx) : url.substring(19);
                        var rest = slashIdx > 19 ? url.substring(slashIdx) : "/";
                        return "https://" + targetId.toLowerCase() + ".extension.orion.invalid" + rest;
                    }
                    return url;
                }
                if (typeof window.fetch === "function") {
                    var origFetch = window.fetch.bind(window);
                    window.fetch = function(resource, init) {
                        if (typeof resource === "string") {
                            return origFetch(rewriteExtUrl(resource), init);
                        }
                        if (resource && typeof resource.url === "string" && resource.url.indexOf("chrome-extension://") === 0) {
                            return origFetch(new Request(rewriteExtUrl(resource.url), resource), init);
                        }
                        return origFetch(resource, init);
                    };
                }
                if (window.XMLHttpRequest && window.XMLHttpRequest.prototype && window.XMLHttpRequest.prototype.open) {
                    var origOpen = window.XMLHttpRequest.prototype.open;
                    window.XMLHttpRequest.prototype.open = function(method, url) {
                        var args = Array.prototype.slice.call(arguments);
                        if (typeof url === "string") args[1] = rewriteExtUrl(url);
                        return origOpen.apply(this, args);
                    };
                }
            })();
        """.trimIndent()
    }
}
