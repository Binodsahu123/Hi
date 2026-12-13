package com.swift.browser.extensionv8

import android.os.Build
import android.os.Looper
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class V8ServiceWorkerFixesVerificationTest {

    @Test
    fun runtimeBridgeRoutesPerWorkerTimersLocallyWithoutForwardingToGlobalHostApiHandler() {
        val extId = "timer_per_worker_ext"
        val genId = 3
        val setTimerCalls = AtomicInteger(0)
        val clearTimerCalls = AtomicInteger(0)
        val forwardedHostCalls = AtomicInteger(0)
        val nonTimerHostCalls = AtomicInteger(0)

        V8RuntimeBridge.setHostApiHandler(object : V8RuntimeBridge.HostApiHandler {
            override fun onHostApiCall(
                extensionId: String,
                generationId: Int,
                apiName: String,
                requestId: String,
                payloadJson: String
            ) {
                if (extensionId == extId && (apiName == "runtime.setTimer" || apiName == "runtime.clearTimer")) {
                    forwardedHostCalls.incrementAndGet()
                } else if (extensionId == extId) {
                    nonTimerHostCalls.incrementAndGet()
                }
            }
        })

        V8RuntimeBridge.registerWorkerCallbacks(
            extensionId = extId,
            generationId = genId,
            callbacks = V8RuntimeBridge.PerWorkerCallbacks(
                hostApiHandler = { _, _, _ -> },
                consoleHandler = { _, _ -> },
                timerSetHandler = { _, _, _ -> setTimerCalls.incrementAndGet() },
                timerClearHandler = { _ -> clearTimerCalls.incrementAndGet() }
            )
        )

        try {
            V8RuntimeBridge.onHostApiCallFromNative(
                extId, genId, "runtime.setTimer", "native_timer_1", "{\"args\":[false,25,1]}"
            )
            V8RuntimeBridge.onHostApiCallFromNative(
                extId, genId, "runtime.clearTimer", "native_clear_timer_1", "{\"args\":[1]}"
            )
            V8RuntimeBridge.onHostApiCallFromNative(
                extId, genId, "storage.local.get", "req_2", "{\"args\":[\"local\",null]}"
            )

            val deadline = System.currentTimeMillis() + 2_000L
            while (nonTimerHostCalls.get() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }

            assertEquals(1, setTimerCalls.get())
            assertEquals(1, clearTimerCalls.get())
            assertEquals("Timer control calls must stay local and never cross HostApiHandler", 0, forwardedHostCalls.get())
            assertEquals(1, nonTimerHostCalls.get())
        } finally {
            V8RuntimeBridge.unregisterWorkerCallbacks(extId, genId)
            V8RuntimeBridge.setHostApiHandler(null)
        }
    }

    @Test
    fun workerManagerHandlesTimerHostCallsLocallyWithoutBinderForwarding() {
        val context = RuntimeEnvironment.getApplication()
        val manager = V8WorkerManager(context)
        val forwardedApis = mutableListOf<String>()
        val timerFiredLatch = CountDownLatch(1)
        val startupLatch = CountDownLatch(1)

        manager.isBridgeAvailableFn = { true }
        manager.createWorkerFn = { _, _, _, _, _, _, _, _ -> true }
        manager.executeScriptFn = { _, _, _ -> true }
        manager.stopWorkerFn = { _, _ -> true }
        manager.fireTimerFn = { extId, genId, timerId ->
            if (extId == "local_timer_mgr_ext" && genId == 2 && timerId == 77) {
                timerFiredLatch.countDown()
            }
            true
        }
        manager.onHostApiCall = { _, _, apiName, _, _ ->
            forwardedApis.add(apiName)
        }

        try {
            manager.startWorker(
                extensionId = "local_timer_mgr_ext",
                scriptPath = "bg.js",
                generationId = 2,
                bootstrapScript = "",
                scriptContent = "console.log('ok');",
                onStartupResult = { ok, _ ->
                    if (ok) startupLatch.countDown()
                }
            )
            assertTrue(startupLatch.await(3, TimeUnit.SECONDS))

            V8RuntimeBridge.onHostApiCallFromNative(
                "local_timer_mgr_ext", 2, "runtime.setTimer", "native_timer_77", "{\"args\":[false,10,77]}"
            )

            val workerLooper: Looper = manager.taskScheduler.getOrCreateHandler("local_timer_mgr_ext").looper
            val timerDeadline = System.currentTimeMillis() + 3_000L
            while (timerFiredLatch.count > 0 && System.currentTimeMillis() < timerDeadline) {
                Shadows.shadowOf(workerLooper).idleFor(20, TimeUnit.MILLISECONDS)
                if (timerFiredLatch.await(15, TimeUnit.MILLISECONDS)) break
            }

            assertTrue("Timer scheduled directly in V8WorkerManager must fire", timerFiredLatch.count == 0L)
            assertFalse(
                "runtime.setTimer must NOT be forwarded across IPC to onHostApiCall",
                forwardedApis.contains("runtime.setTimer")
            )
        } finally {
            manager.stopAll()
        }
    }

    @Test
    fun missingDiskScriptFailsLoudlyAndSurfacesSpecificNativeError() {
        val context = RuntimeEnvironment.getApplication()
        val extRoot = File(context.cacheDir, "v8_missing_script_test").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val manager = V8WorkerManager(context)
            manager.isBridgeAvailableFn = { true }
            manager.createWorkerFn = { _, _, _, _, _, _, _, _ -> true }
            manager.stopWorkerFn = { _, _ -> true }

            val latch1 = CountDownLatch(1)
            val ok1 = AtomicBoolean(true)
            val err1 = AtomicReference<String?>("")
            manager.startWorker(
                extensionId = "missing_disk_ext",
                scriptPath = "background/missing.js",
                generationId = 1,
                bootstrapScript = "",
                scriptContent = "",
                isModule = false,
                extensionRootPath = extRoot.canonicalPath,
                onStartupResult = { ok, err ->
                    ok1.set(ok)
                    err1.set(err)
                    latch1.countDown()
                }
            )
            assertTrue(latch1.await(3, TimeUnit.SECONDS))
            assertFalse("Missing disk script must fail instead of returning fake SUCCESS", ok1.get())
            assertTrue(err1.get()?.contains("Missing MV3 service worker script") == true)

            // Also verify V8RuntimeDiagnostics error message surfaces through startWorker failure
            manager.executeScriptFn = { extId, _, _ ->
                V8RuntimeDiagnostics.recordError(extId, "SyntaxError: Unexpected token '?' [bg.js:12:4]")
                false
            }
            val latch2 = CountDownLatch(1)
            val ok2 = AtomicBoolean(true)
            val err2 = AtomicReference<String?>("")
            manager.startWorker(
                extensionId = "syntax_err_ext",
                scriptPath = "bg.js",
                generationId = 1,
                bootstrapScript = "",
                scriptContent = "const x = ?;",
                isModule = false,
                onStartupResult = { ok, err ->
                    ok2.set(ok)
                    err2.set(err)
                    latch2.countDown()
                }
            )
            assertTrue(latch2.await(3, TimeUnit.SECONDS))
            assertFalse(ok2.get())
            assertTrue(err2.get()?.contains("SyntaxError") == true)
            manager.stopAll()
        } finally {
            extRoot.deleteRecursively()
        }
    }

    @Test
    fun bootstrapExposesModernMv3WebWorkerApisAndNormalizedHostContracts() {
        val msgs = JSONObject().put("extTitle", JSONObject().put("message", "Pie Adblock Test")).toString()
        val js = V8WorkerBootstrap.buildDefaultBootstrapScript(
            extensionId = "pieadblock0000000000000000000001",
            manifestJson = "{\"manifest_version\":3,\"name\":\"Pie Adblock\"}",
            messagesJson = msgs
        )
        assertTrue(js.contains("crypto.subtle"))
        assertTrue(js.contains("global.ReadableStream"))
        assertTrue(js.contains("global.WritableStream"))
        assertTrue(js.contains("global.TransformStream"))
        assertTrue(js.contains("global.DecompressionStream"))
        assertTrue(js.contains("global.CompressionStream"))
        assertTrue(js.contains("global.indexedDB"))
        assertTrue(js.contains("global.caches"))
        assertTrue(js.contains("WebAssembly.instantiateStreaming"))
        assertTrue(js.contains("navigator.locks"))
        assertTrue(js.contains("global.BroadcastChannel"))
        assertTrue(js.contains("global.MessageChannel"))
        assertTrue(js.contains("storage: {"))
        assertTrue(js.contains("onChanged: __createEvent('storage.local.onChanged')"))
        assertTrue(js.contains("onChanged: __createEvent('storage.sync.onChanged')"))
        assertTrue(js.contains("onChanged: __createEvent('storage.session.onChanged')"))
        assertTrue(js.contains("onChanged: __createEvent('storage.onChanged')"))
        assertTrue(js.contains("isEnabled: function(") && js.contains("getUserSettings: function("))
        assertTrue(js.contains("__callHost('tabs.connect', [tabId, infoPayload])"))
        assertTrue(js.contains("Pie Adblock Test"))
    }
}
