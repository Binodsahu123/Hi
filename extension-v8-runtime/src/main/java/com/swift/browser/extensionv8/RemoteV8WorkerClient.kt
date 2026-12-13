package com.swift.browser.extensionv8

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Per-extension native crash circuit breaker.
 * If an extension's MV3 Service Worker causes repeated native `:v8worker` process deaths
 * within a rolling time window, this breaker quarantines that extension temporarily so it
 * cannot crash-loop the isolated `:v8worker` host or affect other extensions.
 */
class V8CrashCircuitBreaker(
    private val maxNativeCrashesInWindow: Int = 2,
    private val windowMs: Long = 120_000L,
    private val quarantineDurationMs: Long = 10 * 60_000L,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val crashTimestamps = ConcurrentHashMap<String, MutableList<Long>>()
    private val quarantinedUntil = ConcurrentHashMap<String, Long>()

    fun recordCrash(extensionId: String): Boolean {
        val key = extensionId.lowercase().trim()
        if (key.isBlank()) return false
        val now = clock()
        val list = crashTimestamps.computeIfAbsent(key) { mutableListOf() }
        val tripped = synchronized(list) {
            list.removeAll { now - it > windowMs }
            list.add(now)
            list.size >= maxNativeCrashesInWindow
        }
        if (tripped) {
            quarantinedUntil[key] = now + quarantineDurationMs
        }
        return tripped
    }

    fun isQuarantined(extensionId: String): Boolean {
        val key = extensionId.lowercase().trim()
        val until = quarantinedUntil[key] ?: return false
        if (clock() >= until) {
            quarantinedUntil.remove(key, until)
            return false
        }
        return true
    }

    fun clear(extensionId: String) {
        val key = extensionId.lowercase().trim()
        crashTimestamps.remove(key)
        quarantinedUntil.remove(key)
    }

    fun clearAll() {
        crashTimestamps.clear()
        quarantinedUntil.clear()
    }
}

/**
 * Main-process Binder client for [V8WorkerProcessService] (`android:process=":v8worker"`).
 *
 * Ensures `libNativeScript.so` is NEVER loaded into Swift Browser's main UI/WebView process.
 * Handles unexpected `:v8worker` native process deaths gracefully via [IBinder.DeathRecipient],
 * automatically notifying callbacks and updating [crashCircuitBreaker] without crashing the browser.
 */
class RemoteV8WorkerClient(
    private val context: Context,
    val config: V8RuntimeConfig = V8RuntimeConfig(),
    val crashCircuitBreaker: V8CrashCircuitBreaker = V8CrashCircuitBreaker()
) {
    companion object {
        private const val TAG = "RemoteV8WorkerClient"
        private const val BIND_TIMEOUT_MS = 10_000L
    }

    private val appContext = context.applicationContext ?: context
    private val bindLock = Any()
    private val ipcExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OrionV8Ipc").apply { isDaemon = true }
    }

    @Volatile
    private var service: IV8WorkerService? = null
    @Volatile
    private var bound = false
    @Volatile
    private var connectLatch: CountDownLatch? = null
    @Volatile
    private var cachedStatus: String = "NATIVE_V8_STANDBY"
    private val shutdownRequested = AtomicBoolean(false)

    // Tracks workers currently live inside the remote :v8worker process (extId -> generationId).
    private val remoteWorkers = ConcurrentHashMap<String, Int>()
    private val pendingStartCallbacks = ConcurrentHashMap<String, MutableList<(Boolean, String?) -> Unit>>()
    private val pendingEventCallbacks = ConcurrentHashMap<String, (Boolean) -> Unit>()

    var onHostApiCall: ((String, Int, String, String, String) -> Unit)? = null
    var onWorkerCrash: ((String, String) -> Unit)? = null
    var onConsoleLog: ((String, Int, String, String) -> Unit)? = null

    private val hostCallback = object : IV8WorkerHostCallback.Stub() {
        override fun onWorkerStartupResult(
            extensionId: String,
            generationId: Int,
            success: Boolean,
            errorMsg: String?
        ) {
            if (success) {
                remoteWorkers[extensionId] = generationId
            } else {
                remoteWorkers.remove(extensionId, generationId)
            }
            val key = "$extensionId#$generationId"
            val callbacks = synchronized(pendingStartCallbacks) {
                pendingStartCallbacks.remove(key)?.toList() ?: emptyList()
            }
            callbacks.forEach { cb ->
                runCatching { cb(success, errorMsg?.takeIf { it.isNotBlank() }) }
            }
        }

        override fun onEventResult(
            extensionId: String,
            generationId: Int,
            eventId: String,
            success: Boolean
        ) {
            pendingEventCallbacks.remove(eventId)?.let { cb ->
                runCatching { cb(success) }
            }
        }

        override fun onHostApiCall(
            extensionId: String,
            generationId: Int,
            apiName: String,
            requestId: String,
            payloadOrPath: String?,
            isFilePath: Boolean
        ) {
            val payload = V8IpcPayloadCodec.decode(appContext, payloadOrPath, isFilePath)
            runCatching {
                onHostApiCall?.invoke(extensionId, generationId, apiName, requestId, payload)
            }.onFailure { err ->
                Log.e(TAG, "Host API dispatch error for $extensionId/$apiName", err)
            }
        }

        override fun onWorkerCrash(extensionId: String, generationId: Int, reason: String?) {
            remoteWorkers.remove(extensionId, generationId)
            val msg = reason?.takeIf { it.isNotBlank() } ?: "Remote V8 worker failed"
            runCatching { onWorkerCrash?.invoke(extensionId, msg) }
        }

        override fun onConsoleLog(extensionId: String, generationId: Int, level: String?, message: String?) {
            runCatching {
                onConsoleLog?.invoke(extensionId, generationId, level ?: "log", message.orEmpty())
            }
        }
    }

    private val deathRecipient = IBinder.DeathRecipient {
        Log.e(TAG, "REMOTE_V8_PROCESS_DIED: Isolated :v8worker process terminated natively; main browser process unaffected!")
        handleRemoteProcessDeath("REMOTE_V8_PROCESS_DIED")
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val proxy = IV8WorkerService.Stub.asInterface(binder)
            synchronized(bindLock) {
                service = proxy
                bound = proxy != null
                if (binder != null) {
                    runCatching { binder.linkToDeath(deathRecipient, 0) }
                }
                if (proxy != null) {
                    runCatching { proxy.setHostCallback(hostCallback) }
                    cachedStatus = runCatching { proxy.backendStatus }.getOrDefault("NATIVE_V8_LOADED")
                }
                connectLatch?.countDown()
            }
            Log.i(TAG, "Connected to isolated :v8worker process service")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Disconnected from isolated :v8worker process service")
            handleRemoteProcessDeath("REMOTE_V8_PROCESS_DISCONNECTED")
        }

        override fun onBindingDied(name: ComponentName?) {
            Log.w(TAG, "Binding died for isolated :v8worker process service")
            handleRemoteProcessDeath("REMOTE_V8_BINDING_DIED")
        }
    }

    private fun handleRemoteProcessDeath(reason: String) {
        val affectedWorkers: Map<String, Int>
        val startCallbacksToFail: List<(Boolean, String?) -> Unit>
        val eventCallbacksToFail: List<(Boolean) -> Unit>

        synchronized(bindLock) {
            service = null
            bound = false
            cachedStatus = "NATIVE_V8_RECOVERING"
            connectLatch?.countDown()
            connectLatch = null
        }

        affectedWorkers = HashMap(remoteWorkers)
        remoteWorkers.clear()

        val startingExtensionIds: Set<String>
        startCallbacksToFail = synchronized(pendingStartCallbacks) {
            startingExtensionIds = pendingStartCallbacks.keys
                .map { it.substringBeforeLast('#') }
                .toSet()
            val all = pendingStartCallbacks.values.flatten()
            pendingStartCallbacks.clear()
            all
        }
        eventCallbacksToFail = pendingEventCallbacks.values.toList()
        pendingEventCallbacks.clear()

        // Attribute native crash to newly-starting extension(s) if a startup was in flight,
        // otherwise attribute to active workers running inside the died :v8worker process.
        val crashTargets = if (startingExtensionIds.isNotEmpty()) startingExtensionIds else affectedWorkers.keys
        for (extId in crashTargets) {
            val quarantined = crashCircuitBreaker.recordCrash(extId)
            if (quarantined) {
                Log.w(TAG, "Extension $extId quarantined in V8 circuit breaker after repeated :v8worker deaths")
            }
        }

        startCallbacksToFail.forEach { cb ->
            runCatching { cb(false, reason) }
        }
        eventCallbacksToFail.forEach { cb ->
            runCatching { cb(false) }
        }
        if (!shutdownRequested.get()) {
            for (extId in affectedWorkers.keys) {
                // Extensions with an in-flight startWorker callback handle startup failure via
                // startCallbacksToFail -> Mv3ServiceWorkerLifecycleCoordinator retry/quarantine.
                if (extId !in startingExtensionIds) {
                    runCatching { onWorkerCrash?.invoke(extId, reason) }
                }
            }
        }
    }

    private fun getOrBindService(): IV8WorkerService? {
        if (!V8NativeBridge.nativeRuntimeEnabled || shutdownRequested.get()) return null
        service?.let { existing ->
            if (existing.asBinder().isBinderAlive) return existing
        }

        val latch: CountDownLatch
        synchronized(bindLock) {
            service?.let { existing ->
                if (existing.asBinder().isBinderAlive) return existing
            }
            val existingLatch = connectLatch
            if (existingLatch != null && existingLatch.count > 0) {
                latch = existingLatch
            } else {
                latch = CountDownLatch(1)
                connectLatch = latch
                val intent = Intent(appContext, V8WorkerProcessService::class.java)
                val bindStarted = try {
                    appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                } catch (t: Throwable) {
                    Log.e(TAG, "bindService(:v8worker) threw", t)
                    false
                }
                if (!bindStarted) {
                    connectLatch = null
                    cachedStatus = "NATIVE_V8_BIND_FAILED"
                    return null
                }
            }
        }

        val isMainThread = try {
            android.os.Looper.getMainLooper() != null &&
                android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        } catch (_: Throwable) {
            false
        }
        if (isMainThread) {
            Log.w(TAG, "getOrBindService() called on Main thread; skipping blocking await to prevent ServiceConnection deadlock")
            return service?.takeIf { it.asBinder().isBinderAlive }
        }

        runCatching { latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        return service?.takeIf { it.asBinder().isBinderAlive }
    }

    fun isQuarantined(extensionId: String): Boolean = crashCircuitBreaker.isQuarantined(extensionId)

    fun clearQuarantine(extensionId: String) = crashCircuitBreaker.clear(extensionId)

    fun ensureReady(): Boolean {
        val svc = getOrBindService() ?: return false
        return try {
            val ok = svc.ensureReady()
            cachedStatus = runCatching { svc.backendStatus }.getOrDefault(if (ok) "NATIVE_V8_READY" else "NATIVE_V8_FAILED")
            ok
        } catch (t: Throwable) {
            Log.w(TAG, "ensureReady IPC failed; attempting single :v8worker rebind", t)
            handleRemoteProcessDeath("REMOTE_V8_IPC_ERROR")
            if (shutdownRequested.get()) return false
            val reboundSvc = getOrBindService() ?: return false
            try {
                val ok = reboundSvc.ensureReady()
                cachedStatus = runCatching { reboundSvc.backendStatus }.getOrDefault(if (ok) "NATIVE_V8_READY" else "NATIVE_V8_FAILED")
                ok
            } catch (retryErr: Throwable) {
                Log.e(TAG, "ensureReady retry IPC failed", retryErr)
                handleRemoteProcessDeath("REMOTE_V8_IPC_ERROR")
                false
            }
        }
    }

    fun backendStatus(): String {
        val svc = service?.takeIf { it.asBinder().isBinderAlive }
        return if (svc != null) {
            runCatching { svc.backendStatus }.getOrDefault(cachedStatus)
        } else {
            cachedStatus
        }
    }

    fun startWorker(
        extensionId: String,
        scriptPath: String,
        generationId: Int,
        bootstrapScript: String,
        scriptContent: String,
        isModule: Boolean,
        isPrivate: Boolean,
        moduleSourcesBlob: String,
        extensionRootPath: String,
        onStartupResult: (Boolean, String?) -> Unit
    ) {
        val isMainThread = try {
            android.os.Looper.getMainLooper() != null &&
                android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        } catch (_: Throwable) {
            false
        }
        if (isMainThread) {
            ipcExecutor.execute {
                startWorkerInternal(
                    extensionId = extensionId,
                    scriptPath = scriptPath,
                    generationId = generationId,
                    bootstrapScript = bootstrapScript,
                    scriptContent = scriptContent,
                    isModule = isModule,
                    isPrivate = isPrivate,
                    moduleSourcesBlob = moduleSourcesBlob,
                    extensionRootPath = extensionRootPath,
                    allowRebindRetry = true,
                    onStartupResult = onStartupResult
                )
            }
            return
        }
        startWorkerInternal(
            extensionId = extensionId,
            scriptPath = scriptPath,
            generationId = generationId,
            bootstrapScript = bootstrapScript,
            scriptContent = scriptContent,
            isModule = isModule,
            isPrivate = isPrivate,
            moduleSourcesBlob = moduleSourcesBlob,
            extensionRootPath = extensionRootPath,
            allowRebindRetry = true,
            onStartupResult = onStartupResult
        )
    }

    private fun startWorkerInternal(
        extensionId: String,
        scriptPath: String,
        generationId: Int,
        bootstrapScript: String,
        scriptContent: String,
        isModule: Boolean,
        isPrivate: Boolean,
        moduleSourcesBlob: String,
        extensionRootPath: String,
        allowRebindRetry: Boolean,
        onStartupResult: (Boolean, String?) -> Unit
    ) {
        if (crashCircuitBreaker.isQuarantined(extensionId)) {
            onStartupResult(false, "EXTENSION_V8_QUARANTINED")
            return
        }
        val svc = getOrBindService()
        if (svc == null) {
            onStartupResult(false, "Unable to bind isolated :v8worker process")
            return
        }

        val key = "$extensionId#$generationId"
        synchronized(pendingStartCallbacks) {
            pendingStartCallbacks.getOrPut(key) { mutableListOf() }.add(onStartupResult)
        }
        remoteWorkers[extensionId] = generationId

        try {
            val bootEnc = V8IpcPayloadCodec.encode(appContext, bootstrapScript, "boot")
            val scriptEnc = V8IpcPayloadCodec.encode(appContext, scriptContent, "script")
            val modEnc = V8IpcPayloadCodec.encode(appContext, moduleSourcesBlob, "mods")
            svc.startWorker(
                extensionId,
                scriptPath,
                generationId,
                bootEnc.value,
                bootEnc.isFilePath,
                scriptEnc.value,
                scriptEnc.isFilePath,
                isModule,
                isPrivate,
                modEnc.value,
                modEnc.isFilePath,
                extensionRootPath,
                config.maxHeapMemoryMb
            )
        } catch (t: Throwable) {
            Log.w(TAG, "startWorker IPC failed for $extensionId (allowRebindRetry=$allowRebindRetry)", t)
            if (allowRebindRetry && !shutdownRequested.get()) {
                val removedList = synchronized(pendingStartCallbacks) {
                    val list = pendingStartCallbacks[key]
                    if (list != null) {
                        val removed = list.remove(onStartupResult)
                        if (list.isEmpty()) pendingStartCallbacks.remove(key)
                        removed
                    } else false
                }
                remoteWorkers.remove(extensionId, generationId)
                handleRemoteProcessDeath("REMOTE_V8_START_IPC_FAILED")
                if (removedList) {
                    startWorkerInternal(
                        extensionId = extensionId,
                        scriptPath = scriptPath,
                        generationId = generationId,
                        bootstrapScript = bootstrapScript,
                        scriptContent = scriptContent,
                        isModule = isModule,
                        isPrivate = isPrivate,
                        moduleSourcesBlob = moduleSourcesBlob,
                        extensionRootPath = extensionRootPath,
                        allowRebindRetry = false,
                        onStartupResult = onStartupResult
                    )
                    return
                }
            }
            handleRemoteProcessDeath("REMOTE_V8_START_IPC_FAILED")
        }
    }

    fun evaluateEvent(
        extensionId: String,
        generationId: Int,
        eventName: String,
        payload: Any?,
        callback: ((Boolean) -> Unit)? = null
    ) {
        val svc = service?.takeIf { it.asBinder().isBinderAlive }
        if (svc == null || remoteWorkers[extensionId] != generationId) {
            callback?.invoke(false)
            return
        }
        val payloadJson = when (payload) {
            is JSONObject -> payload.toString()
            is String -> if (payload.startsWith("{") || payload.startsWith("[")) payload else JSONObject.quote(payload)
            null -> "null"
            else -> JSONObject.wrap(payload)?.toString() ?: payload.toString()
        }
        val eventId = UUID.randomUUID().toString()
        if (callback != null) {
            pendingEventCallbacks[eventId] = callback
        }
        try {
            val encoded = V8IpcPayloadCodec.encode(appContext, payloadJson, "evt")
            svc.evaluateEvent(extensionId, generationId, eventId, eventName, encoded.value, encoded.isFilePath)
        } catch (t: Throwable) {
            pendingEventCallbacks.remove(eventId)
            Log.e(TAG, "evaluateEvent IPC failed for $extensionId/$eventName", t)
            handleRemoteProcessDeath("REMOTE_V8_EVENT_IPC_FAILED")
            callback?.invoke(false)
        }
    }

    fun resolveHostCall(
        extensionId: String,
        generationId: Int,
        requestId: String,
        resultJson: String,
        errorMsg: String,
        onDelivered: ((Boolean) -> Unit)? = null
    ) {
        val svc = service?.takeIf { it.asBinder().isBinderAlive }
        if (svc == null || remoteWorkers[extensionId] != generationId) {
            onDelivered?.invoke(false)
            return
        }
        try {
            val encoded = V8IpcPayloadCodec.encode(appContext, resultJson, "host_res")
            svc.resolveHostCall(extensionId, generationId, requestId, encoded.value, encoded.isFilePath, errorMsg)
            onDelivered?.invoke(true)
        } catch (t: Throwable) {
            Log.w(TAG, "resolveHostCall IPC failed for $extensionId/$requestId", t)
            onDelivered?.invoke(false)
        }
    }

    fun scheduleNativeTimer(extensionId: String, generationId: Int, isInterval: Boolean, delayMs: Long, timerId: Int): Boolean {
        val svc = service?.takeIf { it.asBinder().isBinderAlive } ?: return false
        return runCatching { svc.scheduleNativeTimer(extensionId, generationId, isInterval, delayMs, timerId) }.getOrDefault(false)
    }

    fun clearNativeTimer(extensionId: String, generationId: Int, timerId: Int): Boolean {
        val svc = service?.takeIf { it.asBinder().isBinderAlive } ?: return false
        return runCatching { svc.clearNativeTimer(extensionId, generationId, timerId) }.getOrDefault(false)
    }

    fun terminateWorker(extensionId: String, generationId: Int = 0) {
        val svc = service?.takeIf { it.asBinder().isBinderAlive } ?: return
        runCatching { svc.terminateWorker(extensionId, generationId) }
    }

    fun notifyLowMemory(extensionId: String, generationId: Int = 0) {
        val svc = service?.takeIf { it.asBinder().isBinderAlive } ?: return
        runCatching { svc.notifyLowMemory(extensionId, generationId) }
    }

    fun stopWorker(extensionId: String) {
        remoteWorkers.remove(extensionId)
        val svc = service?.takeIf { it.asBinder().isBinderAlive } ?: return
        runCatching { svc.stopWorker(extensionId) }
    }

    fun stopAll() {
        remoteWorkers.clear()
        val svc = service?.takeIf { it.asBinder().isBinderAlive } ?: return
        runCatching { svc.stopAll() }
    }

    fun isWorkerRunning(extensionId: String): Boolean {
        if (!remoteWorkers.containsKey(extensionId)) return false
        val svc = service?.takeIf { it.asBinder().isBinderAlive } ?: return false
        return runCatching { svc.isWorkerRunning(extensionId) }.getOrDefault(false)
    }

    fun getWorkerGeneration(extensionId: String): Int = remoteWorkers[extensionId] ?: 0

    fun getHeapUsage(extensionId: String): Long {
        val svc = service?.takeIf { it.asBinder().isBinderAlive } ?: return 0L
        return runCatching { svc.getHeapUsage(extensionId) }.getOrDefault(0L)
    }

    fun shutdown() {
        shutdownRequested.set(true)
        stopAll()
        synchronized(bindLock) {
            val wasBound = bound
            service = null
            bound = false
            connectLatch?.countDown()
            connectLatch = null
            if (wasBound) {
                runCatching { appContext.unbindService(connection) }
            }
        }
    }
}
