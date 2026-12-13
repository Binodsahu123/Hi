package com.swift.browser.extensionv8

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log

/**
 * Isolated Android process (`android:process=":v8worker"`) that exclusively hosts
 * `libNativeScript.so` + `liborion_extension_v8.so` for MV3 Extension Service Workers.
 *
 * Keeping Native V8 out of the main browser process ensures:
 *  - Zero 4 GiB pointer-compression cage / signal-handler / heap contention with Android WebView.
 *  - Any native V8 OOM, CHECK failure, or SIGSEGV/SIGABRT kills ONLY `:v8worker`,
 *    never Swift Browser's UI or open website tabs.
 */
class V8WorkerProcessService : Service() {
    companion object {
        private const val TAG = "V8WorkerProcessService"
        private const val CRASH_BREADCRUMB_FILE = "v8_crash_breadcrumb.log"
    }

    @Volatile
    private var hostCallback: IV8WorkerHostCallback? = null

    private val workerBootExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "KiwiV8WorkerBoot").apply { isDaemon = true }
    }

    private val workerManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        V8WorkerManager(applicationContext, V8RuntimeConfig()).also { manager ->
            manager.onHostApiCall = { extensionId, generationId, apiName, requestId, payloadJson ->
                val cb = hostCallback
                if (cb != null) {
                    runCatching {
                        val encoded = V8IpcPayloadCodec.encode(applicationContext, payloadJson, "host_req")
                        cb.onHostApiCall(
                            extensionId,
                            generationId,
                            apiName,
                            requestId,
                            encoded.value,
                            encoded.isFilePath
                        )
                    }.onFailure { err ->
                        Log.w(TAG, "Failed forwarding host API call $apiName for $extensionId", err)
                    }
                }
            }
            manager.onWorkerCrash = { extensionId, reason ->
                val gen = manager.getWorkerGeneration(extensionId)
                runCatching {
                    hostCallback?.onWorkerCrash(extensionId, gen, reason)
                }.onFailure { err ->
                    Log.w(TAG, "Failed forwarding worker crash for $extensionId", err)
                }
            }
            manager.onConsoleLog = { extensionId, generationId, level, message ->
                runCatching {
                    hostCallback?.onConsoleLog(extensionId, generationId, level, message)
                }
            }
        }
    }

    private val binder = object : IV8WorkerService.Stub() {
        override fun setHostCallback(callback: IV8WorkerHostCallback?) {
            hostCallback = callback
        }

        override fun ensureReady(): Boolean {
            return runCatching { V8NativeBridge.ensureReadyForWorker() }
                .onFailure { Log.e(TAG, "V8 ensureReady failed in :v8worker", it) }
                .getOrDefault(false)
        }

        override fun getBackendStatus(): String = when (V8NativeBridge.getV8State()) {
            V8BridgeState.READY -> "NATIVE_V8_READY"
            V8BridgeState.LOADED -> "NATIVE_V8_LOADED"
            V8BridgeState.LOADING -> "NATIVE_V8_LOADING"
            V8BridgeState.INITIALIZING -> "NATIVE_V8_INITIALIZING"
            V8BridgeState.ABI_INVALID -> "NATIVE_V8_ABI_INVALID"
            V8BridgeState.FAILED -> "NATIVE_V8_FAILED"
            V8BridgeState.NOT_LOADED -> "NATIVE_V8_STANDBY"
        }

        override fun getV8Version(): String = V8NativeBridge.getV8Version()
        override fun getRuntimeVersion(): String = V8NativeBridge.getRuntimeVersion()
        override fun getHeaderVersion(): String = V8NativeBridge.getHeaderVersion()
        override fun getV8GitRevision(): String = V8NativeBridge.getV8GitRevision()
        override fun getV8BuildInfo(): String = V8NativeBridge.getV8BuildInfo()

        override fun startWorker(
            extensionId: String,
            scriptPath: String,
            generationId: Int,
            bootstrapOrPath: String,
            bootstrapIsFile: Boolean,
            scriptOrPath: String,
            scriptIsFile: Boolean,
            isModule: Boolean,
            isPrivate: Boolean,
            moduleBlobOrPath: String,
            moduleBlobIsFile: Boolean,
            extensionRootPath: String,
            maxHeapMemoryMb: Int
        ) {
            workerBootExecutor.execute {
                val bootstrap = V8IpcPayloadCodec.decode(applicationContext, bootstrapOrPath, bootstrapIsFile)
                val scriptContent = V8IpcPayloadCodec.decode(applicationContext, scriptOrPath, scriptIsFile)
                val moduleBlob = V8IpcPayloadCodec.decode(applicationContext, moduleBlobOrPath, moduleBlobIsFile)

                val breadcrumbPath = java.io.File(applicationContext.filesDir, CRASH_BREADCRUMB_FILE).absolutePath
                V8NativeBridge.configureKiwiHostProcess(breadcrumbPath)

                if (!V8NativeBridge.ensureReadyForWorker()) {
                    val reason = V8NativeBridge.getV8FailureReason() ?: getBackendStatus()
                    runCatching {
                        hostCallback?.onWorkerStartupResult(extensionId, generationId, false, reason)
                    }
                    return@execute
                }

                workerManager.startWorker(
                    extensionId = extensionId,
                    scriptPath = scriptPath,
                    generationId = generationId,
                    bootstrapScript = bootstrap,
                    scriptContent = scriptContent,
                    isModule = isModule,
                    isPrivate = isPrivate,
                    moduleSourcesBlob = moduleBlob,
                    extensionRootPath = extensionRootPath,
                    maxHeapMemoryMb = maxHeapMemoryMb
                ) { success, errorMsg ->
                    runCatching {
                        hostCallback?.onWorkerStartupResult(extensionId, generationId, success, errorMsg.orEmpty())
                    }.onFailure { err ->
                        Log.w(TAG, "Failed forwarding startup result for $extensionId", err)
                    }
                }
            }
        }

        override fun evaluateEvent(
            extensionId: String,
            generationId: Int,
            eventId: String,
            eventName: String,
            payloadOrPath: String,
            isFilePath: Boolean
        ) {
            val payload = V8IpcPayloadCodec.decode(applicationContext, payloadOrPath, isFilePath)
            workerManager.evaluateEvent(
                extensionId = extensionId,
                generationId = generationId,
                eventName = eventName,
                payload = payload
            ) { ok ->
                runCatching {
                    hostCallback?.onEventResult(extensionId, generationId, eventId, ok)
                }
            }
        }

        override fun resolveHostCall(
            extensionId: String,
            generationId: Int,
            requestId: String,
            resultOrPath: String,
            isFilePath: Boolean,
            errorMsg: String
        ) {
            val resultJson = V8IpcPayloadCodec.decode(applicationContext, resultOrPath, isFilePath)
            workerManager.resolveHostCall(
                extensionId = extensionId,
                generationId = generationId,
                requestId = requestId,
                resultJson = resultJson,
                errorMsg = errorMsg
            )
        }

        override fun scheduleNativeTimer(
            extensionId: String,
            generationId: Int,
            isInterval: Boolean,
            delayMs: Long,
            timerId: Int
        ): Boolean = workerManager.scheduleNativeTimer(extensionId, generationId, isInterval, delayMs, timerId)

        override fun clearNativeTimer(extensionId: String, generationId: Int, timerId: Int): Boolean =
            workerManager.clearNativeTimer(extensionId, generationId, timerId)

        override fun terminateWorker(extensionId: String, generationId: Int) {
            workerManager.terminateWorker(extensionId, generationId)
        }

        override fun notifyLowMemory(extensionId: String, generationId: Int) {
            workerManager.notifyLowMemory(extensionId, generationId)
        }

        override fun stopWorker(extensionId: String) {
            workerManager.stopWorker(extensionId)
        }

        override fun stopAll() {
            workerManager.stopAll()
        }

        override fun isWorkerRunning(extensionId: String): Boolean =
            workerManager.isWorkerRunning(extensionId)

        override fun getWorkerGeneration(extensionId: String): Int =
            workerManager.getWorkerGeneration(extensionId)

        override fun getHeapUsage(extensionId: String): Long =
            workerManager.getHeapUsage(extensionId)
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Isolated :v8worker process service created (pid=${android.os.Process.myPid()})")
        val breadcrumbFile = java.io.File(applicationContext.filesDir, CRASH_BREADCRUMB_FILE)
        if (breadcrumbFile.exists()) {
            val prevCrash = runCatching { breadcrumbFile.readText() }.getOrDefault("").trim()
            if (prevCrash.isNotEmpty()) {
                Log.w(TAG, "Recovered previous :v8worker native crash breadcrumb: $prevCrash")
            }
        }
        V8NativeBridge.configureKiwiHostProcess(breadcrumbFile.absolutePath)
        V8IpcPayloadCodec.cleanupStaleFiles(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            V8NativeBridge.handleSystemMemoryPressure()
        }
    }

    override fun onDestroy() {
        runCatching {
            if (V8NativeBridge.isV8Initialized()) {
                workerManager.stopAll()
            }
        }
        runCatching { workerBootExecutor.shutdownNow() }
        hostCallback = null
        super.onDestroy()
    }
}
