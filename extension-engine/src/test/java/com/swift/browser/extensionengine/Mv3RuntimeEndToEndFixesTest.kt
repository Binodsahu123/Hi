package com.swift.browser.extensionengine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Mv3RuntimeEndToEndFixesTest {

    @Test
    fun sameExtensionPopupToServiceWorkerPortRoutesBidirectionallyWithoutEcho() {
        val bus = MessageBus()
        val portManager = PortManager(bus)
        val gen = AtomicInteger(2)
        portManager.setWorkerGenerationProvider { gen.get() }

        val deliveredMessages = CopyOnWriteArrayList<Triple<String, ExtensionContextType?, JSONObject>>()
        bus.registerPortListener(object : PortConnectionListener {
            override fun onPortConnect(
                extensionId: String,
                channelId: String,
                portName: String,
                senderId: String,
                targetContextType: ExtensionContextType?,
                targetTabId: String?,
                targetFrameId: Int?,
                targetDocumentId: String?
            ) = Unit

            override fun onPortMessage(
                channelId: String,
                message: JSONObject,
                targetExtensionId: String?,
                targetContextType: ExtensionContextType?,
                targetTabId: String?,
                targetFrameId: Int?,
                targetDocumentId: String?
            ) {
                deliveredMessages.add(Triple(channelId, targetContextType, message))
            }

            override fun onPortDisconnect(
                channelId: String,
                targetExtensionId: String?,
                targetContextType: ExtensionContextType?,
                targetTabId: String?,
                targetFrameId: Int?,
                targetDocumentId: String?
            ) = Unit
        })

        val extId = "grammarlyexttestid00000000000001"
        val popupSender = ExtensionSender(
            extensionId = extId,
            tabId = null,
            frameId = 0,
            url = "https://$extId.extension.orion.invalid/popup.html",
            contextType = ExtensionContextType.EXTENSION_PAGE
        )

        portManager.connect(
            extensionId = extId,
            channelId = "ch_popup_1",
            portName = "ui",
            senderId = extId,
            sender = popupSender,
            targetContextType = ExtensionContextType.SERVICE_WORKER,
            emitConnect = false
        )

        // Popup -> Service Worker
        portManager.postMessage(
            channelId = "ch_popup_1",
            message = JSONObject().put("type", "get-state"),
            senderExtensionId = extId,
            senderContextType = ExtensionContextType.EXTENSION_PAGE
        )

        // Service Worker -> Popup (same extensionId, opposite contextType!)
        portManager.postMessage(
            channelId = "ch_popup_1",
            message = JSONObject().put("type", "state-response").put("ready", true),
            senderExtensionId = extId,
            senderContextType = ExtensionContextType.SERVICE_WORKER
        )

        assertEquals(2, deliveredMessages.size)
        assertEquals(ExtensionContextType.SERVICE_WORKER, deliveredMessages[0].second)
        assertEquals("get-state", deliveredMessages[0].third.getString("type"))
        assertEquals(ExtensionContextType.EXTENSION_PAGE, deliveredMessages[1].second)
        assertEquals("state-response", deliveredMessages[1].third.getString("type"))
        assertTrue(deliveredMessages[1].third.getBoolean("ready"))
    }

    @Test
    fun dormantWorkerWakeDoesNotDisconnectNewPortWhenGenerationBoundOnWake() {
        val bus = MessageBus()
        val portManager = PortManager(bus)
        val gen = AtomicInteger(1)
        portManager.setWorkerGenerationProvider { gen.get() }

        val disconnected = CopyOnWriteArrayList<String>()
        val delivered = CopyOnWriteArrayList<JSONObject>()
        bus.registerPortListener(object : PortConnectionListener {
            override fun onPortConnect(
                extensionId: String, channelId: String, portName: String, senderId: String,
                targetContextType: ExtensionContextType?, targetTabId: String?, targetFrameId: Int?, targetDocumentId: String?
            ) = Unit
            override fun onPortMessage(
                channelId: String, message: JSONObject, targetExtensionId: String?,
                targetContextType: ExtensionContextType?, targetTabId: String?, targetFrameId: Int?, targetDocumentId: String?
            ) { delivered.add(message) }
            override fun onPortDisconnect(
                channelId: String, targetExtensionId: String?,
                targetContextType: ExtensionContextType?, targetTabId: String?, targetFrameId: Int?, targetDocumentId: String?
            ) { disconnected.add(channelId) }
        })

        val extId = "darkreaderexttestid0000000000002"
        val popupSender = ExtensionSender(
            extensionId = extId,
            contextType = ExtensionContextType.EXTENSION_PAGE
        )

        // Connect while worker is dormant (generation 1) and clear pre-wake generation as RuntimeBridge does
        portManager.connect(
            extensionId = extId,
            channelId = "ch_wake_1",
            portName = "ui",
            senderId = extId,
            sender = popupSender,
            targetContextType = ExtensionContextType.SERVICE_WORKER,
            emitConnect = false
        )
        portManager.registry.get("ch_wake_1")?.runtimeGenerationId = null

        // Worker wakes up -> generation increments to 2 -> bind active generation
        gen.set(2)
        portManager.updateRuntimeGeneration("ch_wake_1", 2)

        // Messaging on generation 2 must succeed
        portManager.postMessage(
            channelId = "ch_wake_1",
            message = JSONObject().put("hello", "world"),
            senderExtensionId = extId,
            senderContextType = ExtensionContextType.SERVICE_WORKER
        )
        assertEquals(1, delivered.size)
        assertTrue(disconnected.isEmpty())

        // If worker later crashes and restarts to generation 3, stale port MUST disconnect
        gen.set(3)
        portManager.postMessage(
            channelId = "ch_wake_1",
            message = JSONObject().put("stale", true),
            senderExtensionId = extId,
            senderContextType = ExtensionContextType.EXTENSION_PAGE
        )
        assertEquals(listOf("ch_wake_1"), disconnected)
    }

    @Test
    fun serviceWorkerEventDispatcherQueuesPortConnectAndMessageInFifoOrder() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val swRegistry = ServiceWorkerRegistry()
        val extRegistry = ExtensionRegistryImpl()
        val extId = "mv3fifoext0000000000000000000004"
        val parsed = ParsedExtension(
            id = extId,
            name = "FifoPortExt",
            version = "1.0.0",
            manifestVersion = 3,
            isServiceWorker = true,
            backgroundSpec = BackgroundSpec(serviceWorker = "sw.js")
        )
        extRegistry.register(parsed)
        swRegistry.register(extId, "sw.js", isMV3 = true)

        val v8Backend = V8ServiceWorkerBackend(context)
        val lifecyclePolicy = Mv3ServiceWorkerLifecycleCoordinator(swRegistry)
        val selector = ServiceWorkerBackendSelector(
            context = context,
            v8Backend = v8Backend
        )
        val wakeController = ServiceWorkerWakeController(
            serviceWorkerRegistry = swRegistry,
            executionBackend = v8Backend,
            extensionRegistry = extRegistry,
            bootstrapScriptProvider = { "" },
            backendSelector = selector,
            lifecyclePolicy = lifecyclePolicy
        )
        val dispatcher = ServiceWorkerEventDispatcher(wakeController)

        val sender = ExtensionSender(
            extensionId = extId,
            url = "https://$extId.extension.orion.invalid/popup.html",
            contextType = ExtensionContextType.EXTENSION_PAGE
        )
        dispatcher.dispatchPortConnectEvent(extId, "ch_1", "ui", extId, sender = sender)
        dispatcher.dispatchPortMessageEvent(extId, "ch_1", JSONObject().put("action", "init"))
        dispatcher.dispatchPortDisconnectEvent(extId, "ch_1")

        val queued = wakeController.flushPendingEvents(extId)
        assertEquals(3, queued.size)
        assertEquals("runtime.onConnect", queued[0].eventName)
        val connectPayload = queued[0].payload as JSONObject
        assertEquals("https://$extId.extension.orion.invalid/popup.html", connectPayload.getJSONObject("sender").getString("url"))
        assertEquals("runtime.portMessage", queued[1].eventName)
        val msgPayload = queued[1].payload as JSONObject
        assertEquals("ch_1", msgPayload.getString("channelId"))
        assertEquals("runtime.portDisconnect", queued[2].eventName)

        wakeController.shutdown()
    }
}
