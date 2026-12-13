package com.swift.browser.extensionv8

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
class V8IsolationAndCircuitBreakerTest {

    @Test
    fun testCircuitBreaker_QuarantinesAfterThresholdWithinWindowAndExpires() {
        val now = AtomicLong(1_000L)
        val breaker = V8CrashCircuitBreaker(
            maxNativeCrashesInWindow = 2,
            windowMs = 60_000L,
            quarantineDurationMs = 120_000L,
            clock = { now.get() }
        )

        // First crash should NOT quarantine yet
        assertFalse(breaker.recordCrash("pie_adblock"))
        assertFalse(breaker.isQuarantined("pie_adblock"))

        // Second crash within 60s window MUST quarantine
        now.addAndGet(15_000L)
        assertTrue(breaker.recordCrash("pie_adblock"))
        assertTrue(breaker.isQuarantined("pie_adblock"))

        // Other extensions remain completely unaffected
        assertFalse(breaker.isQuarantined("other_extension"))

        // Still quarantined before duration elapses
        now.addAndGet(119_999L)
        assertTrue(breaker.isQuarantined("pie_adblock"))

        // Automatically expires once quarantineDurationMs passes
        now.addAndGet(1L)
        assertFalse(breaker.isQuarantined("pie_adblock"))
    }

    @Test
    fun testCircuitBreaker_CrashesOutsideWindowDoNotAccumulate() {
        val now = AtomicLong(10_000L)
        val breaker = V8CrashCircuitBreaker(
            maxNativeCrashesInWindow = 2,
            windowMs = 30_000L,
            quarantineDurationMs = 60_000L,
            clock = { now.get() }
        )

        assertFalse(breaker.recordCrash("ext_a"))
        // Advance past rolling window
        now.addAndGet(31_000L)
        assertFalse(breaker.recordCrash("ext_a"))
        assertFalse(breaker.isQuarantined("ext_a"))

        // Clear resets immediately
        now.addAndGet(1_000L)
        assertTrue(breaker.recordCrash("ext_a"))
        assertTrue(breaker.isQuarantined("ext_a"))
        breaker.clear("ext_a")
        assertFalse(breaker.isQuarantined("ext_a"))
    }

    @Test
    fun testIpcPayloadCodec_InlineSmallPayloadsAndSpillLargePayloadsWithCleanup() {
        val context = RuntimeEnvironment.getApplication()

        // Small payload travels inline without touching disk
        val small = "{\"event\":\"tabs.onUpdated\"}"
        val encSmall = V8IpcPayloadCodec.encode(context, small, "small")
        assertFalse("Small payload should remain inline", encSmall.isFilePath)
        assertEquals(small, V8IpcPayloadCodec.decode(context, encSmall.value, encSmall.isFilePath))

        // Large payload (> 96 KiB) spills to UID-private cache file and auto-deletes on decode
        val large = "A".repeat(120 * 1024) + "_END"
        val encLarge = V8IpcPayloadCodec.encode(context, large, "large")
        assertTrue("Large payload should spill to IPC cache file", encLarge.isFilePath)
        val spillFile = File(encLarge.value)
        assertTrue("Spill file should exist before decode", spillFile.exists())

        val decodedLarge = V8IpcPayloadCodec.decode(context, encLarge.value, encLarge.isFilePath)
        assertEquals(large, decodedLarge)
        assertFalse("Spill file must be deleted after decode", spillFile.exists())
    }

    @Test
    fun testIpcPayloadCodec_RejectsPathsOutsideIpcCacheDir() {
        val context = RuntimeEnvironment.getApplication()
        val siblingDir = File(context.cacheDir, "orion_v8_ipc_evil").apply { mkdirs() }
        val evilFile = File(siblingDir, "secret.txt").apply { writeText("TOP_SECRET") }
        try {
            val decoded = V8IpcPayloadCodec.decode(context, evilFile.absolutePath, true)
            assertEquals("Paths outside IPC dir must return empty string", "", decoded)
            assertTrue("Untrusted external file must NOT be deleted", evilFile.exists())
        } finally {
            evilFile.delete()
            siblingDir.delete()
        }
    }

    @Test
    fun testRuntimeConfig_DefaultHeapCapIs128Mb() {
        val config = V8RuntimeConfig()
        assertEquals(128, config.maxHeapMemoryMb)
    }

    @Test
    fun testWorkerManager_NonFatalJsErrorDoesNotTriggerWorkerCrashLoop() {
        val context = RuntimeEnvironment.getApplication()
        val manager = V8WorkerManager(context)
        val crashCount = AtomicInteger(0)
        val consoleErrors = mutableListOf<String>()
        val consoleLatch = java.util.concurrent.CountDownLatch(1)

        manager.onWorkerCrash = { _, _ -> crashCount.incrementAndGet() }
        manager.onConsoleLog = { _, _, level, message ->
            if (level == "error") {
                consoleErrors.add(message)
                consoleLatch.countDown()
            }
        }

        // Simulate a non-fatal JS runtime error arriving from native V8 worker bridge
        V8RuntimeBridge.onWorkerErrorFromNative(
            "pie_adblock",
            1,
            "TypeError: Cannot read properties of undefined (reading 'foo')"
        )

        assertTrue(
            "Non-fatal JS runtime error should be forwarded to console logs",
            consoleLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)
        )
        assertEquals(
            "Non-fatal JS runtime error must NOT tear down/restart a healthy worker",
            0,
            crashCount.get()
        )
        assertTrue(
            "Console log must contain the JS error message",
            consoleErrors.any { it.contains("TypeError") }
        )
    }
}
