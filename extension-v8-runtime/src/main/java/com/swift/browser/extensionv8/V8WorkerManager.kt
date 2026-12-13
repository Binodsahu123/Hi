package com.swift.browser.extensionv8

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates Native V8 MV3 Service Workers inside the isolated `:v8worker` process.
 *
 * Production execution uses `V8NativeBridge -> C++ V8IsolateManager` strictly for headless
 * MV3 Service Worker JS/ESM execution in the V8 engine.
 */
class V8WorkerManager(
    private val context: Context,
    private val config: V8RuntimeConfig = V8RuntimeConfig(),
    private val startupWatchdogTimeoutMs: Long = 45_000L,
    private val executionWatchdogTimeoutMs: Long = 15_000L
) {
    companion object {
        private const val TAG = "V8WorkerManager"
        private const val STOP_ALL_AWAIT_MS = 2_000L
        private const val HEAP_QUERY_AWAIT_MS = 500L
    }

    private val activeNativeGenerations = ConcurrentHashMap<String, Int>()
    private val startingGenerations = ConcurrentHashMap<String, Int>()
    private val nativeTimerHandles = ConcurrentHashMap<String, MutableMap<Int, Int>>()
    private val pendingStartCallbacks = ConcurrentHashMap<String, MutableList<(Boolean, String?) -> Unit>>()
    internal val taskScheduler = V8TaskScheduler()
    private val watchdogExecutor = Executors.newScheduledThreadPool(1) { runnable ->
        Thread(runnable, "V8Watchdog").apply { isDaemon = true }
    }

    // Internal test hooks defaulting straight to V8NativeBridge for zero production overhead.
    internal var isBridgeAvailableFn: () -> Boolean = { V8NativeBridge.isAvailable }
    internal var bridgeStateFn: () -> String = { V8NativeBridge.getV8State().toString() }
    internal var createWorkerFn: (String, Int, String, String, Boolean, String, String, Int) -> Boolean =
        { extId, genId, scriptPath, boot, isMod, modBlob, root, maxHeap ->
            V8NativeBridge.createWorker(extId, genId, scriptPath, boot, isMod, modBlob, root, maxHeap)
        }
    internal var executeScriptFn: (String, Int, String) -> Boolean =
        { extId, genId, script -> V8NativeBridge.executeScript(extId, genId, script) }
    internal var executeScriptFromFileFn: (String, Int, String) -> Boolean =
        { extId, genId, relPath -> V8NativeBridge.executeScriptFromFile(extId, genId, relPath) }
    internal var dispatchEventFn: (String, Int, String, String) -> Boolean =
        { extId, genId, evt, payload -> V8NativeBridge.dispatchEvent(extId, genId, evt, payload) }
    internal var fireTimerFn: (String, Int, Int) -> Boolean =
        { extId, genId, timerId -> V8NativeBridge.fireTimer(extId, genId, timerId) }
    internal var terminateWorkerFn: (String, Int) -> Boolean =
        { extId, genId -> V8NativeBridge.terminateWorker(extId, genId) }
    internal var notifyLowMemoryFn: (String, Int) -> Boolean =
        { extId, genId -> V8NativeBridge.notifyLowMemory(extId, genId) }
    internal var stopWorkerFn: (String, Int) -> Boolean =
        { extId, genId -> V8NativeBridge.stopWorker(extId, genId) }

    var onHostApiCall: ((String, Int, String, String, String) -> Unit)? = null
    var onWorkerCrash: ((String, String) -> Unit)? = null
    var onConsoleLog: ((String, Int, String, String) -> Unit)? = null

    init {
        V8RuntimeBridge.setHostApiHandler(object : V8RuntimeBridge.HostApiHandler {
            override fun onHostApiCall(extensionId: String, generationId: Int, apiName: String, requestId: String, payloadJson: String) {
                when (apiName) {
                    "runtime.setTimer" -> {
                        val args = runCatching { JSONObject(payloadJson).optJSONArray("args") }.getOrNull()
                        if (args != null && args.length() >= 3) {
                            scheduleNativeTimer(
                                extensionId = extensionId,
                                generationId = generationId,
                                isInterval = args.optBoolean(0, false),
                                delayMs = args.optLong(1, 0L),
                                timerId = args.optInt(2, 0)
                            )
                            return
                        }
                    }
                    "runtime.clearTimer" -> {
                        val args = runCatching { JSONObject(payloadJson).optJSONArray("args") }.getOrNull()
                        if (args != null && args.length() >= 1) {
                            clearNativeTimer(
                                extensionId = extensionId,
                                generationId = generationId,
                                timerId = args.optInt(0, 0)
                            )
                            return
                        }
                    }
                }
                onHostApiCall?.invoke(extensionId, generationId, apiName, requestId, payloadJson)
            }
        })
        V8RuntimeBridge.setWorkerEventListener(object : V8RuntimeBridge.WorkerEventListener {
            override fun onWorkerStarted(extensionId: String, generationId: Int, success: Boolean) {
                // Final worker-start diagnostics are recorded by this manager only after both
                // bootstrap and module/script execution have succeeded. Do not double count here.
            }
            override fun onWorkerError(extensionId: String, generationId: Int, error: String) {
                Log.w(TAG, "Worker JS error: ext=$extensionId gen=$generationId error=$error")
                V8RuntimeDiagnostics.recordError(extensionId, error)
                // Forward non-fatal JS runtime errors to extension console logs instead of
                // tearing down & restarting a healthy V8 isolate (matches Chromium/Kiwi behavior).
                // Only truly fatal isolate/bootstrap corruption triggers onWorkerCrash.
                this@V8WorkerManager.onConsoleLog?.invoke(extensionId, generationId, "error", error)
                val activeGeneration = activeNativeGenerations[extensionId]
                val isFatalContextCorruption = error.contains("Missing __orionDispatchEvent", ignoreCase = true) ||
                    error.contains("Out of memory", ignoreCase = true) ||
                    error.contains("OOM", ignoreCase = false)
                if (isFatalContextCorruption && activeGeneration == generationId && startingGenerations[extensionId] != generationId) {
                    onWorkerCrash?.invoke(extensionId, error)
                }
            }
            override fun onEventHandled(extensionId: String, generationId: Int, eventName: String, success: Boolean) {
                V8RuntimeDiagnostics.recordEventDispatched(extensionId)
            }
            override fun onConsoleLog(extensionId: String, generationId: Int, level: String, message: String) {
                if (config.logVerbose) Log.d(TAG, "[$level] [$extensionId] $message")
                this@V8WorkerManager.onConsoleLog?.invoke(extensionId, generationId, level, message)
            }
        })
    }

    private fun startKey(extensionId: String, generationId: Int): String = "$extensionId#$generationId"

    private fun addStartCallback(extensionId: String, generationId: Int, callback: (Boolean, String?) -> Unit) {
        val key = startKey(extensionId, generationId)
        synchronized(pendingStartCallbacks) {
            pendingStartCallbacks.getOrPut(key) { mutableListOf() }.add(callback)
        }
    }

    private fun completeStart(extensionId: String, generationId: Int, success: Boolean, error: String?) {
        val key = startKey(extensionId, generationId)
        val callbacks = synchronized(pendingStartCallbacks) {
            pendingStartCallbacks.remove(key)?.toList() ?: emptyList()
        }
        callbacks.forEach { callback ->
            try { callback(success, error) } catch (t: Throwable) {
                Log.w(TAG, "Worker startup callback failed for $extensionId gen=$generationId", t)
            }
        }
    }

    private fun cancelExtensionTimerHandles(extensionId: String) {
        val removed = nativeTimerHandles.remove(extensionId) ?: return
        for (handle in removed.values) {
            taskScheduler.clearInterval(extensionId, handle)
        }
    }

    private inline fun <T> withExecutionWatchdog(
        extensionId: String,
        generationId: Int,
        operationName: String,
        block: () -> T
    ): T {
        val timedOut = AtomicBoolean(false)
        val future = if (executionWatchdogTimeoutMs > 0L) {
            watchdogExecutor.schedule({
                if (timedOut.compareAndSet(false, true)) {
                    Log.e(
                        TAG,
                        "V8_EXECUTION_TIMEOUT: Terminating runaway execution ($operationName) for $extensionId (gen=$generationId)"
                    )
                    terminateWorker(extensionId, generationId)
                    onWorkerCrash?.invoke(extensionId, "V8_EXECUTION_TIMEOUT")
                }
            }, executionWatchdogTimeoutMs, TimeUnit.MILLISECONDS)
        } else null
        return try {
            block()
        } finally {
            future?.cancel(false)
            if (timedOut.get()) {
                Log.w(TAG, "V8 execution ($operationName) unwound after watchdog termination for $extensionId (gen=$generationId)")
            }
        }
    }

    fun startWorker(
        extensionId: String,
        scriptPath: String,
        generationId: Int,
        bootstrapScript: String,
        scriptContent: String,
        isModule: Boolean = false,
        isPrivate: Boolean = false,
        moduleSourcesBlob: String = "",
        extensionRootPath: String = "",
        maxHeapMemoryMb: Int = config.maxHeapMemoryMb,
        onStartupResult: (Boolean, String?) -> Unit
    ) {
        if (extensionId.isBlank() || generationId <= 0) {
            onStartupResult(false, "Invalid worker identity: ext=$extensionId gen=$generationId")
            return
        }
        if (!isBridgeAvailableFn()) {
            onStartupResult(false, "Native V8 bridge is not ready: state=${bridgeStateFn()}")
            return
        }
        val existingGeneration = activeNativeGenerations[extensionId]
        if (existingGeneration == generationId) {
            if (startingGenerations[extensionId] == generationId) {
                addStartCallback(extensionId, generationId, onStartupResult)
            } else {
                onStartupResult(true, null)
            }
            return
        }
        addStartCallback(extensionId, generationId, onStartupResult)
        if (existingGeneration != null && existingGeneration != generationId) {
            activeNativeGenerations.remove(extensionId, existingGeneration)
            cancelExtensionTimerHandles(extensionId)
            taskScheduler.postTask(extensionId) {
                try { stopWorkerFn(extensionId, existingGeneration) } catch (_: Throwable) {}
            }
        }
        activeNativeGenerations[extensionId] = generationId
        startingGenerations[extensionId] = generationId
        V8RuntimeDiagnostics.clearError(extensionId)

        val startCompleted = AtomicBoolean(false)
        val startupTimedOut = AtomicBoolean(false)
        val startupWatchdog = if (startupWatchdogTimeoutMs > 0L) {
            watchdogExecutor.schedule({
                if (startupTimedOut.compareAndSet(false, true)) {
                    Log.e(
                        TAG,
                        "V8_STARTUP_TIMEOUT: Startup exceeded ${startupWatchdogTimeoutMs}ms for $extensionId (gen=$generationId); terminating execution"
                    )
                    terminateWorker(extensionId, generationId)
                    startingGenerations.remove(extensionId, generationId)
                    activeNativeGenerations.remove(extensionId, generationId)
                    cancelExtensionTimerHandles(extensionId)
                    if (startCompleted.compareAndSet(false, true)) {
                        V8RuntimeDiagnostics.recordError(extensionId, "V8_STARTUP_TIMEOUT")
                        completeStart(extensionId, generationId, false, "V8_STARTUP_TIMEOUT")
                    }
                    onWorkerCrash?.invoke(extensionId, "V8_STARTUP_TIMEOUT")
                }
            }, startupWatchdogTimeoutMs, TimeUnit.MILLISECONDS)
        } else null

        val effectiveHeapMb = maxHeapMemoryMb.coerceIn(32, 1024)
        taskScheduler.postTask(extensionId) {
            try {
                if (startupTimedOut.get()) {
                    throw IllegalStateException("V8_STARTUP_TIMEOUT")
                }
                if (!isBridgeAvailableFn()) {
                    throw IllegalStateException("Native V8 bridge is not ready: state=${bridgeStateFn()}")
                }
                val created = createWorkerFn(
                    extensionId, generationId, scriptPath, bootstrapScript, isModule, moduleSourcesBlob,
                    extensionRootPath, effectiveHeapMb
                )
                if (!created) {
                    val nativeErr = V8RuntimeDiagnostics.getLastError(extensionId)
                    throw IllegalStateException(
                        when {
                            startupTimedOut.get() -> "V8_STARTUP_TIMEOUT"
                            !nativeErr.isNullOrBlank() -> nativeErr
                            else -> "Native V8 worker creation failed"
                        }
                    )
                }
                if (!isModule) {
                    if (scriptContent.isNotBlank()) {
                        Log.i("CRASH_BOUNDARY", "[CRASH_BOUNDARY] Stage: worker script compilation/evaluation | Status: START | Extension: $extensionId | Generation: $generationId | Bytes: ${scriptContent.length}")
                        val scriptOk = executeScriptFn(extensionId, generationId, scriptContent)
                        if (!scriptOk) {
                            Log.e("CRASH_BOUNDARY", "[CRASH_BOUNDARY] Stage: worker script compilation/evaluation | Status: ERROR | Extension: $extensionId | Generation: $generationId | Reason: executeScript returned false")
                            val nativeErr = V8RuntimeDiagnostics.getLastError(extensionId)
                            throw IllegalStateException(
                                when {
                                    startupTimedOut.get() -> "V8_STARTUP_TIMEOUT"
                                    !nativeErr.isNullOrBlank() -> nativeErr
                                    else -> "Native V8 worker script execution failed"
                                }
                            )
                        }
                        Log.i("CRASH_BOUNDARY", "[CRASH_BOUNDARY] Stage: worker script compilation/evaluation | Status: SUCCESS | Extension: $extensionId | Generation: $generationId")
                    } else if (extensionRootPath.isNotBlank() && scriptPath.isNotBlank()) {
                        val normalizedRel = scriptPath.replace('\\', '/').trimStart('/')
                        val diskFile = File(extensionRootPath, normalizedRel)
                        if (!diskFile.isFile) {
                            throw IllegalStateException("Missing MV3 service worker script '$normalizedRel' in '$extensionRootPath'")
                        }
                        Log.i("CRASH_BOUNDARY", "[CRASH_BOUNDARY] Stage: worker disk script evaluation | Status: START | Extension: $extensionId | Generation: $generationId | Path: $normalizedRel | Bytes: ${diskFile.length()}")
                        val diskOk = executeScriptFromFileFn(extensionId, generationId, normalizedRel)
                        if (!diskOk) {
                            Log.e("CRASH_BOUNDARY", "[CRASH_BOUNDARY] Stage: worker disk script evaluation | Status: ERROR | Extension: $extensionId | Generation: $generationId | Reason: executeScriptFromFile returned false")
                            val nativeErr = V8RuntimeDiagnostics.getLastError(extensionId)
                            throw IllegalStateException(
                                when {
                                    startupTimedOut.get() -> "V8_STARTUP_TIMEOUT"
                                    !nativeErr.isNullOrBlank() -> nativeErr
                                    else -> "Native V8 worker disk script execution failed"
                                }
                            )
                        }
                        Log.i("CRASH_BOUNDARY", "[CRASH_BOUNDARY] Stage: worker disk script evaluation | Status: SUCCESS | Extension: $extensionId | Generation: $generationId")
                    } else {
                        throw IllegalStateException("Empty MV3 service worker script path ($scriptPath) and content")
                    }
                }
                startupWatchdog?.cancel(false)
                if (startupTimedOut.get()) {
                    startingGenerations.remove(extensionId, generationId)
                    activeNativeGenerations.remove(extensionId, generationId)
                    cancelExtensionTimerHandles(extensionId)
                    runCatching { stopWorkerFn(extensionId, generationId) }
                    return@postTask
                }
                if (activeNativeGenerations[extensionId] != generationId) {
                    startingGenerations.remove(extensionId, generationId)
                    cancelExtensionTimerHandles(extensionId)
                    runCatching { stopWorkerFn(extensionId, generationId) }
                    if (startCompleted.compareAndSet(false, true)) {
                        completeStart(extensionId, generationId, false, "Worker generation superseded during startup")
                    }
                    return@postTask
                }
                startingGenerations.remove(extensionId, generationId)
                V8RuntimeDiagnostics.recordWorkerStarted(extensionId)
                if (startCompleted.compareAndSet(false, true)) {
                    completeStart(extensionId, generationId, true, null)
                }
            } catch (t: Throwable) {
                startupWatchdog?.cancel(false)
                startingGenerations.remove(extensionId, generationId)
                activeNativeGenerations.remove(extensionId, generationId)
                cancelExtensionTimerHandles(extensionId)
                try { stopWorkerFn(extensionId, generationId) } catch (_: Throwable) {}
                val errMsg = if (startupTimedOut.get()) "V8_STARTUP_TIMEOUT" else (t.message ?: "Native V8 startup failure")
                Log.e(TAG, "Native V8 worker startup failed for $extensionId: $errMsg", t)
                if (startCompleted.compareAndSet(false, true)) {
                    V8RuntimeDiagnostics.recordError(extensionId, errMsg)
                    completeStart(extensionId, generationId, false, errMsg)
                }
            }
        }
    }

    fun evaluateEvent(
        extensionId: String,
        generationId: Int,
        eventName: String,
        payload: Any?,
        callback: ((Boolean) -> Unit)? = null
    ) {
        if (extensionId.isBlank() || generationId <= 0 || !isBridgeAvailableFn()) {
            callback?.invoke(false)
            return
        }
        if (activeNativeGenerations[extensionId] != generationId) {
            callback?.invoke(false)
            return
        }
        val payloadJson = when (payload) {
            is JSONObject -> payload.toString()
            is String -> if (payload.startsWith("{") || payload.startsWith("[")) payload else JSONObject.quote(payload)
            null -> "null"
            else -> JSONObject.wrap(payload)?.toString() ?: payload.toString()
        }
        taskScheduler.postTask(extensionId) {
            if (activeNativeGenerations[extensionId] != generationId || !isBridgeAvailableFn()) {
                callback?.invoke(false)
                return@postTask
            }
            try {
                val ok = withExecutionWatchdog(extensionId, generationId, "event:$eventName") {
                    dispatchEventFn(extensionId, generationId, eventName, payloadJson)
                }
                if (!ok) {
                    // A non-fatal JS exception inside an extension listener must NOT tear down and
                    // respawn the V8 isolate in a crash loop. Log it and report completion cleanly.
                    Log.w(TAG, "Event '$eventName' threw a JS error in worker $extensionId (gen=$generationId); isolate remains healthy")
                }
                callback?.invoke(ok)
            } catch (t: Throwable) {
                Log.e(TAG, "Unexpected native/JNI error dispatching '$eventName' to $extensionId", t)
                onWorkerCrash?.invoke(extensionId, t.message ?: "Native V8 event error")
                callback?.invoke(false)
            }
        }
    }

    fun scheduleNativeTimer(extensionId: String, generationId: Int, isInterval: Boolean, delayMs: Long, timerId: Int): Boolean {
        if (extensionId.isBlank() || generationId <= 0 || !isBridgeAvailableFn()) return false
        if (activeNativeGenerations[extensionId] != generationId) return false
        val handles = nativeTimerHandles.computeIfAbsent(extensionId) { ConcurrentHashMap() }
        handles[timerId]?.let { taskScheduler.clearInterval(extensionId, it) }
        val handle = if (isInterval) {
            // V8TaskScheduler already executes timer runnables on V8WorkerThread-<extensionId>;
            // invoke native fireTimer directly without double-posting or treating JS errors as fatal crashes.
            taskScheduler.scheduleInterval(extensionId, delayMs) {
                if (activeNativeGenerations[extensionId] == generationId && isBridgeAvailableFn()) {
                    val ok = runCatching {
                        withExecutionWatchdog(extensionId, generationId, "timer:$timerId") {
                            fireTimerFn(extensionId, generationId, timerId)
                        }
                    }.getOrDefault(false)
                    if (!ok) {
                        Log.w(TAG, "Interval timer $timerId skipped/failed for $extensionId (gen=$generationId)")
                    }
                }
            }
        } else {
            taskScheduler.scheduleTimeout(extensionId, delayMs) {
                handles.remove(timerId)
                if (activeNativeGenerations[extensionId] == generationId && isBridgeAvailableFn()) {
                    val ok = runCatching {
                        withExecutionWatchdog(extensionId, generationId, "timer:$timerId") {
                            fireTimerFn(extensionId, generationId, timerId)
                        }
                    }.getOrDefault(false)
                    if (!ok) {
                        Log.w(TAG, "Timeout timer $timerId skipped/failed for $extensionId (gen=$generationId)")
                    }
                }
            }
        }
        handles[timerId] = handle
        return true
    }

    fun clearNativeTimer(extensionId: String, generationId: Int, timerId: Int): Boolean {
        if (extensionId.isBlank() || generationId <= 0) return false
        if (activeNativeGenerations[extensionId] != generationId) return false
        nativeTimerHandles[extensionId]?.remove(timerId)?.let { taskScheduler.clearInterval(extensionId, it) }
        return true
    }

    fun terminateWorker(extensionId: String, generationId: Int = 0): Boolean {
        if (extensionId.isBlank()) return false
        return runCatching { terminateWorkerFn(extensionId, generationId) }.getOrDefault(false)
    }

    fun notifyLowMemory(extensionId: String, generationId: Int = 0) {
        if (extensionId.isBlank()) return
        val activeGen = activeNativeGenerations[extensionId] ?: return
        val targetGen = if (generationId > 0) generationId else activeGen
        if (activeGen != targetGen || !isBridgeAvailableFn()) return
        taskScheduler.postTask(extensionId) {
            if (activeNativeGenerations[extensionId] == targetGen && isBridgeAvailableFn()) {
                runCatching { notifyLowMemoryFn(extensionId, targetGen) }
            }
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
        if (extensionId.isBlank() || generationId <= 0 || !isBridgeAvailableFn()) {
            onDelivered?.invoke(false)
            return
        }
        if (activeNativeGenerations[extensionId] != generationId) {
            onDelivered?.invoke(false)
            return
        }
        taskScheduler.postTask(extensionId) {
            if (activeNativeGenerations[extensionId] != generationId || !isBridgeAvailableFn()) {
                onDelivered?.invoke(false)
                return@postTask
            }
            var delivered = false
            try {
                delivered = V8NativeBridge.resolveHostApiCall(
                    extensionId, generationId, requestId, resultJson, errorMsg
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Host response failed for $extensionId/$requestId", t)
            } finally {
                onDelivered?.invoke(delivered)
            }
        }
    }

    fun stopWorker(extensionId: String) {
        if (extensionId.isBlank()) return
        val generation = activeNativeGenerations.remove(extensionId) ?: return
        startingGenerations.remove(extensionId, generation)
        cancelExtensionTimerHandles(extensionId)
        taskScheduler.postTask(extensionId) {
            if (activeNativeGenerations[extensionId] == null) {
                if (isBridgeAvailableFn()) {
                    try { stopWorkerFn(extensionId, generation) } catch (_: Throwable) {}
                }
                taskScheduler.stopWorkerScheduler(extensionId)
                V8RuntimeDiagnostics.recordWorkerStopped(extensionId)
            }
        }
    }

    fun stopAll() {
        val ids = activeNativeGenerations.keys.toList()
        if (ids.isEmpty()) {
            taskScheduler.stopAll()
            return
        }
        // Dispose each worker on its own dedicated V8WorkerThread before stopping the scheduler
        // to preserve strict single-thread V8 isolate affinity.
        val latch = CountDownLatch(ids.size)
        for (extensionId in ids) {
            val generation = activeNativeGenerations.remove(extensionId)
            startingGenerations.remove(extensionId)
            cancelExtensionTimerHandles(extensionId)
            if (generation != null) {
                taskScheduler.postTask(extensionId) {
                    try {
                        if (isBridgeAvailableFn()) {
                            runCatching { stopWorkerFn(extensionId, generation) }
                                .onFailure { Log.w(TAG, "Native V8 stopAll failed for $extensionId", it) }
                        }
                        V8RuntimeDiagnostics.recordWorkerStopped(extensionId)
                    } finally {
                        latch.countDown()
                    }
                }
            } else {
                latch.countDown()
            }
        }
        runCatching { latch.await(STOP_ALL_AWAIT_MS, TimeUnit.MILLISECONDS) }
        taskScheduler.stopAll()
    }

    fun isWorkerRunning(extensionId: String): Boolean = activeNativeGenerations.containsKey(extensionId)

    fun getWorkerGeneration(extensionId: String): Int = activeNativeGenerations[extensionId] ?: 0

    fun getHeapUsage(extensionId: String): Long {
        val generation = activeNativeGenerations[extensionId] ?: return 0L
        if (extensionId.isBlank() || !isBridgeAvailableFn()) return 0L
        val result = AtomicLong(0L)
        val latch = CountDownLatch(1)
        taskScheduler.postTask(extensionId) {
            try {
                if (activeNativeGenerations[extensionId] == generation && isBridgeAvailableFn()) {
                    result.set(runCatching { V8NativeBridge.getHeapUsage(extensionId, generation) }.getOrDefault(0L))
                }
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(HEAP_QUERY_AWAIT_MS, TimeUnit.MILLISECONDS) }
        return result.get()
    }

    fun isV8Available(): Boolean = V8NativeBridge.isV8Initialized()
}
