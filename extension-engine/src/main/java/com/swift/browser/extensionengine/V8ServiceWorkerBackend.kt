package com.swift.browser.extensionengine

import android.content.Context
import android.util.Log
import com.swift.browser.extensionv8.RemoteV8WorkerClient
import com.swift.browser.extensionv8.V8Runtime
import com.swift.browser.extensionv8.V8WorkerBootstrap
import com.swift.browser.extensionv8.V8RuntimeConfig
import com.swift.browser.extensionv8.V8RuntimeInterface
import com.swift.browser.extensionv8.NativeV8RuntimeCoordinator
import com.swift.browser.extensionv8.withLogging
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * ServiceWorkerExecutionBackend implementation for MV3 Service Workers.
 *
 * Executes Native V8 strictly inside the isolated `:v8worker` process via [RemoteV8WorkerClient]
 * on physical Android devices (and via `V8RuntimeInterface` in Robolectric/unit tests) so
 * MV3 Service Workers never fall back to DOM WebView runtimes and `libNativeScript.so` never
 * loads into the main UI/WebView process.
 */
class V8ServiceWorkerBackend(
    private val context: Context,
    private val v8RuntimeProvider: () -> V8RuntimeInterface = { V8Runtime(context, V8RuntimeConfig()).withLogging() },
    private val useIsolatedWorkerProcess: Boolean = isAndroidDeviceRuntime()
) : ServiceWorkerExecutionBackend, MessageListener, PortConnectionListener {

    companion object {
        private const val TAG = "OrionV8"
        private const val MAX_WORKER_FETCH_BYTES = 16L * 1024L * 1024L
        // Kiwi-style OS architecture: zero size threshold — ANY disk-backed extension
        // (10 KB, 0.5 MB, 1 MB, or 50 MB) is streamed directly in native C++ inside :v8worker.
        private const val DISK_STREAM_SCRIPT_THRESHOLD_BYTES = 0L

        internal fun isAndroidDeviceRuntime(): Boolean {
            val fp = try {
                android.os.Build.FINGERPRINT
            } catch (_: Throwable) {
                null
            }
            return !fp.isNullOrBlank() && !fp.equals("robolectric", ignoreCase = true)
        }
    }

    @Volatile
    private var runtimeInstantiated: Boolean = false

    private val remoteClientHolder by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val client = RemoteV8WorkerClient(context, V8RuntimeConfig())
        client.onHostApiCall = { extensionId, generationId, apiName, requestId, payloadJson ->
            handleHostApiCall(extensionId, generationId, apiName, requestId, payloadJson)
        }
        client.onWorkerCrash = { extensionId, reason ->
            val worker = serviceWorkerRegistry?.getWorker(extensionId)
            worker?.keepaliveReasons?.clear()
            portManager?.cleanupForExtension(extensionId)
            disposeWorkerBridge(extensionId)
            if (!startingV8Extensions.contains(extensionId)) {
                onWorkerCrashListener?.invoke(extensionId, reason)
            }
        }
        runtimeInstantiated = true
        client
    }

    private val v8RuntimeHolder by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val rt = v8RuntimeProvider()
        rt.workerManager.onHostApiCall = { extensionId, generationId, apiName, requestId, payloadJson ->
            handleHostApiCall(extensionId, generationId, apiName, requestId, payloadJson)
        }
        rt.workerManager.onWorkerCrash = { extensionId, reason ->
            val generation = serviceWorkerRegistry?.getWorkerGeneration(extensionId) ?: 0
            // Clear NativeV8RuntimeCoordinator ownership before the higher-level lifecycle
            // manager decides whether the worker should enter restart backoff.
            if (generation > 0) {
                nativeRuntimeCoordinator.onWorkerCrashed(extensionId, generation)
            }
            val worker = serviceWorkerRegistry?.getWorker(extensionId)
            worker?.keepaliveReasons?.clear()
            portManager?.cleanupForExtension(extensionId)
            disposeWorkerBridge(extensionId)
            onWorkerCrashListener?.invoke(extensionId, reason)
        }
        runtimeInstantiated = true
        rt
    }

    val v8Runtime: V8RuntimeInterface
        get() = v8RuntimeHolder

    private val nativeRuntimeCoordinator by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        NativeV8RuntimeCoordinator(v8Runtime)
    }

    private fun activeConfig(): V8RuntimeConfig {
        return if (useIsolatedWorkerProcess) remoteClientHolder.config else v8Runtime.config
    }

    private val startingV8Extensions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun isV8Available(): Boolean = synchronized(this) {
        if (!isRuntimeInstantiated()) return false
        return try {
            if (useIsolatedWorkerProcess) {
                val status = remoteClientHolder.backendStatus()
                status.contains("READY", ignoreCase = true) || status.contains("LOADED", ignoreCase = true)
            } else {
                v8Runtime.isV8Supported()
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun isRuntimeInstantiated(): Boolean = runtimeInstantiated

    fun clearQuarantine(extensionId: String) {
        if (useIsolatedWorkerProcess && isRuntimeInstantiated()) {
            remoteClientHolder.clearQuarantine(extensionId)
        }
    }

    private val backendJob = SupervisorJob()
    private val backendScope = CoroutineScope(
        Dispatchers.IO + backendJob + kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
            Log.e(TAG, "Uncaught coroutine exception in V8ServiceWorkerBackend", t)
        }
    )
    private val sharedOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private var runtimeBridgeProvider: ((Any) -> Any)? = null
    private var contextAwareRuntimeBridgeProvider: ((Any, ExtensionContextType) -> Any)? = null
    private var extensionBridgeProvider: ((Any, String, ExtensionContextType) -> Any)? = null
    private var networkPermissionChecker: ((String, String, Boolean) -> Boolean)? = null
    private var webRequestAdapter: ExtensionWebRequestAdapter? = null
    private var onWorkerCrashListener: ((String, String) -> Unit)? = null
    private var eventManager: EventManager? = null
    private val workerPrivateModes = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val workerBridges = java.util.concurrent.ConcurrentHashMap<String, RuntimeBridge>()

    var messageRouter: ExtensionMessageRouter? = null
    var messageBus: MessageBus? = null
        private set
    var portManager: PortManager? = null
        private set
    var serviceWorkerRegistry: ServiceWorkerRegistry? = null
        private set
    var wakeController: ServiceWorkerWakeController? = null
        private set
    var extensionRegistry: ExtensionRegistry? = null
        private set

    init {
        Log.i(TAG, "V8_BACKEND_CREATED: V8ServiceWorkerBackend descriptor created (V8 runtime deferred)")
    }

    fun setMessagingInfrastructure(
        messageBus: MessageBus,
        portManager: PortManager,
        serviceWorkerRegistry: ServiceWorkerRegistry,
        wakeController: ServiceWorkerWakeController,
        extensionRegistry: ExtensionRegistry? = null,
        eventManager: EventManager? = null,
        messageRouter: ExtensionMessageRouter? = null
    ) {
        this.messageBus = messageBus
        this.portManager = portManager
        this.serviceWorkerRegistry = serviceWorkerRegistry
        this.wakeController = wakeController
        this.extensionRegistry = extensionRegistry
        this.eventManager = eventManager
        this.messageRouter = messageRouter
        messageBus.registerListener(this)
        messageBus.registerPortListener(this)
    }

    override fun getBackendType(): ServiceWorkerBackendType = ServiceWorkerBackendType.V8

    private fun failV8Startup(
        extensionId: String,
        reason: String,
        onStartupResult: (WorkerStartupResult, String?) -> Unit
    ) {
        Log.e(TAG, "V8_WORKER_FAILED: Extension $extensionId failed to start in V8: $reason")
        onStartupResult(WorkerStartupResult.FAILED, reason)
    }

    override fun startWorker(
        parsedExtension: ParsedExtension,
        scriptPath: String,
        generationId: Int,
        bootstrapScript: String,
        isPrivate: Boolean,
        onStartupResult: (WorkerStartupResult, String?) -> Unit
    ) {
        Log.i(TAG, "V8_WORKER_REQUEST: Extension ${parsedExtension.id} requested V8 worker start (isolatedProcess=$useIsolatedWorkerProcess)")
        val hasServiceWorkerEntry = parsedExtension.isServiceWorker || parsedExtension.backgroundSpec.serviceWorker.isNotBlank()
        if (parsedExtension.manifestVersion < 3 || !hasServiceWorkerEntry) {
            failV8Startup(
                extensionId = parsedExtension.id,
                reason = "Native V8 runtime is restricted strictly to MV3 Service Workers",
                onStartupResult = onStartupResult
            )
            return
        }

        val extensionId = parsedExtension.id
        if (useIsolatedWorkerProcess) {
            backendScope.launch {
                try {
                    val remote = remoteClientHolder
                    if (remote.isQuarantined(extensionId)) {
                        failV8Startup(
                            extensionId = extensionId,
                            reason = "V8_CIRCUIT_BREAKER_QUARANTINED: Extension $extensionId quarantined after repeated :v8worker crashes",
                            onStartupResult = onStartupResult
                        )
                        return@launch
                    }
                    if (!remote.ensureReady()) {
                        failV8Startup(
                            extensionId = extensionId,
                            reason = "Isolated :v8worker unavailable (${remote.backendStatus()})",
                            onStartupResult = onStartupResult
                        )
                        return@launch
                    }

                    workerPrivateModes[extensionId] = isPrivate
                    val isModule = parsedExtension.backgroundSpec.type.equals("module", ignoreCase = true)
                    val diskEntry = resolveDiskScriptFile(parsedExtension, scriptPath)
                    val effectiveScriptPath = diskEntry?.first ?: scriptPath
                    val scriptContent: String
                    val moduleSourcesBlob: String
                    if (isModule) {
                        if (diskEntry != null) {
                            scriptContent = ""
                            moduleSourcesBlob = ""
                        } else {
                            scriptContent = loadExtensionScript(parsedExtension, scriptPath)
                            moduleSourcesBlob = buildModuleSourcesBlob(parsedExtension, scriptPath, scriptContent)
                        }
                    } else {
                        moduleSourcesBlob = ""
                        scriptContent = if (shouldStreamScriptFromDisk(diskEntry)) {
                            ""
                        } else {
                            loadExtensionScript(parsedExtension, scriptPath)
                        }
                    }
                    val extDir = ExtensionDirectoryResolver.getExtensionDir(context, parsedExtension.id, parsedExtension.name)
                    val messagesJson = runCatching {
                        ExtensionLocaleResolver.loadMessagesJson(extDir, parsedExtension.defaultLocale)
                    }.getOrDefault("{}")
                    val workerBootstrap = V8WorkerBootstrap.buildDefaultBootstrapScript(
                        extensionId = extensionId,
                        manifestJson = parsedExtension.manifestJson,
                        messagesJson = messagesJson
                    )
                    val extensionRootPath = extDir.canonicalPath

                    Log.i(TAG, "V8_WORKER_START: Launching isolated :v8worker isolate for extension $extensionId (gen=$generationId)")
                    startingV8Extensions.add(extensionId)
                    remote.startWorker(
                        extensionId = extensionId,
                        scriptPath = effectiveScriptPath,
                        generationId = generationId,
                        bootstrapScript = workerBootstrap,
                        scriptContent = scriptContent,
                        isModule = isModule,
                        isPrivate = isPrivate,
                        moduleSourcesBlob = moduleSourcesBlob,
                        extensionRootPath = extensionRootPath
                    ) { success, errorMsg ->
                        startingV8Extensions.remove(extensionId)
                        if (success) {
                            Log.i(TAG, "V8_WORKER_READY: Extension $extensionId worker ready in isolated :v8worker")
                            onStartupResult(WorkerStartupResult.SUCCESS, null)
                        } else {
                            failV8Startup(
                                extensionId = extensionId,
                                reason = "Isolated :v8worker startup failed (${errorMsg ?: "unknown"})",
                                onStartupResult = onStartupResult
                            )
                        }
                    }
                } catch (t: Throwable) {
                    startingV8Extensions.remove(extensionId)
                    failV8Startup(
                        extensionId = extensionId,
                        reason = "Isolated :v8worker exception (${t.message})",
                        onStartupResult = onStartupResult
                    )
                }
            }
            return
        }

        val runtimeResult = try {
            nativeRuntimeCoordinator.ensureWorkerRuntime(
                parsedExtension.id,
                generationId
            )
        } catch (t: Throwable) {
            Result.failure(t)
        }
        if (runtimeResult.isFailure) {
            val failureReason = runtimeResult.exceptionOrNull()?.message ?: v8Runtime.backendStatus()
            failV8Startup(
                extensionId = extensionId,
                reason = "No usable Native V8 runtime available ($failureReason)",
                onStartupResult = onStartupResult
            )
            return
        }

        workerPrivateModes[extensionId] = isPrivate
        val requestedModule = parsedExtension.backgroundSpec.type.equals("module", ignoreCase = true)

        try {
            val isModule = requestedModule
            val diskEntry = resolveDiskScriptFile(parsedExtension, scriptPath)
            val effectiveScriptPath = diskEntry?.first ?: scriptPath
            val scriptContent: String
            val moduleSourcesBlob: String
            if (isModule) {
                if (diskEntry != null) {
                    scriptContent = ""
                    moduleSourcesBlob = ""
                } else {
                    val rawScriptContent = loadExtensionScript(parsedExtension, scriptPath)
                    scriptContent = rawScriptContent
                    moduleSourcesBlob = buildModuleSourcesBlob(parsedExtension, scriptPath, rawScriptContent)
                }
            } else {
                moduleSourcesBlob = ""
                scriptContent = if (shouldStreamScriptFromDisk(diskEntry)) {
                    ""
                } else {
                    loadExtensionScript(parsedExtension, scriptPath)
                }
            }
            val extDir = ExtensionDirectoryResolver.getExtensionDir(context, parsedExtension.id, parsedExtension.name)
            val messagesJson = runCatching {
                ExtensionLocaleResolver.loadMessagesJson(extDir, parsedExtension.defaultLocale)
            }.getOrDefault("{}")
            val workerBootstrap = V8WorkerBootstrap.buildDefaultBootstrapScript(
                extensionId = extensionId,
                manifestJson = parsedExtension.manifestJson,
                messagesJson = messagesJson
            )

            Log.i(TAG, "V8_WORKER_START: Launching V8 isolate for extension $extensionId (gen=$generationId)")
            val extensionRootPath = extDir.canonicalPath
            v8Runtime.workerManager.startWorker(
                extensionId = extensionId,
                scriptPath = effectiveScriptPath,
                generationId = generationId,
                bootstrapScript = workerBootstrap,
                scriptContent = scriptContent,
                isModule = isModule,
                isPrivate = isPrivate,
                moduleSourcesBlob = moduleSourcesBlob,
                extensionRootPath = extensionRootPath,
                onStartupResult = { success, errorMsg ->
                    if (success) {
                        Log.i(TAG, "V8_WORKER_READY: Extension $extensionId worker successfully started and ready in V8 isolate")
                        onStartupResult(WorkerStartupResult.SUCCESS, null)
                    } else {
                        failV8Startup(
                            extensionId = extensionId,
                            reason = errorMsg ?: "V8 worker startup failed",
                            onStartupResult = onStartupResult
                        )
                    }
                }
            )
        } catch (t: Throwable) {
            failV8Startup(
                extensionId = extensionId,
                reason = t.message ?: "Failed to prepare V8 worker script",
                onStartupResult = onStartupResult
            )
        }
    }

    override fun evaluateEvent(
        extensionId: String,
        generationId: Int,
        eventName: String,
        payload: Any?,
        callback: ((Boolean) -> Unit)?
    ) {
        if (!isRuntimeInstantiated()) {
            callback?.invoke(false)
            return
        }
        try {
            if (useIsolatedWorkerProcess) {
                remoteClientHolder.evaluateEvent(
                    extensionId = extensionId,
                    generationId = generationId,
                    eventName = eventName,
                    payload = payload,
                    callback = callback
                )
            } else {
                v8Runtime.workerManager.evaluateEvent(
                    extensionId = extensionId,
                    generationId = generationId,
                    eventName = eventName,
                    payload = payload,
                    callback = callback
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "V8_EVAL_EVENT_ERROR: evaluateEvent failed for $extensionId/$eventName", t)
            callback?.invoke(false)
        }
    }

    private fun disposeWorkerBridge(extensionId: String) {
        val cleanId = extensionId.lowercase().trim()
        workerBridges.remove(cleanId)?.let { bridge ->
            runCatching { bridge.dispose() }
        }
    }

    private fun disposeAllWorkerBridges() {
        val bridges = workerBridges.values.toList()
        workerBridges.clear()
        bridges.forEach { bridge -> runCatching { bridge.dispose() } }
    }

    override fun stopWorker(extensionId: String) {
        startingV8Extensions.remove(extensionId)
        workerPrivateModes.remove(extensionId)
        disposeWorkerBridge(extensionId)
        val worker = serviceWorkerRegistry?.getWorker(extensionId)
        worker?.keepaliveReasons?.clear()
        portManager?.cleanupForExtension(extensionId)
        if (isRuntimeInstantiated()) {
            if (useIsolatedWorkerProcess) {
                remoteClientHolder.stopWorker(extensionId)
            } else {
                val generation = serviceWorkerRegistry?.getWorkerGeneration(extensionId) ?: 0
                nativeRuntimeCoordinator.onWorkerStopped(extensionId, generation)
                v8Runtime.workerManager.stopWorker(extensionId)
            }
        }
    }

    override fun notifyLowMemory(extensionId: String) {
        if (!isRuntimeInstantiated()) return
        val generation = serviceWorkerRegistry?.getWorkerGeneration(extensionId) ?: 0
        if (useIsolatedWorkerProcess) {
            remoteClientHolder.notifyLowMemory(extensionId, generation)
        } else {
            v8Runtime.workerManager.notifyLowMemory(extensionId, generation)
        }
    }

    override fun stopAll() {
        startingV8Extensions.clear()
        workerPrivateModes.clear()
        disposeAllWorkerBridges()
        if (isRuntimeInstantiated()) {
            if (useIsolatedWorkerProcess) {
                remoteClientHolder.stopAll()
            } else {
                v8Runtime.workerManager.stopAll()
            }
        }
    }

    /** Releases backend-owned asynchronous bridge work without forcing Native V8 to load. */
    fun shutdown() {
        backendJob.cancelChildren()
        startingV8Extensions.clear()
        workerPrivateModes.clear()
        disposeAllWorkerBridges()
        if (isRuntimeInstantiated()) {
            if (useIsolatedWorkerProcess) {
                runCatching { remoteClientHolder.shutdown() }
            } else {
                runCatching { v8Runtime.workerManager.stopAll() }
            }
        }
        runCatching { messageBus?.unregisterListener(this) }
        runCatching { messageBus?.unregisterPortListener(this) }
    }

    override fun isWorkerRunning(extensionId: String): Boolean {
        if (!isRuntimeInstantiated()) return false
        return if (useIsolatedWorkerProcess) {
            remoteClientHolder.isWorkerRunning(extensionId)
        } else {
            v8Runtime.workerManager.isWorkerRunning(extensionId)
        }
    }

    override fun getWorkerGeneration(extensionId: String): Int {
        if (!isRuntimeInstantiated()) return 0
        return if (useIsolatedWorkerProcess) {
            remoteClientHolder.getWorkerGeneration(extensionId)
        } else {
            v8Runtime.workerManager.getWorkerGeneration(extensionId)
        }
    }

    override fun setRuntimeBridgeProvider(provider: (Any) -> Any) {
        this.runtimeBridgeProvider = provider
    }

    override fun setContextAwareRuntimeBridgeProvider(provider: (Any, ExtensionContextType) -> Any) {
        this.contextAwareRuntimeBridgeProvider = provider
    }

    fun setExtensionBridgeProvider(provider: (Any, String, ExtensionContextType) -> Any) {
        this.extensionBridgeProvider = provider
    }

    override fun setNetworkPermissionChecker(checker: (String, String, Boolean) -> Boolean) {
        this.networkPermissionChecker = checker
    }

    /** Connects the real V8 fetch executor to the existing DNR/WebRequest pipeline. */
    fun setWebRequestAdapter(adapter: ExtensionWebRequestAdapter) {
        this.webRequestAdapter = adapter
    }

    private fun applyHeaderRules(
        original: Map<String, String>,
        rules: List<DnrHeader>
    ): MutableMap<String, String> {
        val result = original.toMutableMap()
        for (rule in rules) {
            val existingKey = result.keys.firstOrNull { it.equals(rule.header, ignoreCase = true) }
            when (rule.operation.lowercase()) {
                "remove" -> if (existingKey != null) result.remove(existingKey)
                "set" -> {
                    if (existingKey != null) result.remove(existingKey)
                    result[rule.header] = rule.value.orEmpty()
                }
                "append" -> {
                    val value = rule.value.orEmpty()
                    if (existingKey == null) result[rule.header] = value
                    else result[existingKey] = listOf(result[existingKey].orEmpty(), value).filter { it.isNotEmpty() }.joinToString(", ")
                }
            }
        }
        return result
    }

    private fun headersToJson(headers: Map<String, String>, field: String): JSONObject {
        val array = JSONArray()
        headers.forEach { (name, value) ->
            array.put(JSONObject().put("name", name).put("value", value))
        }
        return JSONObject().put(field, array)
    }

    override fun setOnWorkerCrashListener(listener: ((String, String) -> Unit)?) {
        this.onWorkerCrashListener = listener
    }

    // MessageListener implementation for incoming extension messages
    override fun onMessageReceived(
        extensionId: String,
        senderTabId: String?,
        message: JSONObject,
        callbackId: String?,
        targetTabId: String?
    ) {
        val targetExtId = message.optString("__targetExtensionId__", message.optString("__targetExtensionId", extensionId)).lowercase().trim()
        if (!isWorkerRunning(targetExtId)) return
        val worker = serviceWorkerRegistry?.getWorker(targetExtId) ?: return
        val genId = worker.workerGenerationId
        if (callbackId != null) {
            worker.addKeepalive("MESSAGE_RESPONSE", callbackId)
        }
        // ExtensionMessageRouter sends a structured transport envelope. Unwrap it once at
        // the V8 backend boundary so extension code receives the same message object as Chrome.
        val deliveredMessage = if (message.has("__payload__")) {
            message.optJSONObject("__payload__") ?: message.opt("__payload__")
        } else if (message.has("__payload")) {
            message.optJSONObject("__payload") ?: message.opt("__payload")
        } else {
            message
        }
        val effectiveTargetTabId = targetTabId
            ?: message.optString("__targetTabId__", "").takeIf { it.isNotBlank() }
            ?: message.optString("__targetTabId", "").takeIf { it.isNotBlank() }
            ?: senderTabId
        val effectiveSenderId = message.optString("__senderExtensionId__", message.optString("__senderExtensionId", targetExtId))
        val payload = JSONObject().apply {
            put("message", deliveredMessage)
            put("callbackId", callbackId)
            put("sender", JSONObject().apply {
                put("id", effectiveSenderId)
                if (senderTabId != null) put("tabId", senderTabId)
                if (effectiveTargetTabId != null) put("targetTabId", effectiveTargetTabId)
                val fId = if (message.has("__targetFrameId__")) message.optInt("__targetFrameId__", 0) else message.optInt("__targetFrameId", 0)
                put("frameId", fId)
            })
            val gen = message.optString("__targetGenerationId__", message.optString("__targetGenerationId", ""))
            if (gen.isNotBlank()) put("targetGenerationId", gen)
        }
        evaluateEvent(targetExtId, genId, "runtime.onMessage", payload)
    }

    override fun onResponseReceived(extensionId: String, callbackId: String, response: Any) {
        if (!isRuntimeInstantiated()) return
        val worker = serviceWorkerRegistry?.getWorker(extensionId)
        val genId = worker?.workerGenerationId ?: 1
        worker?.removeKeepalive(callbackId)
        val responseJson = when (response) {
            is JSONObject, is JSONArray -> response.toString()
            else -> JSONObject().put("response", response).toString()
        }
        resolveHostCall(
            extensionId = extensionId,
            generationId = genId,
            requestId = callbackId,
            resultJson = responseJson,
            errorMsg = ""
        )
    }

    // PortConnectionListener implementation for incoming port connections and messages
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
        if (!isWorkerRunning(extensionId)) return
        val worker = serviceWorkerRegistry?.getWorker(extensionId) ?: return
        val genId = worker.workerGenerationId
        worker.addKeepalive("PORT_CONNECTION", channelId)
        val payload = JSONObject().apply {
            put("channelId", channelId)
            put("name", portName)
            put("sender", JSONObject().apply {
                put("id", senderId)
                if (targetTabId != null) put("tabId", targetTabId)
            })
        }
        evaluateEvent(extensionId, genId, "runtime.onConnect", payload)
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
        val extId = targetExtensionId ?: return
        if (!isWorkerRunning(extId)) return
        val worker = serviceWorkerRegistry?.getWorker(extId) ?: return
        val genId = worker.workerGenerationId
        val payload = JSONObject().apply {
            put("channelId", channelId)
            put("message", message)
        }
        evaluateEvent(extId, genId, "port.onMessage", payload)
    }

    override fun onPortDisconnect(
        channelId: String,
        targetExtensionId: String?,
        targetContextType: ExtensionContextType?,
        targetTabId: String?,
        targetFrameId: Int?,
        targetDocumentId: String?
    ) {
        val extId = targetExtensionId ?: return
        val worker = serviceWorkerRegistry?.getWorker(extId)
        worker?.removeKeepalive(channelId)
        if (isWorkerRunning(extId)) {
            val genId = worker?.workerGenerationId ?: 1
            val payload = JSONObject().apply {
                put("channelId", channelId)
            }
            evaluateEvent(extId, genId, "port.onDisconnect", payload)
        }
    }

    /** Maps sensitive event families to the Chrome permission required to observe them. */
    private fun requiredEventPermission(eventName: String): String? {
        return when {
            eventName.startsWith("bookmarks.") -> "bookmarks"
            eventName.startsWith("history.") -> "history"
            eventName.startsWith("downloads.") -> "downloads"
            eventName.startsWith("cookies.") -> "cookies"
            eventName.startsWith("webRequest.") -> "webRequest"
            eventName.startsWith("declarativeNetRequest.") -> "declarativeNetRequest"
            eventName.startsWith("management.") -> "management"
            eventName.startsWith("notifications.") -> "notifications"
            eventName.startsWith("idle.") -> "idle"
            eventName.startsWith("sessions.") -> "sessions"
            eventName.startsWith("tabGroups.") -> "tabGroups"
            eventName.startsWith("topSites.") -> "topSites"
            eventName.startsWith("commands.") -> "commands"
            eventName.startsWith("tts.") -> "tts"
            eventName.startsWith("omnibox.") -> null
            eventName.startsWith("tabs.") -> null
            eventName.startsWith("windows.") -> null
            eventName.startsWith("runtime.") -> null
            eventName.startsWith("storage.") -> "storage"
            eventName.startsWith("action.") || eventName.startsWith("browserAction.") || eventName.startsWith("pageAction.") -> null
            eventName.startsWith("contextMenus.") -> null
            else -> null
        }
    }

    private fun resolveHostCall(extensionId: String, generationId: Int, requestId: String, resultJson: String, errorMsg: String) {
        // Never call back into native V8 on the same JNI stack that invoked HostApiCallback.
        // V8WorkerManager / RemoteV8WorkerClient posts the response onto the worker scheduler,
        // and only then calls the completion callback.
        try {
            val onDelivered: (Boolean) -> Unit = { delivered ->
                serviceWorkerRegistry?.completeRequest(
                    extensionId,
                    requestId,
                    delivered && errorMsg.isBlank()
                )
            }
            if (useIsolatedWorkerProcess) {
                remoteClientHolder.resolveHostCall(
                    extensionId, generationId, requestId, resultJson, errorMsg, onDelivered
                )
            } else {
                v8Runtime.workerManager.resolveHostCall(
                    extensionId, generationId, requestId, resultJson, errorMsg, onDelivered
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Deferred V8 host response failed for $extensionId/$requestId", t)
            serviceWorkerRegistry?.completeRequest(extensionId, requestId, false)
        }
    }

    private fun handleHostApiCall(
        extensionId: String,
        generationId: Int,
        apiName: String,
        requestId: String,
        payloadJson: String
    ) {
        if (serviceWorkerRegistry?.registerRequest(extensionId, requestId, generationId, activeConfig().hostCallTimeoutMs, apiName) == false) {
            resolveHostCall(extensionId, generationId, requestId, "", "WORKER_GENERATION_MISMATCH")
            return
        }
        val rawPayload = if (payloadJson.isNotBlank()) {
            try { JSONObject(payloadJson) } catch (_: Throwable) { null }
        } else null
        val args = when {
            rawPayload == null -> JSONArray()
            rawPayload.has("args") -> rawPayload.optJSONArray("args") ?: JSONArray()
            else -> JSONArray().put(rawPayload)
        }

        // 0. Event listener registration. This is intentionally synchronous so a
        // Service Worker that registers listeners at top-level is visible to the
        // host before external events are dispatched.
        if (apiName == "runtime.registerEventListener" || apiName == "runtime.unregisterEventListener") {
            val eventName = args.optString(0)
            if (eventName.isBlank()) {
                resolveHostCall(extensionId, generationId, requestId, "null", "Missing event name")
                return
            }
            if (apiName == "runtime.registerEventListener") {
                val requiredPermission = requiredEventPermission(eventName)
                val ext = extensionRegistry?.getExtension(extensionId)
                val granted = if (requiredPermission == null) {
                    true
                } else {
                    val reg = extensionRegistry
                    if (ext == null || reg == null || !reg.isExtensionEnabled(extensionId)) {
                        false
                    } else {
                        val acceptedPermissions = if (requiredPermission == "declarativeNetRequest") {
                            setOf(
                                "declarativeNetRequest",
                                "declarativeNetRequestWithHostAccess",
                                "declarativeNetRequestFeedback"
                            )
                        } else {
                            setOf(requiredPermission)
                        }
                        val manifestGranted = ext.permissions.any { perm ->
                            acceptedPermissions.any { it.equals(perm, ignoreCase = true) }
                        } || ext.hostPermissions.any { perm ->
                            acceptedPermissions.any { it.equals(perm, ignoreCase = true) }
                        }
                        manifestGranted
                    }
                }
                if (!granted) {
                    resolveHostCall(
                        extensionId, generationId, requestId, "",
                        "Permission denied for event $eventName"
                    )
                    return
                }
                eventManager?.addLazyListener(eventName, extensionId)
            } else {
                eventManager?.removeLazyListener(eventName, extensionId)
            }
            resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"ok\"}", "")
            return
        }

        // 1. Keepalive management
        if (apiName == "runtime.keepalive") {
            val action = args.optString(0)
            val handle = args.optString(1)
            val reason = args.optString(2)
            val worker = serviceWorkerRegistry?.getWorker(extensionId)
            val keepaliveTimeoutMs = activeConfig().eventKeepaliveTimeoutMs
            when (action) {
                "startWaitUntil" -> serviceWorkerRegistry?.addTimedKeepalive(
                    extensionId, "WAIT_UNTIL", handle, keepaliveTimeoutMs
                )
                "endWaitUntil" -> worker?.removeKeepalive(handle)
                "startMessageResponse" -> serviceWorkerRegistry?.addTimedKeepalive(
                    extensionId, "MESSAGE_RESPONSE", handle, keepaliveTimeoutMs
                )
                "endMessageResponse" -> worker?.removeKeepalive(handle)
                "startKeepalive" -> serviceWorkerRegistry?.addTimedKeepalive(
                    extensionId, reason.ifBlank { "MANUAL" }, handle, keepaliveTimeoutMs
                )
                "endKeepalive" -> worker?.removeKeepalive(handle)
            }
            resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"ok\"}", "")
            return
        }

        // 2. Message response from JS
        if (apiName == "runtime.sendResponse" || apiName == "runtime.response") {
            val callbackId = if (args.length() > 2) args.optString(1) else args.optString(0)
            val messageId = if (args.length() > 2) args.optString(0) else ""
            val response = if (args.length() > 2) (args.opt(2) ?: JSONObject()) else (args.opt(1) ?: JSONObject())
            if (callbackId.isNotBlank()) {
                messageRouter?.handleSendResponse(extensionId, callbackId, response)
                messageBus?.broadcastResponse(extensionId, callbackId, response)
            }
            val worker = serviceWorkerRegistry?.getWorker(extensionId)
            if (callbackId.isNotBlank()) worker?.removeKeepalive(callbackId)
            if (messageId.isNotBlank()) worker?.removeKeepalive(messageId)
            resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"ok\"}", "")
            return
        }

        // 3. Port connections
        if (apiName == "runtime.portConnect") {
            val targetId = args.optString(0)
            val channelId = args.optString(1)
            val portName = args.optString(2)
            portManager?.connect(
                extensionId = targetId,
                channelId = channelId,
                portName = portName,
                senderId = extensionId,
                targetContextType = ExtensionContextType.SERVICE_WORKER
            )
            val worker = serviceWorkerRegistry?.getWorker(extensionId)
            worker?.addKeepalive("PORT_CONNECTION", channelId)
            resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"ok\"}", "")
            return
        }

        if (apiName == "runtime.portPostMessage") {
            val channelId = args.optString(0)
            val messageObj = args.optJSONObject(1) ?: JSONObject().put("data", args.opt(1))
            portManager?.postMessage(channelId, messageObj, senderExtensionId = extensionId)
            resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"ok\"}", "")
            return
        }

        if (apiName == "runtime.portDisconnect") {
            val channelId = args.optString(0)
            portManager?.disconnect(channelId, senderExtensionId = extensionId)
            val worker = serviceWorkerRegistry?.getWorker(extensionId)
            worker?.removeKeepalive(channelId)
            resolveHostCall(extensionId, generationId, requestId, "{\"status\":\"ok\"}", "")
            return
        }

        // 4. Real host-backed fetch for native worker contexts.
        // Supports extension-local packaged resources (chrome-extension://<id>/..., relative paths),
        // data: URIs, and DNR/WebRequest-gated http(s) network fetches.
        if (apiName == "runtime.fetch") {
            val req = args.optJSONObject(0) ?: JSONObject()
            val initialUrl = req.optString("url", "").trim()
            if (initialUrl.isEmpty()) {
                resolveHostCall(extensionId, generationId, requestId, "", "Fetch URL is empty")
                return
            }

            // 4a. Extension-local packaged resources (critical for adblockers loading rulesets/JSON/WASM)
            if (isExtensionLocalFetchUrl(initialUrl)) {
                backendScope.launch {
                    val localResult = readLocalExtensionResource(extensionId, initialUrl)
                    if (localResult.errorMessage != null) {
                        resolveHostCall(extensionId, generationId, requestId, "", localResult.errorMessage)
                    } else {
                        resolveHostCall(extensionId, generationId, requestId, localResult.responseJson!!.toString(), "")
                    }
                }
                return
            }

            // 4b. data: URI support
            if (initialUrl.startsWith("data:", ignoreCase = true)) {
                backendScope.launch {
                    val dataResult = readDataUriResource(initialUrl)
                    if (dataResult.errorMessage != null) {
                        resolveHostCall(extensionId, generationId, requestId, "", dataResult.errorMessage)
                    } else {
                        resolveHostCall(extensionId, generationId, requestId, dataResult.responseJson!!.toString(), "")
                    }
                }
                return
            }

            if (!(initialUrl.startsWith("https://", true) || initialUrl.startsWith("http://", true))) {
                resolveHostCall(extensionId, generationId, requestId, "", "Only http(s), extension-local, and data: fetch URLs are supported")
                return
            }
            val isPrivate = workerPrivateModes[extensionId] == true
            if (networkPermissionChecker?.invoke(extensionId, initialUrl, isPrivate) != true) {
                resolveHostCall(extensionId, generationId, requestId, "", "Network request blocked by extension host permissions")
                return
            }
            val method = req.optString("method", "GET").uppercase()
            val headers = req.optJSONObject("headers") ?: JSONObject()
            val originalHeaders = mutableMapOf<String, String>()
            val headerNames = headers.names()
            if (headerNames != null) {
                for (i in 0 until headerNames.length()) {
                    val key = headerNames.optString(i, "")
                    if (key.isNotBlank()) originalHeaders[key] = headers.optString(key, "")
                }
            }
            val bodyText = if (req.isNull("body")) null else req.optString("body", "")
            val bodyBase64 = if (req.isNull("bodyBase64")) null else req.optString("bodyBase64", "").takeIf { it.isNotEmpty() }
            val adapter = webRequestAdapter
            val stableRequestId = adapter?.idMapper?.getOrCreateRequestId("service-worker:$extensionId:$generationId:$requestId") ?: requestId
            var currentUrl = initialUrl
            var currentHeaders = originalHeaders
            var redirectChain = mutableListOf(initialUrl)
            var redirectCount = 0
            var requestContext = ExtensionNetworkRequestContext(
                requestId = stableRequestId,
                url = currentUrl,
                method = method,
                resourceType = "xmlhttprequest",
                tabId = -1,
                frameId = 0,
                parentFrameId = -1,
                documentId = null,
                documentUrl = "chrome-extension://$extensionId",
                isPrivate = isPrivate,
                privateSessionId = null,
                requestHeaders = currentHeaders,
                isForMainFrame = false,
                initiator = "chrome-extension://$extensionId",
                origin = "chrome-extension://$extensionId",
                redirectChain = redirectChain,
                windowId = if (isPrivate) 2 else 1
            )
            var modifyRules = emptyList<DnrHeader>()
            var responseRules = emptyList<DnrHeader>()
            var decision: WebRequestInterceptResult = adapter?.interceptRequest(requestContext) ?: WebRequestInterceptResult.Continue
            while (decision is WebRequestInterceptResult.Redirect) {
                val target = decision.redirectUrl
                if (target.isBlank() || target == currentUrl || redirectChain.contains(target) || redirectCount >= 10) {
                    adapter?.notifyEvent("onErrorOccurred", requestContext, JSONObject().put("error", "DNR_REDIRECT_LOOP"))
                    resolveHostCall(extensionId, generationId, requestId, "", "DNR redirect loop")
                    return
                }
                adapter?.notifyEvent("onBeforeRedirect", requestContext, JSONObject().put("redirectUrl", target).put("extensionRedirect", true))
                redirectCount++
                redirectChain.add(target)
                currentUrl = target
                requestContext = requestContext.copy(url = currentUrl, redirectChain = redirectChain.toList())
                decision = adapter?.interceptRequest(requestContext) ?: WebRequestInterceptResult.Continue
            }
            if (decision is WebRequestInterceptResult.Blocked) {
                adapter?.notifyEvent("onErrorOccurred", requestContext, JSONObject().put("error", "net::ERR_BLOCKED_BY_CLIENT"))
                resolveHostCall(extensionId, generationId, requestId, "", "Network request blocked by declarativeNetRequest")
                return
            }
            if (decision is WebRequestInterceptResult.ModifyHeaders) {
                modifyRules = decision.requestHeaders
                responseRules = decision.responseHeaders
                currentHeaders = applyHeaderRules(currentHeaders, modifyRules)
                requestContext = requestContext.copy(requestHeaders = currentHeaders)
            }
            backendScope.launch {
                try {
                    val builder = Request.Builder().url(currentUrl)
                    currentHeaders.forEach { (key, value) -> builder.header(key, value) }
                    val contentType = originalHeaders.entries
                        .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
                        ?.value
                    val requestBody = when {
                        method in setOf("GET", "HEAD") -> null
                        bodyBase64 != null -> {
                            val bytes = android.util.Base64.decode(bodyBase64, android.util.Base64.DEFAULT)
                            bytes.toRequestBody((contentType ?: "application/octet-stream").toMediaTypeOrNull())
                        }
                        bodyText != null -> {
                            bodyText.toRequestBody((contentType ?: "text/plain; charset=utf-8").toMediaTypeOrNull())
                        }
                        else -> null
                    }
                    builder.method(method, requestBody)
                    val finalRequest = builder.build()
                    adapter?.notifyEvent("onBeforeSendHeaders", requestContext, headersToJson(currentHeaders, "requestHeaders"))
                    adapter?.notifyEvent("onSendHeaders", requestContext, headersToJson(currentHeaders, "requestHeaders"))
                    sharedOkHttpClient.newCall(finalRequest).execute().use { response ->
                        val responseHeaderMap = response.headers.toMultimap().mapValues { it.value.joinToString(", ") }
                        val finalResponseHeaders = applyHeaderRules(responseHeaderMap, responseRules)
                        adapter?.notifyEvent("onHeadersReceived", requestContext, headersToJson(finalResponseHeaders, "responseHeaders").put("statusCode", response.code))
                        adapter?.notifyEvent("onResponseStarted", requestContext)
                        val responseBody = response.body
                        val declaredLength = responseBody?.contentLength() ?: 0L
                        if (declaredLength > MAX_WORKER_FETCH_BYTES) {
                            throw IllegalStateException("Extension worker fetch response exceeds 16 MiB limit")
                        }
                        val bodyBytes = if (responseBody == null) {
                            ByteArray(0)
                        } else {
                            val out = java.io.ByteArrayOutputStream()
                            responseBody.byteStream().use { input ->
                                val buffer = ByteArray(8192)
                                var total = 0L
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    total += read
                                    if (total > MAX_WORKER_FETCH_BYTES) {
                                        throw IllegalStateException("Extension worker fetch response exceeds 16 MiB limit")
                                    }
                                    out.write(buffer, 0, read)
                                }
                            }
                            out.toByteArray()
                        }
                        val body = String(bodyBytes, Charsets.UTF_8)
                        val base64 = android.util.Base64.encodeToString(bodyBytes, android.util.Base64.NO_WRAP)
                        val responseHeaders = JSONObject()
                        finalResponseHeaders.forEach { (key, value) -> responseHeaders.put(key, value) }
                        val out = JSONObject().apply {
                            put("ok", response.isSuccessful)
                            put("status", response.code)
                            put("statusText", response.message)
                            put("url", response.request.url.toString())
                            put("body", body)
                            put("bodyBase64", base64)
                            put("headers", responseHeaders)
                        }
                        adapter?.notifyEvent("onCompleted", requestContext, JSONObject().put("statusCode", response.code))
                        resolveHostCall(extensionId, generationId, requestId, out.toString(), "")
                    }
                } catch (t: Throwable) {
                    adapter?.notifyEvent("onErrorOccurred", requestContext, JSONObject().put("error", t.message ?: "fetch failed"))
                    resolveHostCall(extensionId, generationId, requestId, "", t.message ?: "fetch failed")
                }
            }
            return
        }

        // 6. Worker timers. Native V8 has no browser event loop, so timers are owned by the
        // Android worker scheduler and only re-enter the isolate through nativeFireTimer().
        if (apiName == "runtime.setTimer") {
            val isInterval = args.optBoolean(0, false)
            val delayMs = args.optLong(1, 0L).coerceAtLeast(0L)
            val timerId = args.optInt(2, 0)
            val ok = if (useIsolatedWorkerProcess) {
                remoteClientHolder.scheduleNativeTimer(
                    extensionId = extensionId,
                    generationId = generationId,
                    isInterval = isInterval,
                    delayMs = delayMs,
                    timerId = timerId
                )
            } else {
                v8Runtime.workerManager.scheduleNativeTimer(
                    extensionId = extensionId,
                    generationId = generationId,
                    isInterval = isInterval,
                    delayMs = delayMs,
                    timerId = timerId
                )
            }
            resolveHostCall(
                extensionId, generationId, requestId,
                if (ok) "{\"status\":\"ok\"}" else "",
                if (ok) "" else "Worker generation mismatch"
            )
            return
        }

        if (apiName == "runtime.clearTimer") {
            val timerId = args.optInt(0, 0)
            val ok = if (useIsolatedWorkerProcess) {
                remoteClientHolder.clearNativeTimer(extensionId, generationId, timerId)
            } else {
                v8Runtime.workerManager.clearNativeTimer(extensionId, generationId, timerId)
            }
            resolveHostCall(
                extensionId, generationId, requestId,
                if (ok) "{\"status\":\"ok\"}" else "",
                if (ok) "" else "Worker generation mismatch"
            )
            return
        }

        // 6. General Chrome API calls via cached per-extension RuntimeBridge off the Main thread
        val cleanExtId = extensionId.lowercase().trim()
        val bridge = workerBridges[cleanExtId] ?: run {
            val created = extensionBridgeProvider?.invoke(this, extensionId, ExtensionContextType.SERVICE_WORKER)
                ?: contextAwareRuntimeBridgeProvider?.invoke(this, ExtensionContextType.SERVICE_WORKER)
                ?: runtimeBridgeProvider?.invoke(this)
            (created as? RuntimeBridge)?.also { candidate ->
                val swPath = extensionRegistry?.getExtension(extensionId)?.backgroundSpec?.serviceWorker
                    ?.trim()?.removePrefix("/")?.ifBlank { "background.js" } ?: "background.js"
                candidate.updateCurrentUrl("chrome-extension://$extensionId/$swPath")
                val raced = workerBridges.putIfAbsent(cleanExtId, candidate)
                if (raced != null && raced !== candidate) {
                    runCatching { candidate.dispose() }
                }
            }
            workerBridges[cleanExtId]
        }

        if (apiName == "runtime.sendMessage" && bridge is RuntimeBridge) {
            val sender = bridge.buildSender(extensionId)
            val targetExtId = args.optString(0, extensionId).ifBlank { extensionId }
            val rawMsg = if (args.length() > 1) args.opt(1) else args.opt(0)
            val message = if (rawMsg is JSONObject) rawMsg else JSONObject().put("__is_wrapped__", true).put("value", rawMsg)
            val router = messageRouter
            if (router != null) {
                router.handleSendMessage(
                    sender = sender,
                    targetExtensionId = targetExtId,
                    payload = message,
                    callbackId = requestId,
                    expectsResponse = true
                ) { response, error ->
                    if (error != null) {
                        resolveHostCall(extensionId, generationId, requestId, "", error)
                    } else {
                        val json = when (response) {
                            is JSONObject, is JSONArray -> response.toString()
                            null -> "null"
                            is String -> JSONObject.quote(response)
                            is Number, is Boolean -> response.toString()
                            else -> JSONObject.wrap(response)?.toString() ?: "null"
                        }
                        resolveHostCall(extensionId, generationId, requestId, json, "")
                    }
                }
            } else {
                messageBus?.broadcastMessage(sender, message, requestId)
                resolveHostCall(extensionId, generationId, requestId, "null", "")
            }
            return
        }

        if (bridge is RuntimeBridge) {
            val sender = bridge.buildSender(extensionId)
            backendScope.launch {
                try {
                    val result = bridge.jsRouter.handleCall(
                        sender = sender,
                        api = apiName,
                        args = args,
                        isPrivate = sender.isPrivate,
                        privateSessionId = sender.privateSessionId,
                        browserDelegate = bridge.delegate
                    )
                    val resultJson = when (result) {
                        is JSONObject, is JSONArray -> result.toString()
                        null -> "null"
                        is String -> JSONObject.quote(result)
                        is Number, is Boolean -> result.toString()
                        else -> JSONObject.wrap(result)?.toString() ?: "null"
                    }
                    resolveHostCall(
                        extensionId = extensionId,
                        generationId = generationId,
                        requestId = requestId,
                        resultJson = resultJson,
                        errorMsg = ""
                    )
                } catch (e: Throwable) {
                    resolveHostCall(
                        extensionId = extensionId,
                        generationId = generationId,
                        requestId = requestId,
                        resultJson = "",
                        errorMsg = e.message ?: "Host API call failed"
                    )
                }
            }
        } else {
            Log.e(TAG, "Host API call failed: Bridge not available for extensionId=$extensionId, api=$apiName")
            resolveHostCall(
                extensionId = extensionId,
                generationId = generationId,
                requestId = requestId,
                resultJson = "",
                errorMsg = "Bridge not available"
            )
        }
    }

    /**
     * Collect statically imported extension modules for native V8's real ES-module resolver.
     * V8, not this regex, performs the actual parsing/linking/evaluation; the regex only finds
     * file dependencies so the embedder can provide their bytes synchronously to the resolver.
     */
    private fun buildModuleSourcesBlob(parsedExtension: ParsedExtension, entryPath: String, entrySource: String): String {
        val root = ExtensionDirectoryResolver.getExtensionDir(context, parsedExtension.id, parsedExtension.name)
        val seen = LinkedHashMap<String, String>()
        val queue = ArrayDeque<String>()
        queue.add(normalizeModuleKey(entryPath))

        while (queue.isNotEmpty()) {
            val key = queue.removeFirst()
            if (seen.containsKey(key)) continue
            val file = ExtensionDirectoryResolver.findFileCaseInsensitive(root, key) ?: continue
            if (!file.isFile) continue
            val source = try { file.readText() } catch (_: Throwable) { continue }
            seen[key] = source

            val imports = linkedSetOf<String>()
            val patterns = listOf(
                Regex("""\bimport\s+(?:[\s\S]*?\s+from\s*)?["']([^"']+)["']"""),
                Regex("""\bexport\s+(?:\*|\{[\s\S]*?\})\s+from\s+["']([^"']+)["']"""),
                Regex("""\bimport\s*\(\s*["']([^"']+)["']\s*\)""")
            )
            for (pattern in patterns) {
                pattern.findAll(source).forEach { m ->
                    val spec = m.groupValues.getOrNull(1).orEmpty()
                    if (spec.isNotBlank()) imports += spec
                }
            }
            for (specifier in imports) {
                resolveModuleKey(key, specifier)?.let { resolved ->
                    if (!seen.containsKey(resolved)) queue.add(resolved)
                }
            }
        }

        // Always use the source passed by the caller as the authoritative entry bytes.
        seen[normalizeModuleKey(entryPath)] = entrySource

        val out = StringBuilder()
        for ((key, source) in seen) {
            out.append(key.length).append(':').append(key)
            out.append(source.toByteArray(Charsets.UTF_8).size).append(':').append(source)
        }
        return out.toString()
    }

    private fun normalizeModuleKey(path: String): String {
        return path.replace('\\', '/').trimStart('/').replace(Regex("/+/"), "/")
    }

    private fun resolveModuleKey(referrer: String, specifier: String): String? {
        val raw = specifier.trim().substringBefore('#').substringBefore('?')
        if (raw.isEmpty()) return null
        if (raw.startsWith("chrome-extension://", ignoreCase = true) ||
            raw.startsWith("swift-extension://", ignoreCase = true) ||
            raw.startsWith("moz-extension://", ignoreCase = true)
        ) {
            val idx = raw.indexOf('/', raw.indexOf("://") + 3)
            return if (idx >= 0) normalizeModuleKey(raw.substring(idx + 1)) else null
        }
        if (raw.startsWith("/")) return normalizeModuleKey(raw)
        if (raw.startsWith(".")) {
            val base = referrer.substringBeforeLast('/', "")
            val combined = if (base.isBlank()) raw else "$base/$raw"
            val parts = ArrayList<String>()
            for (part in combined.replace('\\', '/').split('/')) {
                when (part) {
                    "", "." -> Unit
                    ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex) else return null
                    else -> parts += part
                }
            }
            return parts.joinToString("/")
        }
        // Bare specifiers are not valid extension-relative module URLs.
        return null
    }

    internal fun shouldStreamScriptFromDisk(diskEntry: Pair<String, java.io.File>?): Boolean {
        return diskEntry != null && diskEntry.second.length() >= DISK_STREAM_SCRIPT_THRESHOLD_BYTES
    }

    internal fun resolveDiskScriptFile(parsedExtension: ParsedExtension, scriptPath: String): Pair<String, java.io.File>? {
        val extDir = ExtensionDirectoryResolver.getExtensionDir(context, parsedExtension.id, parsedExtension.name)
        val file = ExtensionDirectoryResolver.findFileCaseInsensitive(extDir, scriptPath) ?: return null
        if (!file.exists() || !file.isFile) return null
        val canonicalRoot = extDir.canonicalFile.path.trimEnd(java.io.File.separatorChar) + java.io.File.separator
        val canonicalFile = file.canonicalFile
        if (!canonicalFile.path.startsWith(canonicalRoot)) return null
        val rel = canonicalFile.path.removePrefix(canonicalRoot).replace('\\', '/')
        if (rel.isBlank()) return null
        return rel to canonicalFile
    }

    private fun loadExtensionScript(parsedExtension: ParsedExtension, scriptPath: String): String {
        val extDir = ExtensionDirectoryResolver.getExtensionDir(context, parsedExtension.id, parsedExtension.name)
        val file = ExtensionDirectoryResolver.findFileCaseInsensitive(extDir, scriptPath)
        return if (file != null && file.exists()) {
            try { file.readText() } catch (e: Exception) { "" }
        } else ""
    }

    internal data class LocalFetchResult(
        val responseJson: JSONObject? = null,
        val errorMessage: String? = null
    )

    internal fun isExtensionLocalFetchUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("chrome-extension://", ignoreCase = true) ||
            trimmed.startsWith("swift-extension://", ignoreCase = true)
        ) {
            return true
        }
        if (trimmed.startsWith("/")) return true
        if (trimmed.startsWith("./") || trimmed.startsWith("../")) return true
        // Relative path without any URI scheme (exclude http:, https:, data:, blob:, file:, javascript:, etc.)
        val schemeIdx = trimmed.indexOf(':')
        if (schemeIdx < 0) return true
        val slashIdx = trimmed.indexOf('/')
        return slashIdx >= 0 && slashIdx < schemeIdx
    }

    internal fun readLocalExtensionResource(extensionId: String, rawUrl: String): LocalFetchResult {
        return try {
            val trimmed = rawUrl.trim()
            val cleanExtId = extensionId.trim()
            val rawPath = when {
                trimmed.startsWith("chrome-extension://", ignoreCase = true) ||
                    trimmed.startsWith("swift-extension://", ignoreCase = true) -> {
                    val afterScheme = trimmed.substringAfter("://")
                    val slashIdx = afterScheme.indexOf('/')
                    val host = if (slashIdx >= 0) afterScheme.substring(0, slashIdx) else afterScheme
                    if (!host.equals(cleanExtId, ignoreCase = true)) {
                        return LocalFetchResult(errorMessage = "Cross-extension fetch is not allowed")
                    }
                    if (slashIdx >= 0) afterScheme.substring(slashIdx + 1) else ""
                }
                else -> trimmed
            }

            val withoutFragment = rawPath.substringBefore('#')
            val withoutQuery = withoutFragment.substringBefore('?')
            val decoded = android.net.Uri.decode(withoutQuery) ?: withoutQuery
            val normalizedRelative = decoded.replace('\\', '/').trimStart('/')

            if (normalizedRelative.isBlank() || !PathSanitizer.isSafeRelativePath(normalizedRelative)) {
                return LocalFetchResult(errorMessage = "Invalid extension resource path: $rawUrl")
            }

            val ext = extensionRegistry?.getExtension(cleanExtId)
            val extDir = ExtensionDirectoryResolver.getExtensionDir(context, cleanExtId, ext?.name)
            val canonicalUrl = "chrome-extension://$cleanExtId/$normalizedRelative"
            val targetFile = ExtensionDirectoryResolver.findFileCaseInsensitive(extDir, normalizedRelative)

            if (targetFile == null || !targetFile.exists() || !targetFile.isFile) {
                val notFound = JSONObject().apply {
                    put("ok", false)
                    put("status", 404)
                    put("statusText", "Not Found")
                    put("url", canonicalUrl)
                    put("body", "")
                    put("bodyBase64", "")
                    put("headers", JSONObject())
                }
                return LocalFetchResult(responseJson = notFound)
            }

            val canonicalRoot = extDir.canonicalFile.path.trimEnd(java.io.File.separatorChar) + java.io.File.separator
            val canonicalTarget = targetFile.canonicalFile.path
            if (!canonicalTarget.startsWith(canonicalRoot)) {
                return LocalFetchResult(errorMessage = "Extension resource escapes extension root")
            }

            if (targetFile.length() > MAX_WORKER_FETCH_BYTES) {
                return LocalFetchResult(errorMessage = "Extension worker fetch resource exceeds 16 MiB limit")
            }

            val bytes = targetFile.readBytes()
            val bodyText = String(bytes, Charsets.UTF_8)
            val bodyBase64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            val mimeType = inferLocalMimeType(normalizedRelative)
            val headers = JSONObject().apply {
                put("content-type", mimeType)
                put("content-length", bytes.size.toString())
            }
            val out = JSONObject().apply {
                put("ok", true)
                put("status", 200)
                put("statusText", "OK")
                put("url", canonicalUrl)
                put("body", bodyText)
                put("bodyBase64", bodyBase64)
                put("headers", headers)
            }
            LocalFetchResult(responseJson = out)
        } catch (t: Throwable) {
            LocalFetchResult(errorMessage = t.message ?: "Failed to read extension resource")
        }
    }

    internal fun readDataUriResource(dataUrl: String): LocalFetchResult {
        return try {
            val commaIdx = dataUrl.indexOf(',')
            if (commaIdx < 0) {
                return LocalFetchResult(errorMessage = "Malformed data: URI")
            }
            val meta = dataUrl.substring(5, commaIdx)
            val payload = dataUrl.substring(commaIdx + 1)
            val isBase64 = meta.endsWith(";base64", ignoreCase = true)
            val mimeType = meta.removeSuffix(";base64").removeSuffix(";BASE64").ifBlank { "text/plain;charset=utf-8" }
            val bytes = if (isBase64) {
                android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
            } else {
                (android.net.Uri.decode(payload) ?: payload).toByteArray(Charsets.UTF_8)
            }
            if (bytes.size.toLong() > MAX_WORKER_FETCH_BYTES) {
                return LocalFetchResult(errorMessage = "data: URI exceeds 16 MiB limit")
            }
            val out = JSONObject().apply {
                put("ok", true)
                put("status", 200)
                put("statusText", "OK")
                put("url", dataUrl)
                put("body", String(bytes, Charsets.UTF_8))
                put("bodyBase64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                put("headers", JSONObject().put("content-type", mimeType))
            }
            LocalFetchResult(responseJson = out)
        } catch (t: Throwable) {
            LocalFetchResult(errorMessage = t.message ?: "Failed to decode data: URI")
        }
    }

    private fun inferLocalMimeType(path: String): String {
        return when (path.substringAfterLast('.', "").lowercase()) {
            "json" -> "application/json; charset=utf-8"
            "js", "mjs" -> "text/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "html", "htm" -> "text/html; charset=utf-8"
            "txt", "list" -> "text/plain; charset=utf-8"
            "xml" -> "application/xml; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "wasm" -> "application/wasm"
            else -> "application/octet-stream"
        }
    }
}
