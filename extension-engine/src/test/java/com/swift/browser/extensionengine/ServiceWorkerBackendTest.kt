package com.swift.browser.extensionengine

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ServiceWorkerBackendTest {

    @Test
    fun testBackendSelector_MV3AlwaysSelectsV8() {
        val context = RuntimeEnvironment.getApplication()
        val v8Backend = V8ServiceWorkerBackend(context)
        val selector = ServiceWorkerBackendSelector(context, v8Backend)

        val mv3Extension = ParsedExtension(
            id = "mv3_test",
            name = "MV3 Test",
            version = "1.0.0",
            manifestVersion = 3,
            isServiceWorker = true
        )

        val selectedBackend = selector.selectBackendForExtension(mv3Extension)
        assertSame(v8Backend, selectedBackend)
        assertEquals(ServiceWorkerBackendType.V8, selectedBackend.getBackendType())
    }

    @Test
    fun testV8ServiceWorkerBackend_IsLazyOnConstruction() {
        val context = RuntimeEnvironment.getApplication()
        val backend = V8ServiceWorkerBackend(context)
        // Construction must be completely lazy: V8Runtime should NOT be instantiated yet
        assertFalse("V8Runtime must not be instantiated simply by creating the backend", backend.isRuntimeInstantiated())
    }

    @Test
    fun testBackendSelector_MV3RejectsMV2Input() {
        val context = RuntimeEnvironment.getApplication()
        val v8Backend = V8ServiceWorkerBackend(context)
        val selector = ServiceWorkerBackendSelector(context, v8Backend)

        val mv2Extension = ParsedExtension(
            id = "mv2_rejected",
            name = "MV2",
            version = "1.0.0",
            manifestVersion = 2,
            isServiceWorker = false
        )

        assertThrows(IllegalArgumentException::class.java) {
            selector.selectBackendForExtension(mv2Extension)
        }
    }

    @Test
    fun testV8ServiceWorkerBackend_FailsCleanlyWhenNativeV8Unavailable() {
        val context = RuntimeEnvironment.getApplication()
        val backend = V8ServiceWorkerBackend(context)

        val ext = ParsedExtension(
            id = "mv3_no_v8_ext",
            name = "MV3 No V8",
            version = "1.0.0",
            manifestVersion = 3,
            isServiceWorker = true
        )

        var startupResult: WorkerStartupResult? = null
        var errorMessage: String? = null
        backend.startWorker(ext, "background.js", 1, "") { result, error ->
            startupResult = result
            errorMessage = error
        }

        assertEquals(WorkerStartupResult.FAILED, startupResult)
        assertNotNull(errorMessage)
        assertFalse(backend.isWorkerRunning(ext.id))
    }
}
