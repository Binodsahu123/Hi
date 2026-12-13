package com.swift.browser.extensionv8

import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

object V8RuntimeBridge {
    private const val TAG = "V8RuntimeBridge"

    interface HostApiHandler {
        fun onHostApiCall(extensionId: String, generationId: Int, apiName: String, requestId: String, payloadJson: String)
    }

    interface WorkerEventListener {
        fun onWorkerStarted(extensionId: String, generationId: Int, success: Boolean)
        fun onWorkerError(extensionId: String, generationId: Int, error: String)
        fun onEventHandled(extensionId: String, generationId: Int, eventName: String, success: Boolean)
        fun onConsoleLog(extensionId: String, generationId: Int, level: String, message: String)
    }

    data class PerWorkerCallbacks(
        val hostApiHandler: (apiName: String, requestId: String, payloadJson: String) -> Unit,
        val consoleHandler: (level: String, message: String) -> Unit,
        val timerSetHandler: (isInterval: Boolean, delayMs: Long, timerId: Int) -> Unit,
        val timerClearHandler: (timerId: Int) -> Unit
    )

    @Volatile private var hostApiHandler: HostApiHandler? = null
    @Volatile private var workerEventListener: WorkerEventListener? = null
    private val workerCallbacks = java.util.concurrent.ConcurrentHashMap<String, PerWorkerCallbacks>()

    // Native callbacks must not synchronously re-enter the V8 isolate while it holds
    // its context mutex. Fast control-plane calls (listener registration, keepalive, timers)
    // run inline without blocking, while general Chrome host API calls are serialized off
    // the JNI stack onto a dedicated ordered executor so native mutexes are never held across
    // blocking bridge/UI/network work.
    private val callbackExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OrionV8Bridge").apply { isDaemon = true }
    }
    private val hostApiExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OrionV8HostApi").apply { isDaemon = true }
    }

    private fun workerKey(extensionId: String, generationId: Int): String = "$extensionId#$generationId"

    fun registerWorkerCallbacks(extensionId: String, generationId: Int, callbacks: PerWorkerCallbacks) {
        workerCallbacks[workerKey(extensionId, generationId)] = callbacks
    }

    fun unregisterWorkerCallbacks(extensionId: String, generationId: Int) {
        workerCallbacks.remove(workerKey(extensionId, generationId))
    }

    fun setHostApiHandler(handler: HostApiHandler?) {
        this.hostApiHandler = handler
    }

    fun setWorkerEventListener(listener: WorkerEventListener?) {
        this.workerEventListener = listener
    }

    @JvmStatic
    fun onHostApiCallFromNative(extensionId: String, generationId: Int, apiName: String, requestId: String, payloadJson: String) {
        Log.d(TAG, "Host API call from native: ext=$extensionId, gen=$generationId, api=$apiName, req=$requestId")
        val perWorker = workerCallbacks[workerKey(extensionId, generationId)]
        val isSyncControlCall = apiName == "runtime.registerEventListener" ||
            apiName == "runtime.unregisterEventListener" ||
            apiName == "runtime.keepalive" ||
            apiName == "runtime.setTimer" ||
            apiName == "runtime.clearTimer"

        val dispatch = {
            runCatching {
                when (apiName) {
                    "runtime.setTimer" -> {
                        val args = runCatching { org.json.JSONObject(payloadJson).optJSONArray("args") }.getOrNull()
                        if (perWorker != null && args != null && args.length() >= 3) {
                            perWorker.timerSetHandler(
                                args.optBoolean(0, false),
                                args.optLong(1, 0L),
                                args.optInt(2, 0)
                            )
                            return@runCatching
                        }
                    }
                    "runtime.clearTimer" -> {
                        val args = runCatching { org.json.JSONObject(payloadJson).optJSONArray("args") }.getOrNull()
                        if (perWorker != null && args != null && args.length() >= 1) {
                            perWorker.timerClearHandler(args.optInt(0, 0))
                            return@runCatching
                        }
                    }
                }
                if (perWorker != null) {
                    perWorker.hostApiHandler(apiName, requestId, payloadJson)
                }
                hostApiHandler?.onHostApiCall(extensionId, generationId, apiName, requestId, payloadJson)
            }.onFailure { err ->
                Log.e(TAG, "Host API dispatch failed for $extensionId/$apiName/$requestId", err)
            }
            Unit
        }

        if (isSyncControlCall) {
            dispatch()
        } else {
            hostApiExecutor.execute(dispatch)
        }
    }

    @JvmStatic
    fun onWorkerStartedFromNative(extensionId: String, generationId: Int, success: Boolean) {
        callbackExecutor.execute {
            runCatching { workerEventListener?.onWorkerStarted(extensionId, generationId, success) }
        }
    }

    @JvmStatic
    fun onWorkerErrorFromNative(extensionId: String, generationId: Int, error: String) {
        callbackExecutor.execute {
            Log.e(TAG, "Worker error from native: ext=$extensionId, gen=$generationId, err=$error")
            V8RuntimeDiagnostics.recordError(extensionId, error)
            runCatching { workerEventListener?.onWorkerError(extensionId, generationId, error) }
        }
    }

    @JvmStatic
    fun onEventHandledFromNative(extensionId: String, generationId: Int, eventName: String, success: Boolean) {
        callbackExecutor.execute {
            runCatching { workerEventListener?.onEventHandled(extensionId, generationId, eventName, success) }
        }
    }

    @JvmStatic
    fun onConsoleLogFromNative(extensionId: String, generationId: Int, level: String, message: String) {
        val perWorker = workerCallbacks[workerKey(extensionId, generationId)]
        callbackExecutor.execute {
            Log.i(TAG, "[$level] [$extensionId:$generationId] $message")
            runCatching { perWorker?.consoleHandler?.invoke(level, message) }
            runCatching { workerEventListener?.onConsoleLog(extensionId, generationId, level, message) }
        }
    }
}
