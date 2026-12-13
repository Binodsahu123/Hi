package com.swift.browser.extensionengine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class CrashDnrAndRuntimeFixesTest {

    private lateinit var context: Context
    private lateinit var registry: ExtensionRegistryImpl
    private lateinit var permissionAdapter: ExtensionPermissionAdapter
    private lateinit var permissionManager: PermissionManager
    private lateinit var messageBus: MessageBus
    private lateinit var portManager: PortManager
    private lateinit var dnrAdapter: ExtensionDnrAdapter

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        registry = ExtensionRegistryImpl()
        permissionAdapter = ExtensionPermissionAdapter(context).apply {
            setRegistry(registry)
        }
        permissionManager = PermissionManager(context, permissionAdapter).apply {
            setRegistry(registry)
        }
        messageBus = MessageBus()
        portManager = PortManager(messageBus)
        dnrAdapter = ExtensionDnrAdapter(permissionAdapter, registry, ExtensionDnrRuleStore(context))
    }

    private fun createExtension(
        id: String,
        name: String = "Pie Adblock",
        defaultTitle: String = name,
        installPath: String = "",
        defaultLocale: String = "en",
        permissions: List<String> = listOf("storage", "declarativeNetRequest", "tabs"),
        hostPermissions: List<String> = listOf("<all_urls>"),
        rulesets: List<DeclarativeNetRequestRuleset> = emptyList()
    ): ParsedExtension {
        val manifest = JSONObject().apply {
            put("manifest_version", 3)
            put("name", name)
            put("version", "1.0.0")
            put("default_locale", defaultLocale)
            put("permissions", JSONArray(permissions))
            put("host_permissions", JSONArray(hostPermissions))
            put("background", JSONObject().put("service_worker", "background.js"))
            put("action", JSONObject().put("default_popup", "popup.html").put("default_title", defaultTitle))
        }.toString()

        return ParsedExtension(
            id = id,
            name = name,
            version = "1.0.0",
            description = "Test extension",
            defaultLocale = defaultLocale,
            manifestVersion = 3,
            permissions = permissions,
            hostPermissions = hostPermissions,
            backgroundScripts = listOf("background.js"),
            isServiceWorker = true,
            actionPopup = "popup.html",
            popupPath = "popup.html",
            actionSpec = ActionSpec(defaultPopup = "popup.html", defaultTitle = defaultTitle),
            declarativeNetRequest = DeclarativeNetRequestSpec(rulesets = rulesets),
            manifestJson = manifest,
            installPath = installPath
        )
    }

    @Test
    fun dnrLazySkipsDisabledStaticRulesetsAndLoadsOnDemand() {
        val extId = "lazydnrabcdefghijklmnopabcdefghi"
        val extDir = File(context.filesDir, "test_lazy_dnr_$extId").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            File(extDir, "enabled.json").writeText(
                """
                [
                  {
                    "id": 1,
                    "priority": 1,
                    "action": { "type": "block" },
                    "condition": { "urlFilter": "||ads.active.example^", "resourceTypes": ["script"] }
                  }
                ]
                """.trimIndent()
            )
            File(extDir, "disabled.json").writeText(
                """
                [
                  {
                    "id": 2,
                    "priority": 1,
                    "action": { "type": "block" },
                    "condition": { "urlFilter": "||tracker.optional.example^", "resourceTypes": ["script"] }
                  }
                ]
                """.trimIndent()
            )

            val rulesets = listOf(
                DeclarativeNetRequestRuleset(id = "default_list", enabled = true, path = "enabled.json"),
                DeclarativeNetRequestRuleset(id = "optional_list", enabled = false, path = "disabled.json")
            )
            val ext = createExtension(id = extId, installPath = extDir.absolutePath, rulesets = rulesets)
            registry.register(ext)

            dnrAdapter.loadStaticRulesets(extId, rulesets, extDir)

            // Enabled ruleset is populated; disabled-by-default ruleset is skipped lazily
            assertTrue(dnrAdapter.ruleStore.isStaticRulesetPopulated(extId, "default_list"))
            assertFalse(dnrAdapter.ruleStore.isStaticRulesetPopulated(extId, "optional_list"))

            // Snapshot uses zero-regex urlFilter matching (compiledUrlPattern == null)
            val snapshot = dnrAdapter.ruleStore.getSnapshot(extId)
            assertNotNull(snapshot)
            val indexedRule = snapshot!!.domainIndexedRules["ads.active.example"]?.firstOrNull()
            assertNotNull(indexedRule)
            assertNull("urlFilter should not allocate java.util.regex.Pattern", indexedRule!!.compiledUrlFilterPattern)

            assertNotNull(dnrAdapter.evaluateRequest("https://cdn.ads.active.example/ad.js", "script"))
            assertNull(dnrAdapter.evaluateRequest("https://tracker.optional.example/t.js", "script"))

            val sender = ExtensionSender(extensionId = extId, contextType = ExtensionContextType.SERVICE_WORKER)
            val availableBefore = dnrAdapter.getAvailableStaticRuleCount(sender)
            assertEquals(ExtensionDnrAdapter.GUARANTEED_MINIMUM_STATIC_RULES - 1, availableBefore)

            // Enable optional_list on demand and disable default_list
            dnrAdapter.updateEnabledRulesets(
                sender,
                JSONObject()
                    .put("enableRulesetIds", JSONArray().put("optional_list"))
                    .put("disableRulesetIds", JSONArray().put("default_list"))
            )

            assertTrue(dnrAdapter.ruleStore.isStaticRulesetPopulated(extId, "optional_list"))
            assertFalse(dnrAdapter.ruleStore.isStaticRulesetPopulated(extId, "default_list"))
            assertNull(dnrAdapter.evaluateRequest("https://cdn.ads.active.example/ad.js", "script"))
            val optionalMatch = dnrAdapter.evaluateRequest("https://sub.tracker.optional.example/t.js", "script")
            assertNotNull(optionalMatch)
            assertEquals(2, optionalMatch!!.matchedRuleId)
        } finally {
            dnrAdapter.clearExtension(extId)
            extDir.deleteRecursively()
        }
    }

    @Test
    fun dnrFastUrlFilterMatchesDomainAnchorsSeparatorsAndWildcards() {
        // Domain anchor || with separator ^
        assertTrue(dnrAdapter.matchesUrlFilterFast("https://ads.example.com/script.js", "||ads.example.com^", false))
        assertTrue(dnrAdapter.matchesUrlFilterFast("https://sub.ads.example.com:8080/a.js", "||ads.example.com^", false))
        assertFalse(dnrAdapter.matchesUrlFilterFast("https://ads.example.com.evil.org/a.js", "||ads.example.com^", false))
        assertFalse(dnrAdapter.matchesUrlFilterFast("https://notads.example.com/a.js", "||ads.example.com^", false))

        // Start/end anchors |
        assertTrue(dnrAdapter.matchesUrlFilterFast("https://example.com/pixel.gif", "|https://example.com/*.gif|", false))
        assertFalse(dnrAdapter.matchesUrlFilterFast("http://example.com/pixel.gif", "|https://example.com/*.gif|", false))
        assertFalse(dnrAdapter.matchesUrlFilterFast("https://example.com/pixel.gif?x=1", "|https://example.com/*.gif|", false))

        // Case sensitivity
        assertTrue(dnrAdapter.matchesUrlFilterFast("https://example.com/AdBanner.js", "*adbanner.js", false))
        assertFalse(dnrAdapter.matchesUrlFilterFast("https://example.com/AdBanner.js", "*adbanner.js", true))
    }

    @Test
    fun actionAdapterResolvesAndSelfHealsLocalizedMsgPlaceholderTitle() {
        val extId = "i18nactionabcdefghijklmnopabcdef"
        val extDir = File(context.filesDir, "test_i18n_$extId").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            File(extDir, "_locales/en").mkdirs()
            File(extDir, "_locales/en/messages.json").writeText(
                """
                {
                  "ADBLOCKER_EXTENSION_NAME": { "message": "Pie Adblock" }
                }
                """.trimIndent()
            )

            // Seed a poisoned persisted SharedPreferences state with __MSG_ placeholder
            val prefs = context.getSharedPreferences("swift_extension_action_states", Context.MODE_PRIVATE)
            prefs.edit().putString(
                extId,
                JSONObject()
                    .put("extensionId", extId)
                    .put("title", "__MSG_ADBLOCKER_EXTENSION_NAME__")
                    .put("enabled", true)
                    .toString()
            ).commit()
            ExtensionActionAdapter.globalActionStates.remove(extId)

            val ext = createExtension(
                id = extId,
                name = "Pie Adblock",
                defaultTitle = "__MSG_ADBLOCKER_EXTENSION_NAME__",
                installPath = extDir.absolutePath
            )
            registry.register(ext)

            val adapter = ExtensionActionAdapter(permissionManager, registry, EventManager(messageBus), context)
            val sender = ExtensionSender(extensionId = extId, contextType = ExtensionContextType.SERVICE_WORKER)
            val titleResult = adapter.getTitle(sender, JSONObject())
            val title = titleResult.optString("title", "")
            assertEquals("Pie Adblock", title)
            assertFalse(title.contains("__MSG_"))
        } finally {
            ExtensionActionAdapter.cleanupExtensionState(extId, context)
            extDir.deleteRecursively()
        }
    }

    @Test
    fun v8WorkerBootstrapExposesMv3ServiceWorkerGlobals() {
        val extId = "swsignalabcdefghijklmnopabcdefgh"
        val compiled = com.swift.browser.extensionv8.V8WorkerBootstrap.buildDefaultBootstrapScript(extId)
        assertTrue(compiled.contains("global.self = global"))
        assertTrue(compiled.contains("global.chrome"))
        assertTrue(compiled.contains("declarativeNetRequest"))
    }

    @Test
    fun extensionEngineBootstrapExposesMv3DnrAndRuntimeEnums() {
        val extId = "mv3enumsabcdefghijklmnopabcdefgh"
        val existingProvider = ExtensionDirectoryResolver.bootstrapProvider
        val script = if (existingProvider != null) {
            existingProvider.invoke(extId)
        } else {
            try {
                val engine = ExtensionEngineImpl(context, null)
                engine.registry.register(createExtension(id = extId))
                engine.compileBootstrapScript(extId)
            } finally {
                ExtensionDirectoryResolver.bootstrapProvider = null
                val field = ExtensionDirectoryResolver::class.java.getDeclaredField("globalRegistry")
                field.isAccessible = true
                field.set(ExtensionDirectoryResolver, null)
            }
        }
        assertTrue(script.contains("RuleActionType"))
        assertTrue(script.contains("ALLOW_ALL_REQUESTS"))
        assertTrue(script.contains("ResourceType"))
        assertTrue(script.contains("MAIN_FRAME"))
        assertTrue(script.contains("getAvailableStaticRuleCount"))
        assertTrue(script.contains("onRuleMatchedDebug"))
        assertTrue(script.contains("ContextType"))
        assertTrue(script.contains("OFFSCREEN_DOCUMENT"))
    }

    @Test
    fun tabsAdapterQueryAcceptsUrlArrayFilter() {
        val coreServices = BrowserCoreServices.get(context)
        val tabsAdapter = ExtensionTabsAdapter(
            tabEngine = coreServices.tabs,
            registry = registry,
            permissionManager = permissionManager,
            messageBus = messageBus,
            portManager = portManager
        )
        val extId = "tabsarrayabcdefghijklmnopabcdefg"
        val ext = createExtension(id = extId, permissions = listOf("tabs"))
        registry.register(ext)

        val tab = coreServices.tabs.createTab("https://youtube.com/watch?v=123", "YouTube", false)
        try {
            val sender = ExtensionSender(extensionId = extId, contextType = ExtensionContextType.SERVICE_WORKER)
            val query = JSONObject().put(
                "url",
                JSONArray().put("https://example.org/*").put("https://*.youtube.com/*")
            )
            val results = tabsAdapter.queryTabs(sender, query)
            var found = false
            for (i in 0 until results.length()) {
                if (results.getJSONObject(i).optString("url").contains("youtube.com")) {
                    found = true
                    break
                }
            }
            assertTrue("Expected queryTabs with JSONArray url filter to match youtube.com tab", found)
        } finally {
            coreServices.tabs.closeTab(tab.id)
        }
    }

    @Test
    fun v8ServiceWorkerBackendSupportsLocalExtensionFetchAndBlocksTraversal() {
        val extId = "v8localfetchabcdefghijklmnopabcd"
        val extDir = ExtensionDirectoryResolver.getExtensionDir(context, extId, "uBO Lite Test").apply {
            deleteRecursively()
            mkdirs()
        }
        val secretOutside = File(extDir.parentFile, "outside_secret.txt").apply {
            writeText("TOP_SECRET")
        }
        try {
            File(extDir, "rulesets/main").mkdirs()
            val rulesetPayload = """[{"id":1,"action":{"type":"block"},"condition":{"urlFilter":"||ads.test^"}}]"""
            File(extDir, "rulesets/main/default.json").writeText(rulesetPayload)

            val ext = createExtension(
                id = extId,
                name = "uBO Lite Test",
                installPath = extDir.absolutePath
            )
            registry.register(ext)

            val backend = V8ServiceWorkerBackend(context)
            val swRegistry = ServiceWorkerRegistry()
            backend.setMessagingInfrastructure(
                messageBus = messageBus,
                portManager = portManager,
                serviceWorkerRegistry = swRegistry,
                wakeController = ServiceWorkerWakeController(
                    serviceWorkerRegistry = swRegistry,
                    executionBackend = backend,
                    extensionRegistry = registry,
                    bootstrapScriptProvider = { "" },
                    lifecyclePolicy = Mv3ServiceWorkerLifecycleCoordinator(swRegistry)
                ),
                extensionRegistry = registry
            )

            // 1. Canonical chrome-extension:// URL
            val canonicalRes = backend.readLocalExtensionResource(
                extId,
                "chrome-extension://$extId/rulesets/main/default.json?v=1"
            )
            assertNull(canonicalRes.errorMessage)
            assertNotNull(canonicalRes.responseJson)
            assertTrue(canonicalRes.responseJson!!.getBoolean("ok"))
            assertEquals(200, canonicalRes.responseJson!!.getInt("status"))
            assertEquals(rulesetPayload, canonicalRes.responseJson!!.getString("body"))
            assertTrue(
                canonicalRes.responseJson!!.getJSONObject("headers")
                    .getString("content-type")
                    .startsWith("application/json")
            )

            // 2. Relative URL (as used by uBO Lite / AdGuard MV3)
            val relativeRes = backend.readLocalExtensionResource(extId, "/rulesets/main/default.json")
            assertNull(relativeRes.errorMessage)
            assertEquals(200, relativeRes.responseJson!!.getInt("status"))
            assertEquals(rulesetPayload, relativeRes.responseJson!!.getString("body"))

            // 3. Missing file resolves cleanly as 404 (ok=false), never throws
            val missingRes = backend.readLocalExtensionResource(extId, "rulesets/does-not-exist.json")
            assertNull(missingRes.errorMessage)
            assertFalse(missingRes.responseJson!!.getBoolean("ok"))
            assertEquals(404, missingRes.responseJson!!.getInt("status"))

            // 4. Cross-extension access is strictly rejected
            val crossExtRes = backend.readLocalExtensionResource(
                extId,
                "chrome-extension://anotherextensionid00000000000000/rulesets/main/default.json"
            )
            assertNotNull(crossExtRes.errorMessage)
            assertTrue(crossExtRes.errorMessage!!.contains("Cross-extension", ignoreCase = true))

            // 5. Path traversal is strictly rejected
            val traversalRes = backend.readLocalExtensionResource(extId, "../outside_secret.txt")
            assertNotNull(traversalRes.errorMessage)
            val traversalUrlRes = backend.readLocalExtensionResource(
                extId,
                "chrome-extension://$extId/../outside_secret.txt"
            )
            assertNotNull(traversalUrlRes.errorMessage)

            // 6. data: URI support (base64 + plain)
            val dataBase64 = backend.readDataUriResource("data:application/json;base64,eyJvayI6dHJ1ZX0=")
            assertNull(dataBase64.errorMessage)
            assertEquals(200, dataBase64.responseJson!!.getInt("status"))
            assertEquals("{\"ok\":true}", dataBase64.responseJson!!.getString("body"))
        } finally {
            secretOutside.delete()
            extDir.deleteRecursively()
        }
    }

    @Test
    fun backendSelectorConfinesNativeV8StrictlyToMv3ServiceWorkers() {
        val v8Backend = V8ServiceWorkerBackend(context)
        val selector = ServiceWorkerBackendSelector(
            context = context,
            v8Backend = v8Backend
        )

        val mv2Ext = createExtension(id = "mv2extabcdefghijklmnopabcdefghij").copy(
            manifestVersion = 2,
            isServiceWorker = false,
            backgroundSpec = BackgroundSpec(scripts = listOf("background.js"))
        )
        val mv3Ext = createExtension(id = "mv3extabcdefghijklmnopabcdefghij").copy(
            manifestVersion = 3,
            isServiceWorker = true,
            backgroundSpec = BackgroundSpec(serviceWorker = "background.js")
        )

        try {
            selector.selectBackendForExtension(mv2Ext)
            fail("MV2 extension must be rejected by selectBackendForExtension()")
        } catch (_: IllegalArgumentException) {
            // Expected: MV2 is strictly isolated from Native V8
        }

        // MV3 service workers route exclusively to V8ServiceWorkerBackend
        assertSame(
            "MV3 service worker extensions route to V8ServiceWorkerBackend",
            v8Backend,
            selector.selectBackendForExtension(mv3Ext)
        )
    }
}
