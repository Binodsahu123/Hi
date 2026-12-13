package com.swift.browser.extensionengine

import android.content.Context
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import androidx.webkit.JavaScriptReplyProxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

interface BrowserDelegate {
    fun queryTabs(queryInfo: JSONObject): JSONArray
    fun createTab(url: String, active: Boolean)
    fun removeTab(tabId: String)
    fun reloadTab(tabId: String)
    fun updateTab(tabId: String, url: String)
    fun showNotification(title: String, message: String)
    fun downloadFile(url: String, filename: String?)
    fun getActiveTabId(): String?
    /** Returns the canonical tab WebView when the browser host exposes one. */
    fun getWebView(tabId: String): WebView? = null
    fun executeScriptOnTab(tabId: String, code: String, callback: (String?) -> Unit)
    /** Provider-native frame/world-aware execution. Implementations should use a real isolated
     * execution world where available and return one result per selected frame. */
    fun executeExtensionScript(
        extensionId: String,
        target: ScriptExecutionTarget,
        code: String,
        isFunction: Boolean,
        argsJson: String,
        callback: (JSONArray?, String?) -> Unit
    ) {
        callback(null, "SCRIPTING_TARGETED_EXECUTION_UNSUPPORTED")
    }
    fun checkExtensionPermission(extensionId: String, permission: String, callback: (Boolean) -> Unit)
}

class RuntimeBridge(
    val context: Context,
    val webView: WebView?,
    val storageManager: StorageManager,
    val storageBackend: ExtensionStorageBackend,
    val messageBus: MessageBus,
    val delegate: BrowserDelegate?,
    val backgroundScriptManager: BackgroundScriptManager? = null,
    val eventManager: EventManager,
    val tabId: String? = null,
    val frameId: Int? = null,
    /** Browser-owned document identity captured at bridge creation. */
    val documentId: String? = null,
    val portManager: PortManager? = null,
    val tabBridge: TabBridge? = null,
    val registry: ExtensionRegistry,
    val permissionManager: PermissionManager,
    val isPrivate: Boolean = false,
    val privateSessionId: String? = null,
    val permissionsAdapter: ExtensionPermissionAdapter,
    val dnrAdapter: ExtensionDnrAdapter,
    val webRequestAdapter: ExtensionWebRequestAdapter,
    val scriptingAdapter: ExtensionScriptingAdapter,
    val actionAdapter: ExtensionActionAdapter,
    val contextMenusAdapter: ExtensionContextMenusAdapter,
    val commandsAdapter: ExtensionCommandsAdapter,
    val omniboxAdapter: ExtensionOmniboxAdapter,
    val sidePanelAdapter: ExtensionSidePanelAdapter,
    val managementAdapter: ExtensionManagementAdapter,
    val topSitesAdapter: ExtensionTopSitesAdapter,
    val idleAdapter: ExtensionIdleAdapter,
    val ttsAdapter: ExtensionTtsAdapter,
    val searchAdapter: ExtensionSearchAdapter,
    val alarmsAdapter: ExtensionAlarmsAdapter,
    val systemAdapter: ExtensionSystemAdapter,
    val notificationsAdapter: ExtensionNotificationsAdapter,
    /** Canonical browser-core services shared with the browser UI. */
    val coreServices: BrowserCoreServices,
    val webNavigationAdapter: ExtensionWebNavigationAdapter,
    val tabsAdapter: ExtensionTabsAdapter,
    val windowsAdapter: ExtensionWindowsAdapter,
    val tabGroupsAdapter: ExtensionTabGroupsAdapter,
    val sessionsAdapter: ExtensionSessionsAdapter,
    val cookieAdapter: ExtensionCookieAdapter,
    val bookmarksAdapter: ExtensionBookmarksAdapter,
    val historyAdapter: ExtensionHistoryAdapter,
    val downloadsAdapter: ExtensionDownloadsAdapter,
    val browsingDataAdapter: ExtensionBrowsingDataAdapter,
    val privacyAdapter: ExtensionPrivacyAdapter,
    val contentSettingsAdapter: ExtensionContentSettingsAdapter,
    val offscreenAdapter: ExtensionOffscreenAdapter,
    val userScriptsAdapter: ExtensionUserScriptsAdapter,
    val powerAdapter: ExtensionPowerAdapter,
    val debuggerAdapter: com.swift.browser.extensionengine.chromedebugger.ChromeDebuggerAdapter? = null,
    val serviceWorkerEventDispatcher: ServiceWorkerEventDispatcher? = null,
    val messageRouter: ExtensionMessageRouter? = null,
    val contextTypeOverride: ExtensionContextType? = null,
    val forcedOwnExtensionId: String? = null,
    val serviceWorkerRegistry: ServiceWorkerRegistry? = null,
    val serviceWorkerWakeController: ServiceWorkerWakeController? = null,
    val onReloadRequested: ((String) -> Unit)? = null
) : MessageListener, PortConnectionListener {

    companion object {
        private const val MAX_FETCH_RESPONSE_BYTES = 10 * 1024 * 1024 // 10 MB safety cap

        private val sharedFetchClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }
    }

    private val bridgeScope = CoroutineScope(
        Dispatchers.IO + SupervisorJob() + kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
            android.util.Log.e("RuntimeBridge", "Uncaught coroutine exception in RuntimeBridge", t)
        }
    )
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile
    private var cachedWebViewUrl: String? = null
    @Volatile
    private var cachedOwnExtensionId: String? = forcedOwnExtensionId?.trim()?.takeIf { it.isNotBlank() }
    /** Optional per-extension isolated-world reply proxies for dispatching events/messages into isolated worlds. */
    private val extensionWorldProxies = ConcurrentHashMap<String, JavaScriptReplyProxy>()

    fun updateCurrentUrl(url: String?) {
        if (!url.isNullOrBlank()) {
            cachedWebViewUrl = url
            if (cachedOwnExtensionId == null) {
                cachedOwnExtensionId = com.swift.browser.extensionengine.origin.ExtensionUrl
                    .parseExtensionUrl(url)?.extensionId
            }
        }
    }

    fun registerWorldReplyProxy(extensionId: String, proxy: JavaScriptReplyProxy) {
        val cleanId = extensionId.lowercase().trim()
        if (cleanId.isNotBlank()) {
            extensionWorldProxies[cleanId] = proxy
        }
    }

    fun clearWorldReplyProxies() {
        extensionWorldProxies.clear()
    }

    fun dispose() {
        bridgeScope.cancel()
        pendingBridgeRequests.clear()
        messageBus.unregisterListener(this)
        messageBus.unregisterPortListener(this)
        extensionWorldProxies.clear()
    }

    private fun safeWebViewUrl(): String? {
        val view = webView ?: return cachedWebViewUrl
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            val live = runCatching { view.url }.getOrNull()
            if (!live.isNullOrBlank()) {
                cachedWebViewUrl = live
            }
            return live ?: cachedWebViewUrl
        }
        return cachedWebViewUrl
    }

    private suspend fun resolveWebViewUrl(): String? {
        cachedWebViewUrl?.takeIf { it.isNotBlank() }?.let { return it }
        val view = webView ?: return null
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            return safeWebViewUrl()
        }
        val live = withContext(Dispatchers.Main.immediate) {
            runCatching { view.url }.getOrNull()
        }
        if (!live.isNullOrBlank()) {
            updateCurrentUrl(live)
        }
        return live ?: cachedWebViewUrl
    }

    private data class PendingBridgeRequest(
        val tabId: String?,
        val frameId: Int,
        val documentId: String?,
        val replyProxy: JavaScriptReplyProxy? = null
    )
    private val pendingBridgeRequests = ConcurrentHashMap<String, PendingBridgeRequest>()

    val jsEventRegistry = ExtensionJsEventRegistry(eventManager, webRequestAdapter, registry)

    val jsRouter = ExtensionJsBridgeRouter(
        registry = registry,
        permissionAdapter = permissionsAdapter,
        storageBackend = storageBackend,
        messageBus = messageBus,
        eventManager = eventManager,
        tabsAdapter = tabsAdapter,
        windowsAdapter = windowsAdapter,
        tabGroupsAdapter = tabGroupsAdapter,
        sessionsAdapter = sessionsAdapter,
        cookieAdapter = cookieAdapter,
        bookmarksAdapter = bookmarksAdapter,
        historyAdapter = historyAdapter,
        downloadsAdapter = downloadsAdapter,
        dnrAdapter = dnrAdapter,
        webRequestAdapter = webRequestAdapter,
        scriptingAdapter = scriptingAdapter,
        actionAdapter = actionAdapter,
        contextMenusAdapter = contextMenusAdapter,
        commandsAdapter = commandsAdapter,
        omniboxAdapter = omniboxAdapter,
        sidePanelAdapter = sidePanelAdapter,
        managementAdapter = managementAdapter,
        topSitesAdapter = topSitesAdapter,
        idleAdapter = idleAdapter,
        ttsAdapter = ttsAdapter,
        searchAdapter = searchAdapter,
        alarmsAdapter = alarmsAdapter,
        systemAdapter = systemAdapter,
        notificationsAdapter = notificationsAdapter,
        browsingDataAdapter = browsingDataAdapter,
        context = context,
        delegate = delegate,
        webNavigationAdapter = webNavigationAdapter,
        privacyAdapter = privacyAdapter,
        contentSettingsAdapter = contentSettingsAdapter,
        offscreenAdapter = offscreenAdapter,
        userScriptsAdapter = userScriptsAdapter,
        powerAdapter = powerAdapter,
        debuggerAdapter = debuggerAdapter,
        serviceWorkerRegistry = serviceWorkerRegistry,
        onReloadRequested = onReloadRequested
    )

    var onWorkerCrash: ((String, String) -> Unit)? = null

    init {
        permissionsAdapter.setRegistry(registry)
        permissionsAdapter.setEventManager(eventManager)
        alarmsAdapter.serviceWorkerEventDispatcher = serviceWorkerEventDispatcher
        messageBus.registerListener(this)
        messageBus.registerPortListener(this)
        scriptingAdapter.setFrameTargetRegistry(webNavigationAdapter.stateMachine)
    }

    fun buildSender(extensionId: String, resolvedUrl: String? = null): ExtensionSender {
        val url = resolvedUrl ?: safeWebViewUrl()
        val isExtUrl = com.swift.browser.extensionengine.origin.ExtensionUrl.isExtensionUrl(url)
        val contextType = contextTypeOverride ?: when {
            isExtUrl -> {
                val lower = (url ?: "").lowercase()
                when {
                    lower.contains("popup") -> ExtensionContextType.POPUP
                    lower.contains("options") -> ExtensionContextType.OPTIONS
                    lower.contains("sidepanel") || lower.contains("side_panel") -> ExtensionContextType.SIDE_PANEL
                    lower.contains("devtools") -> ExtensionContextType.DEVTOOLS
                    lower.contains("background") -> ExtensionContextType.BACKGROUND
                    else -> ExtensionContextType.EXTENSION_PAGE
                }
            }
            tabId != null -> ExtensionContextType.CONTENT_SCRIPT
            else -> ExtensionContextType.WEB_PAGE
        }
        val origin = if (url != null && url.startsWith("http")) {
            val uri = android.net.Uri.parse(url)
            "${uri.scheme}://${uri.host}${if (uri.port > 0 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""}"
        } else url

        val effectiveTabId = when (contextType) {
            ExtensionContextType.SERVICE_WORKER,
            ExtensionContextType.BACKGROUND,
            ExtensionContextType.OFFSCREEN_DOCUMENT -> null
            ExtensionContextType.POPUP,
            ExtensionContextType.OPTIONS,
            ExtensionContextType.SIDE_PANEL,
            ExtensionContextType.DEVTOOLS,
            ExtensionContextType.EXTENSION_PAGE -> tabId
            else -> tabId ?: delegate?.getActiveTabId()
        }

        val effectiveFrameId = frameId ?: 0
        val effectiveDocumentId = documentId ?: effectiveTabId?.let { id ->
            webNavigationAdapter.stateMachine.getFrameIdentity(id, effectiveFrameId)?.documentId
        }
        return ExtensionSender(
            extensionId = extensionId,
            tabId = effectiveTabId,
            windowId = null,
            frameId = effectiveFrameId,
            documentId = effectiveDocumentId,
            url = url,
            origin = origin,
            contextType = contextType,
            isPrivate = isPrivate,
            privateSessionId = privateSessionId
        )
    }

    private fun validateCaller(extensionId: String, resolvedUrl: String? = null): Boolean {
        val cleanId = extensionId.lowercase().trim()
        if (cleanId.isBlank()) return false

        val ext = registry.getExtension(cleanId) ?: return false
        if (!registry.isExtensionEnabled(cleanId)) return false

        if (isPrivate && !permissionsAdapter.isAllowedInPrivate(cleanId)) {
            return false
        }

        // If this bridge is bound directly to an extension UI surface (Popup, Options, SidePanel, Background)
        if (ownExtensionId != null && ownExtensionId.equals(cleanId, ignoreCase = true)) {
            return true
        }

        // Native service workers intentionally have no WebView. Their caller
        // identity is established by the execution backend, so require extension
        // registration/enablement above but do not demand a page URL or host permission.
        if (webView == null && (contextTypeOverride == ExtensionContextType.SERVICE_WORKER ||
                    contextTypeOverride == ExtensionContextType.BACKGROUND)) {
            return true
        }

        val url = resolvedUrl ?: safeWebViewUrl()
        if (url.isNullOrBlank() || url == "about:blank") {
            // When document is starting or within an extension context
            if (contextTypeOverride != null && contextTypeOverride != ExtensionContextType.WEB_PAGE) {
                return true
            }
            return false
        }

        val lowerUrl = url.lowercase().trim()
        if (lowerUrl.startsWith("file://") || lowerUrl.startsWith("content://")) {
            return false
        }

        val urlResult = com.swift.browser.extensionengine.origin.ExtensionUrl.parseExtensionUrl(url)
        if (urlResult != null && urlResult.extensionId.equals(cleanId, ignoreCase = true)) {
            if (urlResult.isSandbox || com.swift.browser.extensionengine.origin.ExtensionOriginValidator.validate(
                    extensionId = cleanId,
                    urlStr = url,
                    expectedContext = com.swift.browser.extensionengine.security.ExtensionPageType.EXTENSION_PAGE,
                    isPrivate = isPrivate,
                    registry = registry,
                    permissionManager = permissionManager
                ) == com.swift.browser.extensionengine.origin.ExtensionOriginValidator.ValidationResult.SANDBOX_PAGE_ISOLATED
            ) {
                return false
            }
            return true
        }

        if (permissionManager.hasHostPermission(cleanId, ext.hostPermissions, ext.permissions, url)) {
            return true
        }
        // In MV2/MV3, content scripts matched by manifest content_scripts[].matches automatically
        // have access to runtime/storage/i18n APIs on that page without duplicating host_permissions.
        if (ext.contentScripts.any { it.matchesUrl(url) }) {
            return true
        }
        return false
    }


    /** Entry point used by the origin-scoped WebMessage transport. */
    fun postWebMessage(
        payloadJsonStr: String,
        callbackId: String = "",
        replyProxy: JavaScriptReplyProxy? = null
    ) {
        postMessageInternal(payloadJsonStr, callbackId, replyProxy)
    }

    @JavascriptInterface
    fun postMessage(payloadJsonStr: String, callbackId: String) {
        postMessageInternal(payloadJsonStr, callbackId, null)
    }

    @JavascriptInterface
    fun postMessage(
        payloadJsonStr: String,
        callbackId: String,
        replyProxy: JavaScriptReplyProxy?
    ) {
        postMessageInternal(payloadJsonStr, callbackId, replyProxy)
    }

    private fun postMessageInternal(
        payloadJsonStr: String,
        callbackId: String,
        replyProxy: JavaScriptReplyProxy?
    ) {
        val root = try {
            JSONObject(payloadJsonStr)
        } catch (e: Exception) {
            return
        }

        val api = root.optString("api", "")
        val extensionId = root.optString("extensionId", "")
        val args = root.optJSONArray("args") ?: JSONArray()
        val runtimeGenerationId = root.optString("runtimeGenerationId", "gen1")
        if (replyProxy != null && extensionId.isNotBlank()) {
            registerWorldReplyProxy(extensionId, replyProxy)
        }

        val startTime = System.currentTimeMillis()
        val extName = registry.getExtension(extensionId)?.name ?: extensionId

        bridgeScope.launch {
            val resolvedUrl = resolveWebViewUrl()
            if (callbackId.isNotBlank()) {
                val requestSender = buildSender(extensionId, resolvedUrl)
                pendingBridgeRequests[callbackId] = PendingBridgeRequest(
                    requestSender.tabId, requestSender.frameId ?: 0, requestSender.documentId, replyProxy
                )
            }
            try {
                if (!validateCaller(extensionId, resolvedUrl)) {
                    val errMsg = "SecurityError: Invalid execution context or missing host permission for extension '$extensionId'."
                    ExtensionDebuggerEngine.instance.recordEvent(
                        ExtensionDiagnosticEvent(
                            timestamp = startTime,
                            extensionId = extensionId,
                            extensionName = extName,
                            context = (contextTypeOverride ?: ExtensionContextType.CONTENT_SCRIPT).name,
                            tabId = tabId?.toIntOrNull(),
                            frameId = frameId,
                            apiOrEventName = api,
                            category = if (api.startsWith("permissions.")) "PERMISSION" else "API",
                            level = "ERROR",
                            latencyMs = System.currentTimeMillis() - startTime,
                            success = false,
                            errorMessage = errMsg
                        )
                    )
                    sendErrorResponse(callbackId, errMsg)
                    return@launch
                }
                handleApiCall(api, extensionId, args, callbackId, runtimeGenerationId)
                
                ExtensionDebuggerEngine.instance.recordEvent(
                    ExtensionDiagnosticEvent(
                        timestamp = startTime,
                        extensionId = extensionId,
                        extensionName = extName,
                        context = (contextTypeOverride ?: ExtensionContextType.CONTENT_SCRIPT).name,
                        tabId = tabId?.toIntOrNull(),
                        frameId = frameId,
                        apiOrEventName = api,
                        category = when {
                            api.startsWith("storage.") -> "STORAGE"
                            api.startsWith("cookies.") -> "STORAGE"
                            api.startsWith("declarativeNetRequest.") || api.startsWith("webRequest.") -> "NETWORK"
                            api.startsWith("scripting.") -> "CONTENT_SCRIPT"
                            else -> "API"
                        },
                        level = "INFO",
                        latencyMs = System.currentTimeMillis() - startTime,
                        success = true,
                        details = "Args count: ${args.length()}"
                    )
                )
            } catch (e: Exception) {
                e.printStackTrace()
                val errStr = e.localizedMessage ?: e.toString()
                ExtensionDebuggerEngine.instance.recordEvent(
                    ExtensionDiagnosticEvent(
                        timestamp = startTime,
                        extensionId = extensionId,
                        extensionName = extName,
                        context = (contextTypeOverride ?: ExtensionContextType.CONTENT_SCRIPT).name,
                        tabId = tabId?.toIntOrNull(),
                        frameId = frameId,
                        apiOrEventName = api,
                        category = "EXCEPTION",
                        level = "ERROR",
                        latencyMs = System.currentTimeMillis() - startTime,
                        success = false,
                        errorMessage = errStr
                    )
                )
                sendErrorResponse(callbackId, errStr)
            }
        }
    }

    private suspend fun handleApiCall(
        api: String,
        extensionId: String,
        args: JSONArray,
        callbackId: String,
        runtimeGenerationId: String
    ) {
        val sender = buildSender(extensionId)
        if (sender.contextType == ExtensionContextType.SERVICE_WORKER ||
            contextTypeOverride == ExtensionContextType.SERVICE_WORKER
        ) {
            serviceWorkerRegistry?.getWorker(extensionId)?.let { worker ->
                worker.lastActiveTimestamp = System.currentTimeMillis()
            }
        }

        when (api) {
            "event.addListener" -> {
                val eventName = args.optString(0, "")
                val listenerId = args.optString(1, "")
                val filter = args.optJSONObject(2)
                val extraSpec = args.optJSONArray(3)
                jsEventRegistry.addListener(
                    extensionId = extensionId,
                    runtimeGenerationId = runtimeGenerationId,
                    eventName = eventName,
                    listenerId = listenerId,
                    filter = filter,
                    extraInfoSpec = extraSpec,
                    isBackgroundContext = isBackgroundExecutionContext(extensionId)
                )
                sendSuccessResponse(callbackId, JSONObject().put("status", "added"))
            }
            "event.removeListener" -> {
                val eventName = args.optString(0, "")
                val listenerId = args.optString(1, "")
                jsEventRegistry.removeListener(extensionId, eventName, listenerId)
                sendSuccessResponse(callbackId, JSONObject().put("status", "removed"))
            }
            "runtime.sendMessage" -> {
                val targetExtId = if (args.length() > 1 && args.opt(0) is String) args.optString(0) else extensionId
                val rawMsg = if (args.length() > 1 && args.opt(0) is String) args.opt(1) else args.opt(0)
                val message = if (rawMsg is JSONObject) rawMsg else JSONObject().put("__is_wrapped__", true).put("value", rawMsg)

                val router = messageRouter
                if (router != null) {
                    router.handleSendMessage(
                        sender = sender,
                        targetExtensionId = targetExtId,
                        payload = message,
                        callbackId = callbackId,
                        expectsResponse = callbackId.isNotBlank()
                    ) { response, error ->
                        if (error != null) {
                            sendErrorResponse(callbackId, error)
                        } else {
                            sendSuccessResponse(callbackId, response ?: JSONObject())
                        }
                    }
                } else {
                    messageBus.broadcastMessage(sender, message, callbackId)
                }
            }
            "runtime.response", "runtime.sendResponse" -> {
                val targetCallbackId = if (args.length() > 2) args.optString(1, "") else args.optString(0, "")
                val responseData = if (args.length() > 2) (args.opt(2) ?: JSONObject()) else (args.opt(1) ?: JSONObject())
                val router = messageRouter
                if (router != null) {
                    router.handleSendResponse(extensionId, targetCallbackId, responseData)
                }
                messageBus.broadcastResponse(extensionId, targetCallbackId, responseData)
                sendSuccessResponse(callbackId, JSONObject().put("status", "ok"))
            }
            "tabs.sendMessage" -> {
                val targetTabIdRaw = args.opt(0)
                val rawMsg = args.opt(1)
                val message = if (rawMsg is JSONObject) rawMsg else JSONObject().put("__is_wrapped__", true).put("value", rawMsg)
                val targetTabId = TabIdMapper.getUuidFromString(targetTabIdRaw?.toString() ?: "")

                val router = messageRouter
                if (router != null) {
                    val options = (args.opt(2) as? JSONObject)
                    val targetFrameId = try {
                        options?.optInt("frameId", -1)?.takeIf { it >= 0 }
                    } catch (_: Exception) { null }
                    val targetDocumentId = options?.optString("documentId", null)?.trim()?.takeIf { !it.isNullOrBlank() }
                    if (targetFrameId != null && targetDocumentId != null) {
                        sendErrorResponse(callbackId, "TAB_MESSAGE_TARGET_CONFLICT")
                        return
                    }
                    router.handleSendMessage(
                        sender = sender,
                        targetExtensionId = extensionId,
                        payload = message,
                        callbackId = callbackId,
                        expectsResponse = callbackId.isNotBlank(),
                        targetTabId = targetTabId,
                        targetFrameId = targetFrameId,
                        targetDocumentId = targetDocumentId
                    ) { response, error ->
                        if (error != null) {
                            sendErrorResponse(callbackId, error)
                        } else {
                            sendSuccessResponse(callbackId, response ?: JSONObject())
                        }
                    }
                } else {
                    messageBus.broadcastMessage(sender, message, callbackId, targetTabId)
                }
            }
            "runtime.portConnect", "tabs.connect" -> {
                val targetExtId = if (api == "tabs.connect") extensionId else args.optString(0, extensionId)
                val channelId = args.optString(1, "")
                val portName = args.optString(2, "")
                val targetTabId = if (api == "tabs.connect") TabIdMapper.getUuidFromString(args.optString(0, "")) else null
                val targetFrameId = if (api == "tabs.connect") args.optInt(3, -1).takeIf { it >= 0 } else null
                val targetDocumentId = if (api == "tabs.connect") args.optString(4, "").trim().ifBlank { null } else null
                if (api == "tabs.connect" && targetFrameId != null && !targetDocumentId.isNullOrBlank()) {
                    sendErrorResponse(callbackId, "INVALID_TARGET: frameId and documentId are mutually exclusive.")
                    return
                }
                val targetContext = if (api == "tabs.connect") {
                    ExtensionContextType.CONTENT_SCRIPT
                } else {
                    val target = registry.getExtension(targetExtId)
                    if (target?.isServiceWorker == true) ExtensionContextType.SERVICE_WORKER else ExtensionContextType.BACKGROUND
                }

                if (portManager != null) {
                    if (targetExtId.isBlank() || registry.getExtension(targetExtId) == null || !registry.isExtensionEnabled(targetExtId)) {
                        sendErrorResponse(callbackId, MessagingError.EXTENSION_NOT_FOUND)
                        return
                    }
                    if (!sender.extensionId.equals(targetExtId, ignoreCase = true)) {
                        val allowed = messageRouter?.checkExternallyConnectable(sender, targetExtId) == true
                        if (!allowed) {
                            sendErrorResponse(callbackId, MessagingError.EXTERNAL_CONNECTION_DENIED)
                            return
                        }
                    }
                    val isServiceWorkerTarget = targetContext == ExtensionContextType.SERVICE_WORKER
                    val isMv2BackgroundTarget = targetContext == ExtensionContextType.BACKGROUND &&
                        registry.getExtension(targetExtId)?.manifestVersion == 2

                    val connectNow = {
                        val targetWorker = if (isServiceWorkerTarget) serviceWorkerRegistry?.getWorker(targetExtId) else null
                        val workerAlreadyRunning = targetWorker?.state == ServiceWorkerState.RUNNING
                        portManager.connect(
                            extensionId = targetExtId,
                            channelId = channelId,
                            portName = portName,
                            senderId = sender.extensionId,
                            sender = sender,
                            tabId = sender.tabId,
                            frameId = sender.frameId,
                            targetContextType = targetContext,
                            targetTabId = targetTabId,
                            targetFrameId = targetFrameId,
                            targetDocumentId = targetDocumentId,
                            emitConnect = !isServiceWorkerTarget
                        )
                        if (isServiceWorkerTarget && !workerAlreadyRunning) {
                            // Clear pre-wake generation so waking a dormant MV3 worker (N -> N+1)
                            // never disconnects the newly opened port before onConnect is delivered.
                            portManager.registry.get(channelId)?.runtimeGenerationId = null
                        }
                        if (isServiceWorkerTarget) {
                            val dispatcher = serviceWorkerEventDispatcher
                            if (dispatcher != null) {
                                dispatcher.dispatchPortConnectEvent(
                                    extensionId = targetExtId,
                                    channelId = channelId,
                                    portName = portName,
                                    senderId = sender.extensionId,
                                    sender = sender,
                                    isPrivate = sender.isPrivate
                                ) { delivered ->
                                    if (delivered) {
                                        val activeGen = serviceWorkerRegistry?.getWorkerGeneration(targetExtId) ?: 0
                                        if (activeGen > 0) {
                                            portManager.updateRuntimeGeneration(channelId, activeGen)
                                        }
                                    } else {
                                        portManager.disconnect(channelId)
                                    }
                                }
                            }
                        }
                        backgroundScriptManager?.notifyPortActivityChanged(
                            targetExtId, sender.isPrivate, sender.privateSessionId
                        )
                        sendSuccessResponse(callbackId, JSONObject().put("status", "connected"))
                    }

                    if (isMv2BackgroundTarget && backgroundScriptManager != null) {
                        backgroundScriptManager.wakeForMessage(
                            extensionId = targetExtId,
                            bootstrapScript = "",
                            isPrivate = sender.isPrivate,
                            privateSessionId = sender.privateSessionId,
                            permissionManager = permissionManager
                        ) { success ->
                            if (success) connectNow()
                            else sendErrorResponse(callbackId, MessagingError.MESSAGE_TARGET_UNAVAILABLE)
                        }
                    } else {
                        connectNow()
                    }
                }
            }
            "runtime.portPostMessage" -> {
                val channelId = args.optString(0, "")
                val rawMsg = args.opt(1)
                val message = if (rawMsg is JSONObject) rawMsg else JSONObject().put("__is_wrapped__", true).put("value", rawMsg)

                if (portManager != null) {
                    val conn = portManager.registry.get(channelId)
                    val targetIsServiceWorker = conn != null &&
                        conn.targetContextType == ExtensionContextType.SERVICE_WORKER &&
                        sender.contextType != ExtensionContextType.SERVICE_WORKER
                    val targetWorker = if (targetIsServiceWorker && conn != null) {
                        serviceWorkerRegistry?.getWorker(conn.targetId)
                    } else null
                    val shouldQueueForWorker = targetIsServiceWorker &&
                        serviceWorkerEventDispatcher != null &&
                        targetWorker != null &&
                        (targetWorker.state != ServiceWorkerState.RUNNING || targetWorker.pendingEvents.isNotEmpty())

                    if (shouldQueueForWorker && conn != null) {
                        serviceWorkerEventDispatcher.dispatchPortMessageEvent(
                            extensionId = conn.targetId,
                            channelId = channelId,
                            message = message,
                            isPrivate = sender.isPrivate
                        )
                    } else {
                        portManager.postMessage(
                            channelId = channelId,
                            message = message,
                            senderExtensionId = sender.extensionId,
                            senderContextType = sender.contextType,
                            senderTabId = sender.tabId,
                            senderFrameId = sender.frameId
                        )
                    }
                }
                sendSuccessResponse(callbackId, JSONObject().put("status", "sent"))
            }
            "runtime.portDisconnect" -> {
                val channelId = args.optString(0, "")
                if (portManager != null) {
                    val connection = portManager.registry.get(channelId)
                    val targetIsServiceWorker = connection != null &&
                        connection.targetContextType == ExtensionContextType.SERVICE_WORKER &&
                        sender.contextType != ExtensionContextType.SERVICE_WORKER
                    val targetWorker = if (targetIsServiceWorker && connection != null) {
                        serviceWorkerRegistry?.getWorker(connection.targetId)
                    } else null
                    val shouldQueueDisconnect = targetIsServiceWorker &&
                        serviceWorkerEventDispatcher != null &&
                        targetWorker != null &&
                        (targetWorker.state != ServiceWorkerState.RUNNING || targetWorker.pendingEvents.isNotEmpty())
                    portManager.disconnect(
                        channelId = channelId,
                        senderExtensionId = sender.extensionId,
                        senderContextType = sender.contextType,
                        senderTabId = sender.tabId,
                        senderFrameId = sender.frameId
                    )
                    if (shouldQueueDisconnect && connection != null) {
                        serviceWorkerEventDispatcher.dispatchPortDisconnectEvent(
                            extensionId = connection.targetId,
                            channelId = channelId,
                            isPrivate = sender.isPrivate
                        )
                    }
                    connection?.targetId?.let { targetId ->
                        if (registry.getExtension(targetId)?.manifestVersion == 2) {
                            backgroundScriptManager?.notifyPortActivityChanged(
                                targetId, sender.isPrivate, sender.privateSessionId
                            )
                        }
                    }
                }
                sendSuccessResponse(callbackId, JSONObject().put("status", "disconnected"))
            }
            "runtime.getBackgroundPage" -> {
                val ext = registry.getExtension(extensionId)
                if (ext == null || ext.manifestVersion != 2 || ext.backgroundScripts.isEmpty() && ext.backgroundSpec.page.isBlank()) {
                    sendErrorResponse(callbackId, "BACKGROUND_PAGE_UNAVAILABLE")
                    return
                }
                val manager = backgroundScriptManager
                if (manager == null) {
                    sendErrorResponse(callbackId, "BACKGROUND_PAGE_UNAVAILABLE")
                    return
                }
                manager.wakeForMessage(
                    extensionId = extensionId,
                    bootstrapScript = "",
                    isPrivate = isPrivate,
                    privateSessionId = privateSessionId,
                    permissionManager = permissionManager
                ) { ready ->
                    if (ready) {
                        sendSuccessResponse(
                            callbackId,
                            JSONObject().apply {
                                put("available", true)
                                put("extensionId", extensionId)
                                put("url", "chrome-extension://$extensionId/")
                            }
                        )
                    } else {
                        sendErrorResponse(callbackId, "BACKGROUND_PAGE_UNAVAILABLE")
                    }
                }
            }
            "runtime.backgroundPageCall" -> {
                val manager = backgroundScriptManager
                val functionName = args.optString(0, "")
                val callArgs = args.optJSONArray(1) ?: JSONArray()
                if (manager == null) {
                    sendErrorResponse(callbackId, "BACKGROUND_PAGE_UNAVAILABLE")
                    return
                }
                manager.invokeBackgroundFunction(
                    extensionId = extensionId,
                    functionName = functionName,
                    args = callArgs,
                    isPrivate = isPrivate,
                    privateSessionId = privateSessionId
                ) { ok, value, error ->
                    if (ok) sendSuccessResponse(callbackId, value ?: JSONObject.NULL)
                    else sendErrorResponse(callbackId, error ?: "BACKGROUND_PAGE_UNAVAILABLE")
                }
            }
            "runtime.swReady" -> {
                sendSuccessResponse(callbackId, JSONObject().put("status", "ready"))
            }
            "runtime.swFailed" -> {
                val reason = args.optString(0, "Service worker startup failed")
                onWorkerCrash?.invoke(extensionId, reason)
                sendSuccessResponse(callbackId, JSONObject().put("status", "failed"))
            }
            "runtime.reportCrash" -> {
                val reason = args.optString(0, "unknown")
                onWorkerCrash?.invoke(extensionId, reason)
                sendSuccessResponse(callbackId, JSONObject().put("status", "reported"))
            }
            "runtime.keepalive" -> {
                val action = args.optString(0, "").trim()
                val handle = args.optString(1, "").ifBlank { "ka_${System.currentTimeMillis()}" }
                val timeoutMs = args.optLong(2, 30_000L).coerceIn(1_000L, 120_000L)
                val worker = serviceWorkerRegistry?.getWorker(extensionId)
                when (action) {
                    "startWaitUntil", "startKeepalive", "startMessageResponse", "start" -> {
                        serviceWorkerRegistry?.addTimedKeepalive(
                            id = extensionId,
                            reasonType = action.uppercase(),
                            handle = handle,
                            timeoutMs = timeoutMs,
                            owner = "sw-js"
                        )
                    }
                    "endWaitUntil", "endKeepalive", "endMessageResponse", "end" -> {
                        worker?.removeKeepalive(handle)
                    }
                    "ping" -> {
                        worker?.lastActiveTimestamp = System.currentTimeMillis()
                    }
                }
                sendSuccessResponse(callbackId, JSONObject().put("status", "ok"))
            }
            "runtime.fetch" -> {
                val spec = args.optJSONObject(0)
                if (spec == null) {
                    sendErrorResponse(callbackId, "INVALID_FETCH_REQUEST")
                    return
                }
                val result = executePrivilegedExtensionFetch(extensionId, sender, spec)
                if (result.first != null) {
                    sendSuccessResponse(callbackId, result.first!!)
                } else {
                    sendErrorResponse(callbackId, result.second ?: "FETCH_FAILED")
                }
            }
            else -> {
                val result = jsRouter.handleCall(sender, api, args, isPrivate, privateSessionId)
                if (result != null) {
                    sendSuccessResponse(callbackId, result)
                } else {
                    sendSuccessResponse(callbackId, JSONObject().put("status", "success"))
                }
            }
        }
    }

    private fun isBackgroundExecutionContext(extensionId: String): Boolean {
        val override = contextTypeOverride
            ?: (webView?.tag as? ExtensionContextType)
        if (override == ExtensionContextType.BACKGROUND || override == ExtensionContextType.SERVICE_WORKER) return true
        val own = ownExtensionId
        return own != null && own.equals(extensionId, ignoreCase = true) &&
            buildSender(own).contextType == ExtensionContextType.BACKGROUND
    }

    val ownExtensionId: String?
        get() {
            cachedOwnExtensionId?.let { return it }
            val forced = forcedOwnExtensionId?.trim()?.takeIf { it.isNotBlank() }
            if (forced != null) {
                cachedOwnExtensionId = forced
                return forced
            }
            val url = safeWebViewUrl() ?: return null
            val res = com.swift.browser.extensionengine.origin.ExtensionUrl.parseExtensionUrl(url)
            if (res?.extensionId != null) {
                cachedOwnExtensionId = res.extensionId
            }
            return res?.extensionId
        }

    override fun onStructuredMessageReceived(
        sender: ExtensionSender,
        message: JSONObject,
        callbackId: String?,
        targetTabId: String?
    ) {
        val view = webView ?: return
        val tab = tabId

        val targetExtensionId = if (message.has("__targetExtensionId__")) message.optString("__targetExtensionId__") else null
        val explicitTargetTabId = message.optString("__targetTabId__", null)
        val explicitTargetFrameId = if (message.has("__targetFrameId__")) message.optInt("__targetFrameId__", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE } else null
        val explicitTargetDocumentId = message.optString("__targetDocumentId__", null)?.trim()?.takeIf { !it.isNullOrBlank() }
        val targetContextType = message.optString("__targetContextType__", null)
        val realPayload = message.optJSONObject("__payload__") ?: message

        val ownExtId = ownExtensionId
        if (ownExtId != null) {
            if (targetExtensionId != null && !ownExtId.equals(targetExtensionId, ignoreCase = true)) return
            val ownSender = buildSender(ownExtId)
            if (targetContextType != null && ownSender.contextType.name != targetContextType) return
            // Chrome runtime.sendMessage never echoes back to the same extension context that sent it.
            if (targetContextType == null &&
                sender.extensionId.equals(ownExtId, ignoreCase = true) &&
                sender.contextType == ownSender.contextType &&
                (sender.url == null || ownSender.url == null || sender.url == ownSender.url)
            ) {
                return
            }
        } else {
            val resolvedTargetTab = explicitTargetTabId ?: targetTabId
            if (resolvedTargetTab != null) {
                if (tab != resolvedTargetTab) return
            } else if (tab != null) {
                return
            }
            if (explicitTargetFrameId != null && frameId != explicitTargetFrameId) return
            if (explicitTargetDocumentId != null) {
                val currentDocumentId = documentId
                if (currentDocumentId == null || currentDocumentId != explicitTargetDocumentId) return
            }
        }

        val resolvedTargetExtId = (targetExtensionId ?: ownExtId ?: sender.extensionId).lowercase().trim()

        view.post {
            try {
                val isWrapped = realPayload.optBoolean("__is_wrapped__", false)
                val msgStr = if (isWrapped) {
                    val wrappedVal = realPayload.opt("value")
                    if (wrappedVal is String) {
                        JSONObject.quote(wrappedVal)
                    } else {
                        wrappedVal?.toString() ?: "null"
                    }
                } else {
                    realPayload.toString()
                }
                val senderJsonObj = sender.toJSONObject()
                val worldProxy = extensionWorldProxies[resolvedTargetExtId]
                if (worldProxy != null && ownExtId == null) {
                    val envelope = JSONObject().apply {
                        put("type", "ext-on-message")
                        put("extensionId", resolvedTargetExtId)
                        put("messageJson", msgStr)
                        put("sender", senderJsonObj)
                        if (callbackId != null) put("callbackId", callbackId)
                    }
                    runCatching { worldProxy.postMessage(envelope.toString()) }
                        .onSuccess { return@post }
                }
                val senderJson = senderJsonObj.toString()
                val cbParam = callbackId?.let { JSONObject.quote(it) } ?: "null"
                val targetExtToPass = JSONObject.quote(resolvedTargetExtId)

                view.evaluateJavascript(
                    "if(window._extOnMessage) { window._extOnMessage($targetExtToPass, $msgStr, $senderJson, $cbParam); }",
                    null
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    override fun onMessageReceived(extensionId: String, senderTabId: String?, message: JSONObject, callbackId: String?, targetTabId: String?) {
        val sender = ExtensionSender(extensionId = extensionId, tabId = senderTabId)
        onStructuredMessageReceived(sender, message, callbackId, targetTabId)
    }

    override fun onResponseReceived(extensionId: String, callbackId: String, response: Any) {
        val ownExtId = ownExtensionId
        if (ownExtId != null && !ownExtId.equals(extensionId, ignoreCase = true)) {
            return
        }
        val view = webView ?: return
        view.post {
            try {
                val resStr = if (response is String) {
                    JSONObject.quote(response)
                } else {
                    response.toString()
                }
                val cbJs = JSONObject.quote(callbackId)
                view.evaluateJavascript(
                    "if(window._extResponse) { window._extResponse($cbJs, null, $resStr); }",
                    null
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    override fun onPortConnect(
        extensionId: String,
        channelId: String,
        portName: String,
        senderId: String,
        targetContextType: ExtensionContextType?,
        targetTabId: String?,
        targetFrameId: Int?,
        targetDocumentId: String?
    ) {
        val view = webView ?: return
        val own = ownExtensionId
        if (own != null && !own.equals(extensionId, ignoreCase = true)) return
        if (targetContextType != null) {
            val ownContext = own?.let { buildSender(it).contextType }
            if (ownContext != null && ownContext != targetContextType) return
        }
        if (targetTabId != null && (own == null || tabId != null) && tabId != targetTabId) return
        if (targetFrameId != null && (own == null || frameId != null) && frameId != targetFrameId) return
        if (!targetDocumentId.isNullOrBlank()) {
            val currentDocumentId = own?.let { buildSender(it).documentId } ?: documentId
            if (currentDocumentId != null && currentDocumentId != targetDocumentId) return
        }
        val cleanTargetExtId = extensionId.lowercase().trim()
        view.post {
            try {
                val senderInfoObj = JSONObject().apply {
                    put("id", senderId)
                    put("extensionId", senderId)
                }
                val worldProxy = extensionWorldProxies[cleanTargetExtId]
                if (worldProxy != null && own == null) {
                    val envelope = JSONObject().apply {
                        put("type", "ext-port-connect")
                        put("channelId", channelId)
                        put("portName", portName)
                        put("sender", senderInfoObj)
                    }
                    runCatching { worldProxy.postMessage(envelope.toString()) }
                        .onSuccess { return@post }
                }
                val channelJs = JSONObject.quote(channelId)
                val portNameJs = JSONObject.quote(portName)
                val senderInfo = senderInfoObj.toString()
                view.evaluateJavascript(
                    "if(window._extPortConnect) { window._extPortConnect($channelJs, $portNameJs, $senderInfo); }",
                    null
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    override fun onPortMessage(
        channelId: String,
        message: JSONObject,
        targetExtensionId: String?,
        targetContextType: ExtensionContextType?,
        targetTabId: String?,
        targetFrameId: Int?,
        targetDocumentId: String?
    ) {
        val view = webView ?: return
        if (targetExtensionId != null && ownExtensionId != null && !ownExtensionId.equals(targetExtensionId, ignoreCase = true)) return
        if (targetContextType != null) {
            val currentContext = ownExtensionId?.let { buildSender(it).contextType }
                ?: if (tabId != null) ExtensionContextType.CONTENT_SCRIPT else ExtensionContextType.WEB_PAGE
            if (currentContext != targetContextType) return
        }
        if (targetTabId != null && (ownExtensionId == null || tabId != null) && tabId != targetTabId) return
        if (targetFrameId != null && (ownExtensionId == null || frameId != null) && frameId != targetFrameId) return
        if (!targetDocumentId.isNullOrBlank()) {
            val currentDocumentId = ownExtensionId?.let { buildSender(it).documentId } ?: documentId
            if (currentDocumentId != null && currentDocumentId != targetDocumentId) return
        }
        val cleanTargetExtId = targetExtensionId?.lowercase()?.trim()
        view.post {
            try {
                val isWrapped = message.optBoolean("__is_wrapped__", false)
                val msgStr = if (isWrapped) {
                    val wrappedVal = message.opt("value")
                    if (wrappedVal is String) {
                        JSONObject.quote(wrappedVal)
                    } else {
                        wrappedVal?.toString() ?: "null"
                    }
                } else {
                    message.toString()
                }
                val worldProxy = cleanTargetExtId?.let { extensionWorldProxies[it] }
                if (worldProxy != null && ownExtensionId == null) {
                    val envelope = JSONObject().apply {
                        put("type", "ext-port-message")
                        put("channelId", channelId)
                        put("messageJson", msgStr)
                    }
                    runCatching { worldProxy.postMessage(envelope.toString()) }
                        .onSuccess { return@post }
                }
                val channelJs = JSONObject.quote(channelId)
                view.evaluateJavascript(
                    "if(window._extPortMessage) { window._extPortMessage($channelJs, $msgStr); }",
                    null
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    override fun onPortDisconnect(
        channelId: String,
        targetExtensionId: String?,
        targetContextType: ExtensionContextType?,
        targetTabId: String?,
        targetFrameId: Int?,
        targetDocumentId: String?
    ) {
        val view = webView ?: return
        if (targetExtensionId != null && ownExtensionId != null && !ownExtensionId.equals(targetExtensionId, ignoreCase = true)) return
        if (targetContextType != null) {
            val currentContext = ownExtensionId?.let { buildSender(it).contextType }
                ?: if (tabId != null) ExtensionContextType.CONTENT_SCRIPT else ExtensionContextType.WEB_PAGE
            if (currentContext != targetContextType) return
        }
        if (targetTabId != null && (ownExtensionId == null || tabId != null) && tabId != targetTabId) return
        if (targetFrameId != null && (ownExtensionId == null || frameId != null) && frameId != targetFrameId) return
        if (!targetDocumentId.isNullOrBlank()) {
            val currentDocumentId = ownExtensionId?.let { buildSender(it).documentId } ?: documentId
            if (currentDocumentId != null && currentDocumentId != targetDocumentId) return
        }
        val cleanTargetExtId = targetExtensionId?.lowercase()?.trim()
        view.post {
            try {
                val worldProxy = cleanTargetExtId?.let { extensionWorldProxies[it] }
                if (worldProxy != null && ownExtensionId == null) {
                    val envelope = JSONObject().apply {
                        put("type", "ext-port-disconnect")
                        put("channelId", channelId)
                    }
                    runCatching { worldProxy.postMessage(envelope.toString()) }
                        .onSuccess { return@post }
                }
                val channelJs = JSONObject.quote(channelId)
                view.evaluateJavascript(
                    "if(window._extPortDisconnect) { window._extPortDisconnect($channelJs); }",
                    null
                )
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private suspend fun executePrivilegedExtensionFetch(
        extensionId: String,
        sender: ExtensionSender,
        spec: JSONObject
    ): Pair<JSONObject?, String?> {
        val rawUrl = spec.optString("url", "").trim()
        val parsedUri = runCatching { android.net.Uri.parse(rawUrl) }.getOrNull()
        val scheme = parsedUri?.scheme?.lowercase()
        if (rawUrl.isBlank() || (scheme != "http" && scheme != "https")) {
            return null to "INVALID_FETCH_URL"
        }

        // Only extension-owned contexts may invoke privileged CORS-bypass fetch.
        val isPrivilegedContext = ownExtensionId != null || sender.contextType in setOf(
            ExtensionContextType.SERVICE_WORKER,
            ExtensionContextType.BACKGROUND,
            ExtensionContextType.POPUP,
            ExtensionContextType.OPTIONS,
            ExtensionContextType.SIDE_PANEL,
            ExtensionContextType.DEVTOOLS,
            ExtensionContextType.EXTENSION_PAGE,
            ExtensionContextType.OFFSCREEN_DOCUMENT
        )
        if (!isPrivilegedContext) {
            return null to "CORS_HOST_PERMISSION_DENIED"
        }

        val ext = registry.getExtension(extensionId) ?: return null to "EXTENSION_NOT_FOUND"
        if (!permissionManager.hasHostPermission(extensionId, ext.hostPermissions, ext.permissions, rawUrl)) {
            return null to "CORS_HOST_PERMISSION_DENIED"
        }

        val method = spec.optString("method", "GET").trim().uppercase().ifBlank { "GET" }
        val allowedMethods = setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
        if (method !in allowedMethods) {
            return null to "UNSUPPORTED_HTTP_METHOD"
        }

        val headersObj = spec.optJSONObject("headers")
        val bodyBase64 = if (spec.has("bodyBase64") && !spec.isNull("bodyBase64")) spec.optString("bodyBase64", "") else null
        val bodyText = if (spec.has("body") && !spec.isNull("body")) spec.optString("body", "") else null
        val credentials = spec.optString("credentials", "same-origin").lowercase()
        val redirectMode = spec.optString("redirect", "follow").lowercase()
        val timeoutMs = spec.optLong("timeoutMs", 25_000L).coerceIn(1_000L, 45_000L)

        return withContext(Dispatchers.IO) {
            try {
                val requestBuilder = Request.Builder().url(rawUrl)
                var contentTypeHeader: String? = null
                var hasCookieHeader = false
                if (headersObj != null) {
                    val keys = headersObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val value = headersObj.optString(key, "")
                        if (key.equals("content-type", ignoreCase = true)) {
                            contentTypeHeader = value
                        }
                        if (key.equals("cookie", ignoreCase = true)) {
                            hasCookieHeader = true
                        }
                        if (!key.equals("host", ignoreCase = true) && !key.equals("content-length", ignoreCase = true)) {
                            runCatching { requestBuilder.header(key, value) }
                        }
                    }
                }
                if (!hasCookieHeader && !isPrivate && credentials != "omit") {
                    val cookie = runCatching { CookieManager.getInstance().getCookie(rawUrl) }.getOrNull()
                    if (!cookie.isNullOrBlank()) {
                        requestBuilder.header("Cookie", cookie)
                    }
                }

                val mediaType = (contentTypeHeader ?: "text/plain; charset=utf-8").toMediaTypeOrNull()
                val reqBody = when {
                    method == "GET" || method == "HEAD" -> null
                    bodyBase64 != null -> {
                        val decoded = Base64.decode(bodyBase64, Base64.DEFAULT)
                        decoded.toRequestBody(mediaType)
                    }
                    bodyText != null -> bodyText.toRequestBody(mediaType)
                    else -> ByteArray(0).toRequestBody(mediaType)
                }
                requestBuilder.method(method, reqBody)

                val client = sharedFetchClient.newBuilder()
                    .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .followRedirects(redirectMode == "follow")
                    .followSslRedirects(redirectMode == "follow")
                    .build()

                client.newCall(requestBuilder.build()).execute().use { response ->
                    if (redirectMode == "error" && response.isRedirect) {
                        return@withContext null to "FETCH_REDIRECT_ERROR"
                    }
                    val respBytes = response.body?.let { body ->
                        val source = body.source()
                        source.request(MAX_FETCH_RESPONSE_BYTES.toLong() + 1L)
                        val buf = source.buffer
                        val count = minOf(buf.size, MAX_FETCH_RESPONSE_BYTES.toLong()).toInt()
                        val out = ByteArray(count)
                        buf.read(out, 0, count)
                        out
                    } ?: ByteArray(0)

                    // Persist Set-Cookie headers back into WebView CookieManager for non-private sessions
                    if (!isPrivate && credentials != "omit") {
                        runCatching {
                            val cm = CookieManager.getInstance()
                            response.headers("Set-Cookie").forEach { setCookie ->
                                cm.setCookie(response.request.url.toString(), setCookie)
                            }
                        }
                    }

                    val respHeaders = JSONObject()
                    for (i in 0 until response.headers.size) {
                        val name = response.headers.name(i)
                        val value = response.headers.value(i)
                        val existing = respHeaders.optString(name.lowercase(), "")
                        if (existing.isEmpty()) {
                            respHeaders.put(name.lowercase(), value)
                        } else {
                            respHeaders.put(name.lowercase(), "$existing, $value")
                        }
                    }

                    val payload = JSONObject().apply {
                        put("ok", response.isSuccessful)
                        put("status", response.code)
                        put("statusText", response.message)
                        put("url", response.request.url.toString())
                        put("redirected", response.priorResponse != null)
                        put("headers", respHeaders)
                        put("bodyBase64", Base64.encodeToString(respBytes, Base64.NO_WRAP))
                    }
                    payload to null
                }
            } catch (e: Throwable) {
                null to (e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun failPendingForDocument(tabId: String?, frameId: Int, documentId: String?, reason: String = DOCUMENT_DESTROYED) {
        val matching = pendingBridgeRequests.entries.filter { (_, pending) ->
            (tabId == null || pending.tabId == tabId) && pending.frameId == frameId &&
                (documentId.isNullOrBlank() || pending.documentId == documentId)
        }
        matching.forEach { (callbackId, _) ->
            if (pendingBridgeRequests.remove(callbackId) != null) sendErrorResponse(callbackId, reason)
        }
        portManager?.cleanupForFrame(tabId ?: this.tabId ?: return, frameId)
    }

    private fun sendSuccessResponse(callbackId: String, result: Any) {
        val pending = pendingBridgeRequests.remove(callbackId)
        val resStr = when (result) {
            is String -> JSONObject.quote(result)
            is Unit -> "null"
            else -> result.toString()
        }
        mainHandler.post {
            try {
                val proxy = pending?.replyProxy
                if (proxy != null) {
                    proxy.postMessage(
                        JSONObject().put("type", "api-response")
                            .put("callbackId", callbackId)
                            .put("resultJson", resStr)
                            .toString()
                    )
                    return@post
                }
                webView?.evaluateJavascript("window._extResponse(${JSONObject.quote(callbackId)}, null, $resStr)", null)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun sendErrorResponse(callbackId: String, errorMsg: String) {
        val pending = pendingBridgeRequests.remove(callbackId)
        mainHandler.post {
            try {
                val proxy = pending?.replyProxy
                if (proxy != null) {
                    proxy.postMessage(
                        JSONObject().put("type", "api-response")
                            .put("callbackId", callbackId)
                            .put("error", errorMsg)
                            .toString()
                    )
                    return@post
                }
                val errObj = JSONObject().put("error", errorMsg).toString()
                val cbJs = JSONObject.quote(callbackId)
                webView?.evaluateJavascript("window._extResponse($cbJs, $errObj, null)", null)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }
}

