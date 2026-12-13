package com.swift.browser.developertoolsengine

import android.content.Context
import android.os.Process
import android.util.Log
import android.webkit.WebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.security.SecureRandom
import java.util.Locale

/**
 * Canonical DevTools runtime for Swift Browser.
 *
 * Adapted from Unix Shells' DevTools connection flow (`MainActivity.kt` + `CDPBridge.kt` + `DevToolsServer.kt`):
 * - Enables `WebView.setWebContentsDebuggingEnabled(true)` on the UI thread on demand.
 * - Starts `CDPBridge` on loopback to proxy HTTP/WebSocket traffic to `webview_devtools_remote_<pid>`.
 * - Starts `DevToolsServer` on loopback to serve the bundled 4,058-file Chromium DevTools frontend.
 * - Resolves the active Swift Browser tab's WebView target from `/json` (`type == "page"`),
 *   handling both Mobile and Desktop mode URLs, redirects (`m.` / `www.` / country TLDs),
 *   and falling back cleanly to the active non-DevTools page target just like upstream Unix Shells.
 */
class DeveloperToolsEngine private constructor(context: Context) {
    companion object {
        private const val TAG = "SwiftDeveloperTools"
        private const val AUTH_PARAM = "swiftToken"

        @Volatile private var singleton: DeveloperToolsEngine? = null

        fun get(context: Context): DeveloperToolsEngine = singleton ?: synchronized(this) {
            singleton ?: DeveloperToolsEngine(context.applicationContext).also { singleton = it }
        }

        private fun secureToken(): String {
            val bytes = ByteArray(24)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }

    internal data class CdpTarget(
        val id: String,
        val type: String,
        val title: String,
        val url: String
    )

    private val appContext = context.applicationContext
    private val authToken = secureToken()

    @Volatile private var bridge: CDPBridge? = null
    @Volatile private var frontendServer: DevToolsServer? = null
    @Volatile private var ports: CDPBridge.Ports? = null
    @Volatile private var frontendPort: Int? = null
    @Volatile private var started = false

    /** Run the WebView debugging toggle on the UI thread, and socket/server setup off it. */
    private suspend fun ensureRuntimeStarted() {
        withContext(Dispatchers.Main.immediate) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        withContext(Dispatchers.IO) { ensureStarted() }
    }

    @Synchronized
    private fun ensureStarted() {
        if (started && bridge != null && frontendServer != null && ports != null && frontendPort != null) return
        val newBridge = CDPBridge(authToken)
        val newServer = DevToolsServer(appContext)
        try {
            val newPorts = newBridge.start(Process.myPid())
            val newFrontendPort = newServer.startLocal()
            bridge = newBridge
            ports = newPorts
            frontendServer = newServer
            frontendPort = newFrontendPort
            started = true
            Log.i(TAG, "Swift Developer Tools backend started on loopback (UI:$newFrontendPort, HTTP:${newPorts.http}, WS:${newPorts.webSocket})")
        } catch (error: Exception) {
            newBridge.stop()
            try { newServer.stop() } catch (_: Exception) { }
            throw error
        }
    }

    /**
     * Opens the exact active Swift tab in the imported Chromium DevTools frontend.
     *
     * Note on URL format:
     * Chromium's `devtools_app.js` / `core/root/root.js` reads the WebSocket endpoint via
     * `new URLSearchParams(location.search).get("ws")` and constructs `ws://${wsParam}`.
     * Just like upstream Unix Shells (`MainActivity.kt` line 386), we emit:
     * `http://127.0.0.1:<uiPort>/devtools_app.html?ws=127.0.0.1:<wsPort>/devtools/page/<targetId>`
     * so `URLSearchParams.get("ws")` receives the complete unbroken WebSocket path.
     */
    suspend fun openForTarget(
        tabId: String,
        webView: WebView,
        pageUrl: String,
        pageTitle: String
    ): String {
        val livePageInfo = withContext(Dispatchers.Main.immediate) {
            WebView.setWebContentsDebuggingEnabled(true)
            val currentUrl = webView.url?.takeIf { it.isNotBlank() }
                ?: webView.originalUrl?.takeIf { it.isNotBlank() }
                ?: pageUrl
            val currentTitle = webView.title?.takeIf { it.isNotBlank() } ?: pageTitle
            Triple(currentUrl, currentTitle, tabId)
        }

        ensureRuntimeStarted()
        return withContext(Dispatchers.IO) {
            val target = resolveTargetInternal(
                pageUrl = livePageInfo.first,
                pageTitle = livePageInfo.second,
                expectedTabId = livePageInfo.third
            )
            val currentPorts = ports ?: error("CDP bridge is not running")
            val uiPort = frontendPort ?: error("DevTools frontend server is not running")
            "http://127.0.0.1:$uiPort/devtools_app.html?ws=127.0.0.1:${currentPorts.webSocket}/devtools/page/${target.id}"
        }
    }

    /**
     * Opens a real CDP session. If the caller supplies the target ID from discovery, that ID is
     * honored and checked against the supplied WebView.
     */
    suspend fun connectCdp(
        webView: WebView,
        preferredTargetId: String? = null,
        expectedTabId: String? = null,
        onEvent: (method: String, params: JSONObject) -> Unit = { _, _ -> }
    ): CdpWebSocketConnection {
        val pageInfo = withContext(Dispatchers.Main.immediate) {
            WebView.setWebContentsDebuggingEnabled(true)
            (webView.url?.takeIf { it.isNotBlank() } ?: webView.originalUrl.orEmpty()) to webView.title.orEmpty()
        }
        ensureRuntimeStarted()
        val target = withContext(Dispatchers.IO) {
            resolveTargetInternal(
                pageUrl = pageInfo.first,
                pageTitle = pageInfo.second,
                expectedTabId = expectedTabId,
                preferredTargetId = preferredTargetId
            )
        }
        val wsPort = ports?.webSocket ?: error("CDP WebSocket port is unavailable")
        val url = "ws://127.0.0.1:$wsPort/devtools/page/${target.id}?$AUTH_PARAM=$authToken"
        val connection = CdpWebSocketConnection(url, onEvent)
        try {
            connection.connect()
            return connection
        } catch (error: Exception) {
            connection.close()
            throw error
        }
    }

    /** Explicit app shutdown hook. Browser navigation/tab state is never owned by this module. */
    @Synchronized
    fun shutdown() {
        bridge?.stop()
        frontendServer?.stop()
        bridge = null
        frontendServer = null
        ports = null
        frontendPort = null
        started = false
    }

    private suspend fun resolveTargetInternal(
        pageUrl: String,
        pageTitle: String,
        expectedTabId: String? = null,
        preferredTargetId: String? = null
    ): CdpTarget {
        var lastTargets = emptyList<CdpTarget>()
        repeat(50) { attempt ->
            lastTargets = try {
                fetchTargets()
            } catch (error: Exception) {
                Log.d(TAG, "CDP target discovery attempt ${attempt + 1} failed: ${error.message}")
                emptyList()
            }

            val target = selectTarget(
                targets = lastTargets,
                pageUrl = pageUrl,
                pageTitle = pageTitle,
                preferredTargetId = preferredTargetId,
                allowFallback = attempt >= 4 || pageUrl.isBlank()
            )
            if (target != null) {
                Log.i(TAG, "Resolved CDP target id=${target.id} url=${target.url} for active tab url=$pageUrl")
                return target
            }
            delay(100)
        }

        // Final pass allowing fallback if any non-DevTools page target exists
        selectTarget(
            targets = lastTargets,
            pageUrl = pageUrl,
            pageTitle = pageTitle,
            preferredTargetId = preferredTargetId,
            allowFallback = true
        )?.let { return it }

        val summary = lastTargets
            .filter { it.type == "page" }
            .joinToString { "${it.id}:${it.title.take(48)}:${it.url.take(120)}" }
            .take(900)
        val tabLabel = expectedTabId?.let { "Tab '$it'" } ?: "Active Swift tab"
        throw IllegalStateException(
            if (lastTargets.isEmpty()) {
                "$tabLabel: the WebView CDP target is not ready. Open a website in Swift Browser and try again."
            } else {
                "$tabLabel: could not find an inspectable WebView CDP target. Active URL: $pageUrl. Targets: $summary"
            }
        )
    }

    internal fun selectTarget(
        targets: List<CdpTarget>,
        pageUrl: String,
        pageTitle: String,
        preferredTargetId: String?,
        allowFallback: Boolean = true
    ): CdpTarget? {
        val uiPort = frontendPort
        val pages = targets.filter { target ->
            target.type == "page" && target.id.isNotBlank() &&
                !target.url.contains("devtools_app.html", ignoreCase = true) &&
                !target.url.contains("/devtools_frontend/", ignoreCase = true) &&
                (uiPort == null || !target.url.startsWith("http://127.0.0.1:$uiPort/")) &&
                (uiPort == null || !target.url.startsWith("http://localhost:$uiPort/"))
        }

        if (pages.isEmpty()) return null

        val requested = normalizeTargetUrl(pageUrl)

        // 1. Explicit target ID requested by caller (e.g., chrome.debugger)
        if (!preferredTargetId.isNullOrBlank()) {
            val explicit = pages.firstOrNull { it.id == preferredTargetId }
            if (explicit != null) return explicit
        }

        // 2. Exact normalized URL match (preserving fragment)
        if (requested.isNotBlank()) {
            val exactUrl = pages.filter { normalizeTargetUrl(it.url, stripFragment = false) == requested }
            if (exactUrl.size == 1) return exactUrl.single()
            if (exactUrl.size > 1) {
                exactUrl.firstOrNull { pageTitle.isNotBlank() && it.title == pageTitle }?.let { return it }
                return exactUrl.first()
            }

            // 3. Fragment-insensitive URL match
            val requestedNoFrag = normalizeTargetUrl(pageUrl, stripFragment = true)
            val noFragMatches = pages.filter { normalizeTargetUrl(it.url, stripFragment = true) == requestedNoFrag }
            if (noFragMatches.size == 1) return noFragMatches.single()
            if (noFragMatches.size > 1) {
                noFragMatches.firstOrNull { pageTitle.isNotBlank() && it.title == pageTitle }?.let { return it }
                return noFragMatches.first()
            }

            // 4. Query-insensitive URL match (handles redirects like google.com -> google.com/?gws_rd=ssl)
            val requestedNoQuery = requestedNoFrag.substringBefore('?')
            val noQueryMatches = pages.filter {
                normalizeTargetUrl(it.url, stripFragment = true).substringBefore('?') == requestedNoQuery
            }
            if (noQueryMatches.size == 1) return noQueryMatches.single()
            if (noQueryMatches.size > 1) {
                noQueryMatches.firstOrNull { pageTitle.isNotBlank() && it.title == pageTitle }?.let { return it }
                return noQueryMatches.first()
            }

            // 5. Host / base-domain match (handles Mobile vs. Desktop mode e.g. m.example.com <-> www.example.com
            //    or country redirects e.g. google.com <-> google.co.in)
            val requestedHost = extractCoreHost(pageUrl)
            if (requestedHost.isNotBlank()) {
                val hostMatches = pages.filter { extractCoreHost(it.url) == requestedHost }
                if (hostMatches.size == 1) return hostMatches.single()
                if (hostMatches.size > 1) {
                    hostMatches.firstOrNull { pageTitle.isNotBlank() && it.title == pageTitle }?.let { return it }
                    return hostMatches.first()
                }
            }
        }

        // 6. Title match
        if (pageTitle.isNotBlank()) {
            val titleMatches = pages.filter {
                it.title.equals(pageTitle, ignoreCase = true) ||
                    it.title.contains(pageTitle, ignoreCase = true) ||
                    pageTitle.contains(it.title, ignoreCase = true)
            }
            if (titleMatches.isNotEmpty()) return titleMatches.first()
        }

        // 7. Upstream Unix Shells fallback (`MainActivity.kt` lines 376-382):
        // Pick the first non-DevTools page target (preferring non-blank loaded pages).
        if (allowFallback) {
            return pages.firstOrNull { it.url.isNotBlank() && it.url != "about:blank" } ?: pages.first()
        }

        return null
    }

    internal fun extractCoreHost(rawUrl: String): String {
        val host = try {
            URI(rawUrl.trim()).host?.lowercase(Locale.ROOT).orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (host.isBlank()) return ""
        return host
            .removePrefix("www.")
            .removePrefix("m.")
            .removePrefix("mobile.")
    }

    /** Normalizes URL-equivalent differences (scheme/host case, default port, trailing slashes, optional fragment). */
    internal fun normalizeTargetUrl(raw: String, stripFragment: Boolean = false): String {
        val value = raw.trim()
        if (value.isBlank()) return ""
        return try {
            val uri = URI(value).normalize()
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return value
            val host = uri.host?.lowercase(Locale.ROOT)
            if (host == null) return "$scheme:${uri.rawSchemeSpecificPart.orEmpty()}"

            val userInfo = uri.rawUserInfo?.let { "$it@" }.orEmpty()
            val port = when {
                scheme == "http" && uri.port == 80 -> -1
                scheme == "https" && uri.port == 443 -> -1
                else -> uri.port
            }
            val authority = userInfo + host + if (port >= 0) ":$port" else ""
            val path = uri.rawPath.orEmpty().trimEnd('/')
            buildString {
                append(scheme).append("://").append(authority).append(path)
                uri.rawQuery?.let { append('?').append(it) }
                if (!stripFragment) {
                    uri.rawFragment?.let { append('#').append(it) }
                }
            }
        } catch (_: Exception) {
            val base = if (stripFragment) value.substringBefore('#') else value
            base.trimEnd('/')
        }
    }

    private fun fetchTargets(): List<CdpTarget> {
        val cdpPorts = ports ?: error("CDP bridge is not started")
        val connection = URL("http://127.0.0.1:${cdpPorts.http}/json?$AUTH_PARAM=$authToken")
            .openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.connectTimeout = 2_500
        connection.readTimeout = 2_500
        connection.requestMethod = "GET"
        connection.setRequestProperty("Accept", "application/json")
        try {
            val status = connection.responseCode
            if (status !in 200..299) throw IllegalStateException("CDP target discovery returned HTTP $status")
            val response = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val array = JSONArray(response)
            return buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val item: JSONObject = array.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    if (id.isBlank()) continue
                    add(
                        CdpTarget(
                            id = id,
                            type = item.optString("type", "page"),
                            title = item.optString("title"),
                            url = item.optString("url")
                        )
                    )
                }
            }
        } finally {
            connection.disconnect()
        }
    }
}
