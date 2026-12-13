package com.swift.browser.developertoolsengine

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

/** Layout modes of the Developer Tools panel. */
enum class DevToolsDockMode { FULLSCREEN, BOTTOM, RIGHT }

/**
 * Displays the real bundled Chromium DevTools frontend imported from Unix Shells.
 * Configured to match Unix Shells' `setupDevToolsWebView()` (`MainActivity.kt` lines 170-198)
 * so ES modules (`devtools_app.js`), dynamic imports, local WebSockets, and `InspectorFrontendHost`
 * execute without artificial interception failures in both Mobile and Desktop tab modes.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun DeveloperToolsPanel(
    frontendUrl: String?,
    errorMessage: String?,
    isFullscreen: Boolean,
    isSideDocked: Boolean,
    onClose: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onToggleSideDock: () -> Unit,
    onReloadPage: (() -> Unit)? = null,
    onRetryConnection: (() -> Unit)? = null,
    extensionPanelContent: (@Composable (DevToolsExtensionPanelDescriptor) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var loadedUrl by remember { mutableStateOf<String?>(null) }
    var frontendWebView by remember { mutableStateOf<WebView?>(null) }
    var frontendReady by remember { mutableStateOf(false) }
    var activeExtensionPanel by remember { mutableStateOf<DevToolsExtensionPanelDescriptor?>(null) }
    val extensionPanels by DevToolsExtensionPanelRegistry.panels.collectAsState()
    val effectiveTargetUrl = activeExtensionPanel?.pageUrl ?: frontendUrl

    Surface(
        modifier = modifier,
        color = Color(0xFF202124),
        contentColor = Color(0xFFE8EAED),
        shape = if (isFullscreen) RoundedCornerShape(0.dp) else RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp),
        tonalElevation = 3.dp
    ) {
        Column(Modifier.fillMaxSize().background(Color(0xFF202124))) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .background(Color(0xFF18191C))
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    if (activeExtensionPanel != null) "EXT: ${activeExtensionPanel!!.title}" else "CHROMIUM DEVTOOLS",
                    color = Color(0xFF8AB4F8),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
                Text(
                    text = when {
                        errorMessage != null -> "• Error"
                        activeExtensionPanel != null -> "• Extension Panel"
                        frontendReady && frontendUrl != null -> "• Connected"
                        frontendUrl != null -> "• Loading…"
                        else -> "• Connecting…"
                    },
                    color = if ((frontendReady || activeExtensionPanel != null) && errorMessage == null) Color(0xFF81C995) else Color(0xFFBDC1C6),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (extensionPanels.isNotEmpty()) {
                    Button(
                        onClick = { activeExtensionPanel = null },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (activeExtensionPanel == null) Color(0xFF8AB4F8) else Color(0xFF303134),
                            contentColor = if (activeExtensionPanel == null) Color(0xFF202124) else Color(0xFFE8EAED)
                        )
                    ) {
                        Text("Inspector", fontSize = 11.sp)
                    }
                    extensionPanels.forEach { extPanel ->
                        val isSelected = activeExtensionPanel?.panelId == extPanel.panelId
                        Button(
                            onClick = { activeExtensionPanel = extPanel },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isSelected) Color(0xFF8AB4F8) else Color(0xFF303134),
                                contentColor = if (isSelected) Color(0xFF202124) else Color(0xFFE8EAED)
                            )
                        ) {
                            Text(extPanel.title, fontSize = 11.sp)
                        }
                    }
                }
                Button(
                    enabled = activeExtensionPanel == null && frontendReady && frontendWebView != null,
                    onClick = {
                        // Upstream Unix Shells Inspect Element trigger (`MainActivity.kt` line 430)
                        frontendWebView?.evaluateJavascript(
                            """
                            (function() {
                                if (window.InspectorFrontendAPI && typeof window.InspectorFrontendAPI.enterInspectElementMode === 'function') {
                                    window.InspectorFrontendAPI.enterInspectElementMode();
                                    return true;
                                }
                                if (window.InspectorFrontendHost && typeof window.InspectorFrontendHost.enterInspectElementMode === 'function') {
                                    window.InspectorFrontendHost.enterInspectElementMode();
                                    return true;
                                }
                                if (window.InspectorFrontendHost && window.InspectorFrontendHost.events && typeof window.InspectorFrontendHost.events.dispatchEventToListeners === 'function') {
                                    window.InspectorFrontendHost.events.dispatchEventToListeners('enterInspectElementMode');
                                    return true;
                                }
                                return false;
                            })();
                            """.trimIndent(),
                            null
                        )
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF303134),
                        contentColor = Color(0xFFE8EAED),
                        disabledContainerColor = Color(0xFF252629),
                        disabledContentColor = Color(0xFF777777)
                    )
                ) {
                    Text("Inspect", fontSize = 11.sp)
                }
                if (onReloadPage != null) {
                    Button(
                        onClick = onReloadPage,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF303134),
                            contentColor = Color(0xFFE8EAED)
                        )
                    ) {
                        Text("Reload Target", fontSize = 11.sp)
                    }
                }
                Button(
                    onClick = onToggleFullscreen,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF303134),
                        contentColor = Color(0xFFE8EAED)
                    )
                ) {
                    Text(if (isFullscreen) "Split View" else "Full Screen", fontSize = 11.sp)
                }
                if (!isFullscreen) {
                    Button(
                        onClick = onToggleSideDock,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF303134),
                            contentColor = Color(0xFFE8EAED)
                        )
                    ) {
                        Text(if (isSideDocked) "Bottom Dock" else "Side Dock", fontSize = 11.sp)
                    }
                }
                Button(
                    onClick = onClose,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF3C4043),
                        contentColor = Color(0xFFE8EAED)
                    )
                ) {
                    Text("Close DevTools", fontSize = 11.sp)
                }
            }

            Box(
                modifier = Modifier.fillMaxSize().weight(1f),
                propagateMinConstraints = true
            ) {
                val currentExtPanel = activeExtensionPanel
                when {
                    currentExtPanel != null && extensionPanelContent != null -> {
                        extensionPanelContent(currentExtPanel)
                    }
                    errorMessage != null -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text("Developer Tools could not connect", color = Color(0xFFF28B82), fontWeight = FontWeight.SemiBold)
                            Text(errorMessage, color = Color(0xFFE8EAED), fontSize = 12.sp)
                            if (onRetryConnection != null) {
                                Button(
                                    onClick = onRetryConnection,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Color(0xFF8AB4F8),
                                        contentColor = Color(0xFF202124)
                                    )
                                ) {
                                    Text("Retry Connection", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                    frontendUrl.isNullOrBlank() -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = Color(0xFF8AB4F8), modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.height(10.dp))
                            Text("Connecting to Swift Browser's active WebView…", color = Color(0xFFBDC1C6), fontSize = 12.sp)
                        }
                    }
                    else -> AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                layoutParams = android.view.ViewGroup.LayoutParams(
                                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                isFocusable = true
                                isFocusableInTouchMode = true
                                setBackgroundColor(AndroidColor.rgb(41, 42, 45))
                                settings.apply {
                                    javaScriptEnabled = true
                                    domStorageEnabled = true
                                    databaseEnabled = true
                                    allowFileAccess = true
                                    allowContentAccess = true
                                    // Use 1:1 CSS viewport so absolute-positioned .root-view fills the real WebView height
                                    useWideViewPort = false
                                    loadWithOverviewMode = false
                                    builtInZoomControls = false
                                    displayZoomControls = false
                                    setSupportZoom(false)
                                    textZoom = 100
                                    @Suppress("DEPRECATION")
                                    allowUniversalAccessFromFileURLs = true
                                    @Suppress("DEPRECATION")
                                    allowFileAccessFromFileURLs = true
                                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                                    cacheMode = WebSettings.LOAD_NO_CACHE
                                }
                                webChromeClient = object : WebChromeClient() {
                                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                                        if (consoleMessage != null) {
                                            Log.d(
                                                "SwiftDevToolsUI",
                                                "DevTools [${consoleMessage.messageLevel()}]: ${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})"
                                            )
                                        }
                                        return true
                                    }
                                }
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView,
                                        request: WebResourceRequest
                                    ): Boolean = false

                                    override fun shouldInterceptRequest(
                                        view: WebView,
                                        request: WebResourceRequest
                                    ): android.webkit.WebResourceResponse? {
                                        val uri = request.url ?: return null
                                        val scheme = uri.scheme?.lowercase() ?: return null
                                        if (scheme != "http" && scheme != "https") return null
                                        val host = uri.host?.lowercase() ?: return null
                                        if (host != "127.0.0.1" && host != "localhost") return null
                                        val path = uri.encodedPath ?: "/"
                                        // Only intercept DevTools frontend static assets; never intercept /json or /devtools/page/ CDP endpoints
                                        if (path.startsWith("/devtools/") || path == "/json" || path.startsWith("/json/")) {
                                            return null
                                        }
                                        val asset = DevToolsServer.openBundledAsset(ctx.applicationContext, path)
                                            ?: return null
                                        val headers = mapOf(
                                            "Access-Control-Allow-Origin" to "*",
                                            "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
                                            "Cache-Control" to "no-store"
                                        )
                                        val encoding = when (asset.bareMimeType) {
                                            "text/html", "application/javascript", "text/css", "application/json", "image/svg+xml" -> "UTF-8"
                                            else -> null
                                        }
                                        return android.webkit.WebResourceResponse(
                                            asset.bareMimeType,
                                            encoding,
                                            200,
                                            "OK",
                                            headers,
                                            asset.stream
                                        )
                                    }

                                    override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                                        frontendReady = false
                                    }

                                    override fun onPageFinished(view: WebView, url: String) {
                                        frontendReady = url.contains("devtools_app.html")
                                    }

                                    override fun onReceivedError(
                                        view: WebView,
                                        request: WebResourceRequest,
                                        error: WebResourceError
                                    ) {
                                        if (request.isForMainFrame) {
                                            Log.e("SwiftDevToolsUI", "DevTools main frame error: ${error.errorCode} ${error.description}")
                                        }
                                    }
                                }
                                val initialTarget = effectiveTargetUrl ?: frontendUrl
                                loadedUrl = initialTarget
                                frontendWebView = this
                                frontendReady = false
                                loadUrl(initialTarget)
                            }
                        },
                        update = { webView ->
                            val target = effectiveTargetUrl ?: frontendUrl
                            if (loadedUrl != target && !target.isNullOrBlank()) {
                                loadedUrl = target
                                frontendReady = false
                                webView.loadUrl(target)
                            }
                        },
                        onRelease = { webView ->
                            try { webView.stopLoading() } catch (_: Exception) { }
                            try { webView.loadUrl("about:blank") } catch (_: Exception) { }
                            try { webView.destroy() } catch (_: Exception) { }
                            if (frontendWebView === webView) frontendWebView = null
                            frontendReady = false
                            loadedUrl = null
                        }
                    )
                }
            }
        }
    }
}
