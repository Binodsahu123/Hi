package com.swift.browser.adblockrustengine.webview

import android.content.Context
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.swift.browser.adblockrustengine.BraveAdBlockEngine
import com.swift.browser.adblockrustengine.scriptlet.AdBlockDomScripts
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full WebView + ServiceWorker integration coordinator bridging `BraveAdBlockEngine` into
 * Android `WebView` (`shouldInterceptRequest`, `ServiceWorkerControllerCompat`,
 * `addDocumentStartJavaScript`, `onCreateWindow`, `shouldOverrideUrlLoading`, and SPA transitions).
 */
object AdBlockWebViewHook {
    private const val TAG = "AdBlockWebViewHook"
    private const val JS_BRIDGE_NAME = "__swiftAdBlockBridge"

    private val attachedBridgeViews = WeakHashMap<WebView, SwiftAdBlockJsBridge>()
    private val documentStartScriptHandlers = WeakHashMap<WebView, ScriptHandler>()
    private val lastCosmeticInjectedUrl = WeakHashMap<WebView, String>()
    private val tabCurrentUrls = ConcurrentHashMap<String, String>()
    private val tabOpenerUrls = ConcurrentHashMap<String, String>()
    private val pendingPopupFirstLoadTabs = ConcurrentHashMap.newKeySet<String>()
    private val allowedWindowOpenTimes = ConcurrentHashMap<String, Long>()
    private val serviceWorkerHookRegistered = AtomicBoolean(false)

    private val TRANSPARENT_1X1_GIF = byteArrayOf(
        71, 73, 70, 56, 57, 97, 1, 0, 1, 0, -128, 0, 0, -1, -1, -1, 0, 0, 0,
        33, -7, 4, 1, 0, 0, 0, 0, 44, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 68, 1, 0, 59
    )

    fun registerOpenerUrl(tabId: String?, openerUrl: String?) {
        if (tabId.isNullOrBlank() || openerUrl.isNullOrBlank()) return
        if (openerUrl.startsWith("http://", ignoreCase = true) || openerUrl.startsWith("https://", ignoreCase = true)) {
            tabOpenerUrls[tabId] = openerUrl
            pendingPopupFirstLoadTabs.add(tabId)
        }
    }

    class SwiftAdBlockJsBridge(
        private val engine: BraveAdBlockEngine,
        @Volatile var tabId: String? = null
    ) {
        @JavascriptInterface
        fun getDocStartResourcesJson(pageUrl: String?): String {
            return try {
                val url = pageUrl?.takeIf { it.startsWith("http") } ?: return "{}"
                engine.setLastActivePageUrl(url)
                tabId?.let { tabCurrentUrls[it] = url }

                val state = engine.uiState.value
                val shieldUp = engine.isShieldActiveForPage(url)
                val obj = JSONObject()
                obj.put("enabled", shieldUp)
                obj.put("cosmeticEnabled", shieldUp && state.isCosmeticFilteringEnabled)
                obj.put("scriptletsEnabled", shieldUp && state.isScriptletsEnabled)
                obj.put("fingerprintEnabled", shieldUp && state.isFingerprintShieldEnabled)
                if (shieldUp) {
                    val cosmetic = engine.getCosmeticResources(url)
                    obj.put("hideSelectors", JSONArray(cosmetic.hideSelectors))
                    obj.put("injectedScript", cosmetic.injectedScript)
                    obj.put(
                        "scriptletCalls",
                        if (cosmetic.scriptletCallsJson.isNotBlank()) JSONArray(cosmetic.scriptletCallsJson) else JSONArray()
                    )
                    obj.put("genericHide", cosmetic.genericHide)
                    obj.put("proceduralActionsJson", cosmetic.proceduralActionsJson)
                    obj.put("exceptionsJoined", cosmetic.exceptionsJoined)
                    obj.put("cspDirectives", cosmetic.cspDirectives)
                }
                obj.toString()
            } catch (t: Throwable) {
                Log.w(TAG, "getDocStartResourcesJson failed: ${t.message}")
                "{}"
            }
        }

        @JavascriptInterface
        fun shouldBlockPopup(targetUrl: String?, pageUrl: String?): Boolean {
            return try {
                if (targetUrl.isNullOrBlank()) return false
                engine.shouldBlockPopupOrRedirect(
                    targetUrl = targetUrl,
                    sourceDocumentUrl = pageUrl,
                    isPopupWindow = true,
                    tabId = tabId
                )
            } catch (t: Throwable) {
                Log.w(TAG, "shouldBlockPopup JS check failed: ${t.message}")
                false
            }
        }

        @JavascriptInterface
        fun noteAllowedWindowOpen(pageUrl: String?) {
            val key = tabId ?: pageUrl ?: return
            allowedWindowOpenTimes[key] = System.currentTimeMillis()
        }

        @JavascriptInterface
        fun shouldBlockPingUrl(targetUrl: String?, pageUrl: String?): Boolean {
            return shouldBlockNetworkUrl(targetUrl, pageUrl, "ping")
        }

        @JavascriptInterface
        fun shouldBlockNetworkUrl(
            targetUrl: String?,
            pageUrl: String?,
            resourceType: String?
        ): Boolean {
            return try {
                if (targetUrl.isNullOrBlank()) return false
                val normalizedType = resourceType?.trim()?.lowercase()?.ifEmpty { "other" } ?: "other"
                val method = if (normalizedType == "ping") "post" else "get"
                var decision = engine.checkNetworkRequest(
                    requestUrl = targetUrl,
                    sourceDocumentUrl = pageUrl,
                    resourceType = normalizedType,
                    method = method,
                    tabId = tabId
                )
                if (decision == null && targetUrl.startsWith("ws", ignoreCase = true)) {
                    val idx = targetUrl.indexOf("://")
                    if (idx > 0) {
                        val httpEquiv = "http" + targetUrl.substring(2)
                        decision = engine.checkNetworkRequest(
                            requestUrl = httpEquiv,
                            sourceDocumentUrl = pageUrl,
                            resourceType = normalizedType,
                            method = method,
                            tabId = tabId
                        )
                    }
                }
                decision?.shouldBlock == true
            } catch (t: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun queryHiddenSelectors(
            classesJson: String?,
            idsJson: String?,
            exceptionsJoined: String?,
            pageUrl: String?
        ): String? {
            return try {
                val classes = parseJsonStringArray(classesJson)
                val ids = parseJsonStringArray(idsJson)
                if (classes.isEmpty() && ids.isEmpty()) return null
                engine.queryHiddenClassIdSelectors(
                    classes = classes,
                    ids = ids,
                    exceptionsJoined = exceptionsJoined.orEmpty(),
                    pageUrl = pageUrl
                )
            } catch (t: Throwable) {
                Log.w(TAG, "queryHiddenSelectors failed: ${t.message}")
                null
            }
        }

        @JavascriptInterface
        fun onScriptletAdBlocked(pageUrl: String?, detail: String?) {
            if (pageUrl.isNullOrBlank()) return
            engine.recordScriptletAdBlocked(
                pageUrl = pageUrl,
                detail = detail ?: "DOM/Player Ad Blocked",
                tabId = tabId
            )
        }

        private fun parseJsonStringArray(raw: String?): Array<String> {
            if (raw.isNullOrBlank()) return emptyArray()
            val arr = JSONArray(raw)
            return Array(arr.length()) { idx -> arr.optString(idx, "") }
                .filter { it.isNotEmpty() }
                .toTypedArray()
        }
    }

    fun ensureServiceWorkerHook(context: Context) {
        if (!serviceWorkerHookRegistered.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)) {
                ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(
                    object : ServiceWorkerClientCompat() {
                        override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                            val headers = request.requestHeaders ?: emptyMap()
                            val referer = headers["Referer"] ?: headers["referer"] ?: headers["Origin"] ?: headers["origin"]
                            val fallbackUrl = referer ?: BraveAdBlockEngine.getInstance(appContext).getLastActivePageUrl()
                            return interceptRequest(
                                context = appContext,
                                request = request,
                                currentDocUrl = fallbackUrl,
                                tabId = null,
                                onAdBlocked = {}
                            )
                        }
                    }
                )
                Log.i(TAG, "Registered global ServiceWorkerControllerCompat adblock hook")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to attach ServiceWorkerControllerCompat hook: ${t.message}")
        }
    }

    fun updateTabUrl(tabId: String?, url: String?) {
        if (tabId.isNullOrBlank() || url.isNullOrBlank()) return
        if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
            tabCurrentUrls[tabId] = url
        }
    }

    fun consumeRecentAllowedWindowOpen(tabId: String?, pageUrl: String?): Boolean {
        val now = System.currentTimeMillis()
        val key1 = tabId?.let { allowedWindowOpenTimes.remove(it) }
        val key2 = pageUrl?.let { allowedWindowOpenTimes.remove(it) }
        val ts = listOfNotNull(key1, key2).maxOrNull() ?: return false
        return (now - ts) in 0..2500L
    }

    /**
     * Installs document-start JS hooks, ServiceWorker hook, and JS cosmetic/popup bridge on a WebView once.
     */
    fun setupWebView(context: Context, webView: WebView, tabId: String?) {
        val engine = BraveAdBlockEngine.getInstance(context)
        engine.initializeAsync()
        ensureServiceWorkerHook(context)

        val bridge = synchronized(attachedBridgeViews) {
            attachedBridgeViews[webView]?.also { it.tabId = tabId }
                ?: SwiftAdBlockJsBridge(engine, tabId).also { created ->
                    try {
                        webView.addJavascriptInterface(created, JS_BRIDGE_NAME)
                        attachedBridgeViews[webView] = created
                    } catch (t: Throwable) {
                        Log.w(TAG, "Unable to attach JS cosmetic bridge: ${t.message}")
                    }
                }
        }
        bridge.tabId = tabId

        synchronized(documentStartScriptHandlers) {
            if (!documentStartScriptHandlers.containsKey(webView)) {
                try {
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                        val ytEnabled = engine.uiState.value.isYouTubeShieldEnabled
                        val guardScript = AdBlockDomScripts.buildDocumentStartGuardScript(
                            youtubeShieldEnabled = ytEnabled,
                            scriptletsBundleJs = engine.getScriptletsBundle()
                        )
                        val handler = WebViewCompat.addDocumentStartJavaScript(
                            webView,
                            guardScript,
                            setOf("*")
                        )
                        documentStartScriptHandlers[webView] = handler
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "DOCUMENT_START_SCRIPT registration failed: ${t.message}")
                }
            }
        }
    }

    /**
     * Evaluates an incoming WebView or ServiceWorker network request against Brave's `adblock-rust` engine.
     */
    fun interceptRequest(
        context: Context,
        request: WebResourceRequest?,
        currentDocUrl: String?,
        tabId: String?,
        onAdBlocked: () -> Unit
    ): WebResourceResponse? {
        val req = request ?: return null
        val urlStr = req.url?.toString() ?: return null
        if (!urlStr.startsWith("http://", ignoreCase = true) && !urlStr.startsWith("https://", ignoreCase = true)) {
            return null
        }

        val engine = BraveAdBlockEngine.getInstance(context)

        if (req.isForMainFrame) {
            if (tabId == null) {
                // ServiceWorker main-frame navigation requests have no per-tab state
                return null
            }
            val headers = req.requestHeaders ?: emptyMap()
            val headerReferer = headers["Referer"] ?: headers["referer"] ?: headers["Origin"] ?: headers["origin"]
            val previousDocUrl = headerReferer?.takeIf { it.startsWith("http", ignoreCase = true) }
                ?: tabCurrentUrls[tabId]?.takeIf { it.startsWith("http", ignoreCase = true) }
                ?: tabOpenerUrls[tabId]?.takeIf { it.startsWith("http", ignoreCase = true) }
                ?: currentDocUrl?.takeIf { it.startsWith("http", ignoreCase = true) }

            val isServerRedirect = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N && req.isRedirect
            if ((isServerRedirect || !headerReferer.isNullOrBlank()) &&
                !previousDocUrl.isNullOrBlank() &&
                previousDocUrl != urlStr
            ) {
                val blockedRedirect = engine.shouldBlockPopupOrRedirect(
                    targetUrl = urlStr,
                    sourceDocumentUrl = previousDocUrl,
                    isPopupWindow = false,
                    tabId = tabId
                )
                if (blockedRedirect) {
                    onAdBlocked()
                    val safeUrl = urlStr.replace("<", "&lt;").replace(">", "&gt;")
                    val blockedHtml = """
                        <!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                        <title>Blocked by Brave Shield</title>
                        <style>body{background:#0f172a;color:#e2e8f0;font-family:sans-serif;padding:24px;text-align:center}
                        .card{background:#1e293b;border:1px solid #334155;border-radius:14px;padding:20px;max-width:440px;margin:40px auto}
                        h2{color:#fb542b;margin-top:0}code{display:block;word-break:break-all;background:#0f172a;padding:10px;border-radius:8px;margin:12px 0;font-size:12px}
                        button{background:#fb542b;color:#fff;border:0;padding:10px 18px;border-radius:8px;font-weight:bold}</style></head>
                        <body><div class="card"><h2>Ad Redirect Blocked</h2>
                        <p>Brave AdBlock Rust blocked an unwanted redirect from this page.</p>
                        <code>$safeUrl</code>
                        <button onclick="history.back()">Go Back</button></div></body></html>
                    """.trimIndent()
                    return WebResourceResponse(
                        "text/html",
                        "UTF-8",
                        200,
                        "OK",
                        mapOf("Cache-Control" to "no-store", "X-Brave-AdBlock-Rust" to "blocked-redirect"),
                        ByteArrayInputStream(blockedHtml.toByteArray(Charsets.UTF_8))
                    )
                }
            }

            tabCurrentUrls[tabId] = urlStr
            engine.setLastActivePageUrl(urlStr)
            return null
        }

        val headers = req.requestHeaders ?: emptyMap()
        val headerReferer = headers["Referer"] ?: headers["referer"] ?: headers["Origin"] ?: headers["origin"]
        val resolvedDocUrl = tabId?.let { tabCurrentUrls[it] }
            ?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: tabId?.let { tabOpenerUrls[it] }?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: currentDocUrl?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: headerReferer?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: engine.getLastActivePageUrl()

        val resourceType = mapResourceType(req)
        val method = req.method ?: "GET"

        val decision = engine.checkNetworkRequest(
            requestUrl = urlStr,
            sourceDocumentUrl = resolvedDocUrl,
            resourceType = resourceType,
            method = method,
            tabId = tabId
        ) ?: return null

        if (!decision.redirectDataUri.isNullOrBlank()) {
            decodeDataUriResponse(decision.redirectDataUri)?.let { resp ->
                onAdBlocked()
                return resp
            }
        }

        if (decision.shouldBlock) {
            onAdBlocked()
            val blockedHeaders = mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Access-Control-Allow-Methods" to "GET, POST, OPTIONS",
                "Cache-Control" to "no-store",
                "X-Brave-AdBlock-Rust" to "blocked"
            )
            // Satisfy blocked YouTube JSON ad-break/telemetry XHRs cleanly so player doesn't retry every 2s
            val isYouTubeJsonApi = (resourceType == "xhr" || resourceType == "other") && (
                urlStr.contains("/youtubei/v1/player/ad_break") ||
                    urlStr.contains("/youtubei/v1/log_event") ||
                    urlStr.contains("/get_midroll_info") ||
                    urlStr.contains("/api/stats/ads") ||
                    urlStr.contains("play.google.com/log")
                )
            if (isYouTubeJsonApi) {
                return WebResourceResponse(
                    "application/json",
                    "UTF-8",
                    200,
                    "OK",
                    blockedHeaders,
                    ByteArrayInputStream("{}".toByteArray(Charsets.UTF_8))
                )
            }
            return when (resourceType) {
                "script" -> WebResourceResponse(
                    "application/javascript",
                    "UTF-8",
                    200,
                    "OK",
                    blockedHeaders,
                    ByteArrayInputStream(ByteArray(0))
                )
                "stylesheet" -> WebResourceResponse(
                    "text/css",
                    "UTF-8",
                    200,
                    "OK",
                    blockedHeaders,
                    ByteArrayInputStream(ByteArray(0))
                )
                "sub_frame" -> WebResourceResponse(
                    "text/html",
                    "UTF-8",
                    200,
                    "OK",
                    blockedHeaders,
                    ByteArrayInputStream(ByteArray(0))
                )
                "image" -> WebResourceResponse(
                    "image/gif",
                    null,
                    200,
                    "OK",
                    blockedHeaders,
                    ByteArrayInputStream(TRANSPARENT_1X1_GIF)
                )
                else -> WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    403,
                    "Blocked by Brave Shield",
                    blockedHeaders,
                    ByteArrayInputStream(ByteArray(0))
                )
            }
        }

        return null
    }

    /**
     * Checks main-frame click redirects (`shouldOverrideUrlLoading`) & popups (`onCreateWindow`)
     * against Brave's `$popup`/`$popunder` and third-party ad-domain filters.
     */
    fun shouldBlockNavigationOrPopup(
        context: Context,
        targetUrl: String?,
        currentDocUrl: String?,
        tabId: String?,
        isPopupWindow: Boolean
    ): Boolean {
        if (targetUrl.isNullOrBlank()) return false
        val engine = BraveAdBlockEngine.getInstance(context)
        val sourceUrl = tabId?.let { tabCurrentUrls[it] }
            ?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: currentDocUrl?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: tabId?.let { tabOpenerUrls[it] }?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: engine.getLastActivePageUrl()

        return engine.shouldBlockPopupOrRedirect(
            targetUrl = targetUrl,
            sourceDocumentUrl = sourceUrl,
            isPopupWindow = isPopupWindow,
            tabId = tabId
        )
    }

    fun evaluateMainFrameNavigation(
        context: Context,
        targetUrl: String?,
        currentDocUrl: String?,
        tabId: String?
    ): BraveAdBlockEngine.MainFrameNavEvaluation {
        if (targetUrl.isNullOrBlank()) return BraveAdBlockEngine.MainFrameNavEvaluation.Allow
        val engine = BraveAdBlockEngine.getInstance(context)
        val isFirstPopupLoad = tabId != null && pendingPopupFirstLoadTabs.remove(tabId)
        val sourceUrl = tabId?.let { tabCurrentUrls[it] }
            ?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: currentDocUrl?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: tabId?.let { tabOpenerUrls[it] }?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: engine.getLastActivePageUrl()

        return engine.evaluateMainFrameNavigation(
            targetUrl = targetUrl,
            sourceDocumentUrl = sourceUrl,
            tabId = tabId,
            isPopupWindow = isFirstPopupLoad
        )
    }

    /**
     * Refreshes CSS selectors & procedural rules across page loads / YouTube SPA navigations.
     * Scriptlets execute at document_start once (or fallback here on legacy WebViews).
     */
    fun injectCosmeticsAndScriptlets(
        context: Context,
        webView: WebView?,
        url: String?,
        tabId: String?
    ) {
        if (webView == null || url.isNullOrBlank()) return
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) return

        updateTabUrl(tabId, url)
        val engine = BraveAdBlockEngine.getInstance(context)
        engine.setLastActivePageUrl(url)

        if (!engine.isShieldActiveForPage(url)) return

        synchronized(attachedBridgeViews) {
            attachedBridgeViews[webView]?.tabId = tabId
        }

        val hasDocStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (hasDocStart) {
            val skipRedundant = synchronized(lastCosmeticInjectedUrl) {
                if (lastCosmeticInjectedUrl[webView] == url) true
                else {
                    lastCosmeticInjectedUrl[webView] = url
                    false
                }
            }
            if (skipRedundant) return
        }

        val state = engine.uiState.value
        val cosmetic = engine.getCosmeticResources(url)

        if (!hasDocStart) {
            val fallbackGuard = AdBlockDomScripts.buildDocumentStartGuardScript(
                youtubeShieldEnabled = state.isYouTubeShieldEnabled,
                scriptletsBundleJs = engine.getScriptletsBundle()
            )
            webView.post { webView.evaluateJavascript(fallbackGuard, null) }
        }

        val pageScript = AdBlockDomScripts.buildPageCosmeticInjectionScript(
            pageUrl = url,
            hideSelectors = cosmetic.hideSelectors,
            injectedScript = cosmetic.injectedScript,
            genericHide = cosmetic.genericHide,
            proceduralActionsJson = cosmetic.proceduralActionsJson,
            exceptionsJoined = cosmetic.exceptionsJoined,
            enableCosmeticFiltering = state.isCosmeticFilteringEnabled,
            enableScriptlets = state.isScriptletsEnabled,
            enableYouTubeShield = state.isYouTubeShieldEnabled
        )
        webView.post {
            try {
                webView.evaluateJavascript(pageScript, null)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed evaluating cosmetic JS: ${t.message}")
            }
        }
    }

    private fun decodeDataUriResponse(dataUri: String): WebResourceResponse? {
        if (!dataUri.startsWith("data:")) return null
        val commaIdx = dataUri.indexOf(',')
        if (commaIdx <= 5) return null
        val meta = dataUri.substring(5, commaIdx)
        val payload = dataUri.substring(commaIdx + 1)
        val isBase64 = meta.endsWith(";base64", ignoreCase = true)
        val mime = meta.substringBefore(';').ifBlank { "text/plain" }
        val bytes = try {
            if (isBase64) Base64.decode(payload, Base64.DEFAULT) else payload.toByteArray(Charsets.UTF_8)
        } catch (_: Throwable) {
            return null
        }
        return WebResourceResponse(
            mime,
            "UTF-8",
            200,
            "OK",
            mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Cache-Control" to "max-age=3600",
                "X-Brave-AdBlock-Rust" to "redirected"
            ),
            ByteArrayInputStream(bytes)
        )
    }

    private fun mapResourceType(request: WebResourceRequest): String {
        if (request.isForMainFrame) return "document"
        val headers = request.requestHeaders ?: emptyMap()
        val secDest = headers["Sec-Fetch-Dest"]?.lowercase() ?: headers["sec-fetch-dest"]?.lowercase()
        when (secDest) {
            "script" -> return "script"
            "image" -> return "image"
            "style" -> return "stylesheet"
            "font" -> return "font"
            "iframe", "frame" -> return "sub_frame"
            "video", "audio" -> return "media"
            "document" -> return "document"
            "empty" -> return "xhr"
        }

        val path = request.url?.path?.lowercase() ?: ""
        return when {
            path.endsWith(".js") || path.endsWith(".mjs") -> "script"
            path.endsWith(".css") -> "stylesheet"
            path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
                path.endsWith(".gif") || path.endsWith(".webp") || path.endsWith(".svg") ||
                path.endsWith(".ico") -> "image"
            path.endsWith(".woff") || path.endsWith(".woff2") || path.endsWith(".ttf") ||
                path.endsWith(".otf") -> "font"
            path.endsWith(".mp4") || path.endsWith(".m3u8") || path.endsWith(".mpd") ||
                path.endsWith(".ts") || path.endsWith(".webm") || path.endsWith(".mp3") -> "media"
            path.endsWith(".html") || path.endsWith(".htm") -> "sub_frame"
            path.endsWith(".xml") || path.endsWith(".json") -> "xhr"
            else -> {
                val accept = (headers["Accept"] ?: headers["accept"] ?: "").lowercase()
                when {
                    accept.contains("text/css") -> "stylesheet"
                    accept.contains("javascript") -> "script"
                    accept.contains("image/") -> "image"
                    accept.contains("text/html") -> "sub_frame"
                    accept.contains("application/json") || accept.contains("application/xml") -> "xhr"
                    else -> "other"
                }
            }
        }
    }
}
