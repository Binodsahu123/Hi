package com.swift.browser.extensionengine

import android.content.Context
import android.os.Build
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class V8OnlyMv3ServiceWorkerRecoveryTest {

    @Test
    fun wakeControllerSkipsDomBootstrapCompilationForV8BackendAndSignalsTerminalFailure() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val swRegistry = ServiceWorkerRegistry()
        val extRegistry = ExtensionRegistryImpl()
        val extId = "pieadblock0000000000000000000002"
        val ext = ParsedExtension(
            id = extId,
            name = "Pie Adblock",
            version = "1.33.9",
            manifestVersion = 3,
            isServiceWorker = true,
            backgroundSpec = BackgroundSpec(serviceWorker = "bg.js")
        )
        extRegistry.register(ext)
        swRegistry.register(extId, "bg.js", isMV3 = true)
        swRegistry.transitionState(extId, ServiceWorkerState.DORMANT)

        val domBootstrapInvocations = AtomicInteger(0)
        val terminalReason = AtomicReference<String?>(null)
        val terminalLatch = CountDownLatch(1)

        val workerManager = com.swift.browser.extensionv8.V8WorkerManager(context)
        val fakeRuntime = object : com.swift.browser.extensionv8.V8RuntimeInterface {
            override val workerManager = workerManager
            override val config = com.swift.browser.extensionv8.V8RuntimeConfig()
            override fun ensureInitialized() = false
            override fun ensureReadyForWorker() = false
            override fun hasOrionNativeV8() = false
            override fun isNativeV8Available() = false
            override fun backendStatus() = "SyntaxError: missing api [bg.js:1:1]"
            override fun isV8Supported() = false
            override fun isV8Ready() = false
            override fun isV8BackendAvailable() = false
            override fun getV8Version() = "14.9.207.39"
            override fun getRuntimeVersion() = "14.9.207.39"
            override fun getHeaderVersion() = "14.9.207.39"
            override fun getV8GitRevision() = "test"
            override fun getV8BuildInfo() = "test"
            override fun shutdown() {}
        }
        val v8Backend = V8ServiceWorkerBackend(
            context = context,
            v8RuntimeProvider = { fakeRuntime },
            useIsolatedWorkerProcess = false
        )

        val coordinator = Mv3ServiceWorkerLifecycleCoordinator(swRegistry)
        val wakeController = ServiceWorkerWakeController(
            serviceWorkerRegistry = swRegistry,
            executionBackend = v8Backend,
            extensionRegistry = extRegistry,
            bootstrapScriptProvider = {
                domBootstrapInvocations.incrementAndGet()
                "DOM_SHOULD_NOT_COMPILE"
            },
            backendSelector = ServiceWorkerBackendSelector(context, v8Backend),
            lifecyclePolicy = coordinator
        )
        // Drive 2 prior failures so the next startup failure hits terminal threshold (3)
        coordinator.handleRuntimeFailure(extId, 0, "err1")
        coordinator.handleRuntimeFailure(extId, 0, "err2")
        // Reset worker to startable state while preserving consecutive failure count = 2
        swRegistry.getWorker(extId)?.retryNotBefore = 0L
        swRegistry.transitionState(extId, ServiceWorkerState.DORMANT)

        wakeController.onTerminalStartupFailure = { id, reason ->
            if (id == extId) {
                terminalReason.set(reason)
                terminalLatch.countDown()
            }
        }

        val wakeDone = CountDownLatch(1)
        val wokenOk = AtomicBoolean(true)
        wakeController.wakeAndExecute(extId, null, object : ServiceWorkerWakeController.WakeCallback {
            override fun onWoken(extensionId: String, success: Boolean) {
                wokenOk.set(success)
                wakeDone.countDown()
            }
        })

        val deadline = System.currentTimeMillis() + 5_000L
        while ((terminalLatch.count > 0 || wakeDone.count > 0) && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals("MV3 wake controller must never compile DOM bootstrap script", 0, domBootstrapInvocations.get())
        assertEquals(0L, terminalLatch.count)
        assertEquals(0L, wakeDone.count)
        assertFalse(wokenOk.get())
        assertTrue(terminalReason.get()?.contains("SyntaxError") == true)
        wakeController.shutdown()
    }

    private fun resetDirectoryResolver() {
        ExtensionDirectoryResolver.bootstrapProvider = null
        val field = ExtensionDirectoryResolver::class.java.getDeclaredField("globalRegistry")
        field.isAccessible = true
        field.set(ExtensionDirectoryResolver, null)
    }

    @Test
    fun transientRemoteDisconnectDoesNotAutoDisableOnFirstStartupFailure() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        resetDirectoryResolver()
        val extId = "pieadblock0000000000000000000003"
        ExtensionInstallPolicy.clearStartupAttempt(context, extId)
        ExtensionInstallPolicy.clearQuarantineReason(context, extId)
        try {
            val engine = ExtensionEngineImpl(context, null)
            val ext = ParsedExtension(
                id = extId,
                name = "Pie Adblock",
                version = "1.33.9",
                manifestVersion = 3,
                isEnabled = true,
                isServiceWorker = true,
                backgroundSpec = BackgroundSpec(serviceWorker = "bg.js")
            )
            engine.registry.register(ext, ExtensionState.INSTALLED_ENABLED)
            engine.swRegistry.register(extId, "bg.js", isMV3 = true)
            engine.swRegistry.transitionState(extId, ServiceWorkerState.DORMANT)
            engine.swRegistry.transitionState(extId, ServiceWorkerState.STARTING)

            val quarantined = AtomicBoolean(false)
            engine.onExtensionQuarantined = { id, _, _ ->
                if (id == extId) quarantined.set(true)
            }

            engine.handleServiceWorkerCrash(extId, "REMOTE_V8_PROCESS_DIED")
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertFalse("First transient :v8worker disconnect must NOT immediately auto-disable extension", quarantined.get())
            assertTrue(engine.registry.isExtensionEnabled(extId))
        } finally {
            ExtensionInstallPolicy.clearStartupAttempt(context, extId)
            ExtensionInstallPolicy.clearQuarantineReason(context, extId)
            resetDirectoryResolver()
        }
    }

    @Test
    fun jsBridgeRouterHandlesTabsConnectObjectAndLegacyActionSignatures() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val registry = ExtensionRegistryImpl()
        val bus = MessageBus()
        val portManager = PortManager(bus)
        val coreServices = BrowserCoreServices.get(context)
        val permissionAdapter = ExtensionPermissionAdapter(context).apply { setRegistry(registry) }
        val permissionManager = PermissionManager(context, permissionAdapter).apply { setRegistry(registry) }
        val eventManager = EventManager(bus, context)
        val dnrAdapter = ExtensionDnrAdapter(permissionAdapter, registry, ExtensionDnrRuleStore(context))
        val storageManager = StorageManager(ExtensionDatabase.getInstance(context), context, registry)
        val tabsAdapter = ExtensionTabsAdapter(coreServices.tabs, registry, permissionManager, bus, portManager)
        val router = ExtensionJsBridgeRouter(
            registry = registry,
            permissionAdapter = permissionAdapter,
            storageBackend = ExtensionStorageBackend(storageManager),
            messageBus = bus,
            eventManager = eventManager,
            tabsAdapter = tabsAdapter,
            windowsAdapter = ExtensionWindowsAdapter(coreServices.tabs, tabsAdapter, registry, permissionManager),
            tabGroupsAdapter = ExtensionTabGroupsAdapter(coreServices.tabs, registry, permissionManager),
            sessionsAdapter = ExtensionSessionsAdapter(context, coreServices.tabs, tabsAdapter, registry, permissionManager),
            cookieAdapter = ExtensionCookieAdapter(context, permissionAdapter, registry, eventManager),
            bookmarksAdapter = ExtensionBookmarksAdapter(context, permissionManager, registry, eventManager, coreServices.bookmarks),
            historyAdapter = ExtensionHistoryAdapter(permissionManager, registry, eventManager, coreServices.history),
            downloadsAdapter = ExtensionDownloadsAdapter(context, permissionManager, registry, eventManager, coreServices.downloads),
            dnrAdapter = dnrAdapter,
            webRequestAdapter = ExtensionWebRequestAdapter(permissionAdapter, registry, eventManager, dnrAdapter),
            scriptingAdapter = ExtensionScriptingAdapter(
                permissionAdapter, registry,
                ContentScriptManager(context, permissionManager, ScriptInjector(), CssInjector(), registry),
                ScriptInjector(), CssInjector(), WorldAwareScriptExecutor(), permissionManager
            ),
            actionAdapter = ExtensionActionAdapter(permissionManager, registry, eventManager, context),
            contextMenusAdapter = ExtensionContextMenusAdapter(permissionManager, registry, eventManager),
            commandsAdapter = ExtensionCommandsAdapter(permissionManager, registry, eventManager),
            omniboxAdapter = ExtensionOmniboxAdapter(permissionManager, registry, eventManager),
            sidePanelAdapter = ExtensionSidePanelAdapter(permissionManager, registry, context),
            managementAdapter = ExtensionManagementAdapter(permissionManager, registry, eventManager),
            topSitesAdapter = ExtensionTopSitesAdapter(permissionManager, registry),
            idleAdapter = ExtensionIdleAdapter(permissionManager, registry),
            ttsAdapter = ExtensionTtsAdapter(permissionManager, registry),
            searchAdapter = ExtensionSearchAdapter(permissionManager, registry),
            alarmsAdapter = ExtensionAlarmsAdapter(permissionManager, registry, eventManager),
            systemAdapter = ExtensionSystemAdapter(permissionManager, registry),
            notificationsAdapter = ExtensionNotificationsAdapter(context, permissionManager, registry, eventManager),
            context = context
        )

        val extId = "pieadblock0000000000000000000004"
        val ext = ParsedExtension(
            id = extId,
            name = "Pie Adblock",
            version = "1.33.9",
            manifestVersion = 3,
            isEnabled = true,
            permissions = listOf("tabs", "storage"),
            actionSpec = ActionSpec(defaultPopup = "popup.html")
        )
        registry.register(ext, ExtensionState.INSTALLED_ENABLED)
        val tab = coreServices.tabs.createTab("https://example.org", "Example", false)
        val tabIntId = TabIdMapper.getIntId(tab.id)
        val sender = ExtensionSender(extensionId = extId, contextType = ExtensionContextType.SERVICE_WORKER)

        val connectObjResult = router.handleCall(
            sender = sender,
            api = "tabs.connect",
            args = JSONArray()
                .put(tabIntId)
                .put(JSONObject().put("name", "content").put("channelId", "ch_v8_custom_1"))
        ) as JSONObject
        assertEquals("ch_v8_custom_1", connectObjResult.getString("channelId"))
        assertEquals("content", connectObjResult.getString("name"))
        assertNotNull(portManager.registry.get("ch_v8_custom_1"))

        router.handleCall(
            sender = sender,
            api = "action.disable",
            args = JSONArray().put(JSONObject().put("tabId", tabIntId))
        )
        val enabledAfterDisable = router.handleCall(
            sender = sender,
            api = "action.isEnabled",
            args = JSONArray().put(JSONObject().put("tabId", tabIntId))
        )
        assertEquals(false, enabledAfterDisable)

        router.handleCall(
            sender = sender,
            api = "action.enable",
            args = JSONArray().put(JSONObject().put("tabId", tabIntId))
        )
        val enabledAfterEnable = router.handleCall(
            sender = sender,
            api = "action.isEnabled",
            args = JSONArray().put(JSONObject().put("tabId", tabIntId))
        )
        assertEquals(true, enabledAfterEnable)

        val userSettings = router.handleCall(
            sender = sender,
            api = "action.getUserSettings",
            args = JSONArray()
        ) as JSONObject
        assertTrue(userSettings.has("isOnToolbar"))
    }
}
