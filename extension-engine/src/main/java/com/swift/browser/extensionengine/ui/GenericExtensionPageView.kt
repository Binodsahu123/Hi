package com.swift.browser.extensionengine.ui

import android.graphics.Color
import android.net.Uri
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.swift.browser.extensionengine.ExtensionEngineApi

/** Shared WebView host used by popup, side panel, options and other extension HTML surfaces. */
@Composable
fun GenericExtensionPageView(
    extensionId: String,
    pageUrl: String,
    api: ExtensionEngineApi,
    isPrivate: Boolean = false,
    tabId: String? = null,
    uiHost: ExtensionUiHost? = null,
    onPageFinished: ((String) -> Unit)? = null,
    onCloseWindow: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    key(extensionId, pageUrl, isPrivate, tabId) {
        val host = remember(extensionId, pageUrl, isPrivate, tabId, uiHost) {
            uiHost ?: ExtensionUiHost.ExtensionPageHost(
                extensionId = extensionId,
                pageUrl = pageUrl,
                isPrivate = isPrivate,
                tabId = tabId
            )
        }
        val holder = remember { arrayOfNulls<WebView>(1) }
        val pendingFileCallback = remember { arrayOfNulls<ValueCallback<Array<Uri>>>(1) }

        val multiFileLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenMultipleDocuments()
        ) { uris ->
            val callback = pendingFileCallback[0]
            pendingFileCallback[0] = null
            callback?.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
        }

        val singleFileLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument()
        ) { uri ->
            val callback = pendingFileCallback[0]
            pendingFileCallback[0] = null
            callback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        }

        val handleFileChooser: (ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams?) -> Boolean = { callback, params ->
            pendingFileCallback[0]?.onReceiveValue(null)
            pendingFileCallback[0] = callback
            val mimeTypes = params?.acceptTypes
                ?.filter { !it.isNullOrBlank() }
                ?.map { type -> if (type.contains("/")) type else "*/*" }
                ?.distinct()
                ?.takeIf { it.isNotEmpty() }
                ?.toTypedArray()
                ?: arrayOf("*/*")
            val allowMultiple = params?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
            runCatching {
                if (allowMultiple) {
                    multiFileLauncher.launch(mimeTypes)
                } else {
                    singleFileLauncher.launch(mimeTypes)
                }
                true
            }.getOrElse {
                pendingFileCallback[0] = null
                false
            }
        }

        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    layoutParams = android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    holder[0] = this
                    // Use an opaque white surface before first paint so Compose dialogs never
                    // show a black/uninitialized texture behind extension popups.
                    setBackgroundColor(Color.WHITE)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    onResume()
                    resumeTimers()
                    host.loadSurface(
                        webView = this,
                        api = api,
                        onPageFinished = onPageFinished,
                        onCloseWindow = onCloseWindow,
                        onFileChooserRequest = handleFileChooser
                    )
                }
            },
            update = { webView ->
                webView.onResume()
            },
            modifier = modifier
        )

        DisposableEffect(Unit) {
            onDispose {
                pendingFileCallback[0]?.onReceiveValue(null)
                pendingFileCallback[0] = null
                holder[0]?.let { webView ->
                    host.dispose(webView)
                    holder[0] = null
                }
            }
        }
    }
}
