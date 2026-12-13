package com.swift.browser.extensionv8

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class V8WatchdogAndHeapConfigTest {

    @Test
    fun heapLimitScalesFor64Bit32BitAndRobolectric() {
        assertEquals(256, V8RuntimeConfig.resolveDefaultHeapMemoryMb(is64Bit = true, isRobolectric = false))
        assertEquals(96, V8RuntimeConfig.resolveDefaultHeapMemoryMb(is64Bit = false, isRobolectric = false))
        assertEquals(128, V8RuntimeConfig.resolveDefaultHeapMemoryMb(is64Bit = true, isRobolectric = true))
        assertEquals(128, V8RuntimeConfig.resolveDefaultHeapMemoryMb(is64Bit = false, isRobolectric = true))
    }

    @Test
    fun startupWatchdogTerminatesStalledWorkerAndReportsTimeout() {
        val context = RuntimeEnvironment.getApplication()
        val manager = V8WorkerManager(
            context = context,
            config = V8RuntimeConfig(maxHeapMemoryMb = 128),
            startupWatchdogTimeoutMs = 120L,
            executionWatchdogTimeoutMs = 200L
        )
        val terminateCalled = AtomicBoolean(false)
        val crashReason = AtomicReference<String?>(null)
        val releaseWorkerLatch = CountDownLatch(1)
        val startupLatch = CountDownLatch(1)
        val crashLatch = CountDownLatch(1)
        val startupSuccess = AtomicBoolean(true)
        val startupErr = AtomicReference<String?>(null)

        manager.isBridgeAvailableFn = { true }
        manager.createWorkerFn = { _, _, _, _, _, _, _, _ ->
            releaseWorkerLatch.await(2, TimeUnit.SECONDS)
            false
        }
        manager.terminateWorkerFn = { extId, genId ->
            assertEquals("stalled_ext", extId)
            assertEquals(1, genId)
            terminateCalled.set(true)
            releaseWorkerLatch.countDown()
            true
        }
        manager.stopWorkerFn = { _, _ -> true }
        manager.onWorkerCrash = { extId, reason ->
            if (extId == "stalled_ext") {
                crashReason.set(reason)
                crashLatch.countDown()
            }
        }

        manager.startWorker(
            extensionId = "stalled_ext",
            scriptPath = "background.js",
            generationId = 1,
            bootstrapScript = "",
            scriptContent = "while (true) {}",
            onStartupResult = { ok, err ->
                startupSuccess.set(ok)
                startupErr.set(err)
                startupLatch.countDown()
            }
        )

        assertTrue(startupLatch.await(3, TimeUnit.SECONDS))
        assertTrue(crashLatch.await(3, TimeUnit.SECONDS))
        assertFalse(startupSuccess.get())
        assertEquals("V8_STARTUP_TIMEOUT", startupErr.get())
        assertEquals("V8_STARTUP_TIMEOUT", crashReason.get())
        assertTrue(terminateCalled.get())
        assertFalse(manager.isWorkerRunning("stalled_ext"))
    }

    @Test
    fun executionWatchdogTerminatesRunawayEventAndReportsCrash() {
        val context = RuntimeEnvironment.getApplication()
        val manager = V8WorkerManager(
            context = context,
            config = V8RuntimeConfig(maxHeapMemoryMb = 128),
            startupWatchdogTimeoutMs = 2_000L,
            executionWatchdogTimeoutMs = 120L
        )
        val terminateCalled = AtomicBoolean(false)
        val releaseEventLatch = CountDownLatch(1)
        val startupLatch = CountDownLatch(1)
        val eventLatch = CountDownLatch(1)
        val crashLatch = CountDownLatch(1)
        val crashReason = AtomicReference<String?>(null)
        val eventOk = AtomicBoolean(true)

        manager.isBridgeAvailableFn = { true }
        manager.createWorkerFn = { _, _, _, _, _, _, _, _ -> true }
        manager.executeScriptFn = { _, _, _ -> true }
        manager.dispatchEventFn = { _, _, _, _ ->
            releaseEventLatch.await(2, TimeUnit.SECONDS)
            false
        }
        manager.terminateWorkerFn = { _, _ ->
            terminateCalled.set(true)
            releaseEventLatch.countDown()
            true
        }
        manager.stopWorkerFn = { _, _ -> true }
        manager.onWorkerCrash = { extId, reason ->
            if (extId == "runaway_evt_ext") {
                crashReason.set(reason)
                crashLatch.countDown()
            }
        }

        manager.startWorker(
            extensionId = "runaway_evt_ext",
            scriptPath = "background.js",
            generationId = 2,
            bootstrapScript = "",
            scriptContent = "console.log('ready');",
            onStartupResult = { ok, _ ->
                if (ok) startupLatch.countDown()
            }
        )
        assertTrue(startupLatch.await(3, TimeUnit.SECONDS))

        manager.evaluateEvent("runaway_evt_ext", 2, "runtime.onMessage", "{}") { ok ->
            eventOk.set(ok)
            eventLatch.countDown()
        }

        assertTrue(crashLatch.await(3, TimeUnit.SECONDS))
        assertTrue(eventLatch.await(3, TimeUnit.SECONDS))
        assertFalse(eventOk.get())
        assertTrue(terminateCalled.get())
        assertEquals("V8_EXECUTION_TIMEOUT", crashReason.get())
        manager.stopAll()
    }

    @Test
    fun diskBackedScriptLoadsViaNativeFileBridgeAndNotifiesLowMemory() {
        val context = RuntimeEnvironment.getApplication()
        val extRoot = File(context.cacheDir, "v8_disk_worker_test").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            File(extRoot, "bg.js").writeText("globalThis.loadedFromDisk = true;")
            val manager = V8WorkerManager(context)
            val diskPathSeen = AtomicReference<String?>(null)
            val heapSeen = AtomicReference<Int?>(null)
            val lowMemLatch = CountDownLatch(1)
            val startLatch = CountDownLatch(1)

            manager.isBridgeAvailableFn = { true }
            manager.createWorkerFn = { _, _, _, _, _, _, _, maxHeap ->
                heapSeen.set(maxHeap)
                true
            }
            manager.executeScriptFromFileFn = { _, _, relPath ->
                diskPathSeen.set(relPath)
                true
            }
            manager.notifyLowMemoryFn = { extId, genId ->
                if (extId == "disk_worker_ext" && genId == 4) {
                    lowMemLatch.countDown()
                }
                true
            }
            manager.stopWorkerFn = { _, _ -> true }

            manager.startWorker(
                extensionId = "disk_worker_ext",
                scriptPath = "bg.js",
                generationId = 4,
                bootstrapScript = "",
                scriptContent = "",
                isModule = false,
                extensionRootPath = extRoot.canonicalPath,
                maxHeapMemoryMb = 256,
                onStartupResult = { ok, _ ->
                    assertTrue(ok)
                    startLatch.countDown()
                }
            )
            assertTrue(startLatch.await(3, TimeUnit.SECONDS))
            assertEquals("bg.js", diskPathSeen.get())
            assertEquals(256, heapSeen.get())

            manager.notifyLowMemory("disk_worker_ext", 4)
            assertTrue(lowMemLatch.await(3, TimeUnit.SECONDS))
            manager.stopAll()
        } finally {
            extRoot.deleteRecursively()
        }
    }
}
