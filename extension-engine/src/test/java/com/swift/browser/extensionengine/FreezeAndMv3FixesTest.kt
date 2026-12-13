package com.swift.browser.extensionengine

import android.content.Context
import android.os.Looper
import android.webkit.ValueCallback
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import com.swift.browser.extensionengine.origin.ExtensionUrl
import com.swift.browser.extensionengine.resources.ExtensionResourceResolver
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
class FreezeAndMv3FixesTest {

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

    private fun createMv3Extension(
        id: String = "abcdefghijklmnopabcdefghijklmnop",
        permissions: List<String> = listOf("storage", "declarativeNetRequest"),
        hostPermissions: List<String> = listOf("<all_urls>")
    ): ParsedExtension {
        val manifest = JSONObject().apply {
            put("manifest_version", 3)
            put("name", "Test MV3 Ext")
            put("version", "1.0.0")
            put("permissions", JSONArray(permissions))
            put("host_permissions", JSONArray(hostPermissions))
            put("background", JSONObject().put("service_worker", "background.js"))
            put("action", JSONObject().put("default_popup", "popup/index.html"))
        }.toString()

        return ParsedExtension(
            id = id,
            name = "Test MV3 Ext",
            version = "1.0.0",
            description = "Test MV3 Extension",
            manifestVersion = 3,
            permissions = permissions,
            hostPermissions = hostPermissions,
            backgroundScripts = listOf("background.js"),
            isServiceWorker = true,
            contentScripts = emptyList(),
            actionPopup = "popup/index.html",
            popupPath = "popup/index.html",
            optionsPage = "",
            manifestJson = manifest,
            allowedInPrivate = false
        )
    }

    @Test
    fun dnrDomainAnchoredRulesIndexAndMatchCorrectly() {
        val ext = createMv3Extension(id = "dnrextabcdefghijklmnopabcdefghij")
        registry.register(ext)

        val rules = listOf(
            DnrRule(
                id = 1,
                priority = 1,
                action = DnrAction(type = "block"),
                condition = DnrCondition(urlFilter = "||ads.example.com^")
            ),
            DnrRule(
                id = 2,
                priority = 1,
                action = DnrAction(type = "block"),
                condition = DnrCondition(urlFilter = "||tracker.example.org/pixel.js")
            ),
            DnrRule(
                id = 3,
                priority = 1,
                action = DnrAction(type = "block"),
                condition = DnrCondition(urlFilter = "*/banner.png")
            )
        )
        dnrAdapter.registerStaticRuleset(ext.id, "easylist", true, rules)

        val snapshot = dnrAdapter.ruleStore.getSnapshot(ext.id)
        assertNotNull(snapshot)
        assertEquals(1, snapshot!!.globalRules.size)
        assertTrue(snapshot.domainIndexedRules.containsKey("ads.example.com"))
        assertTrue(snapshot.domainIndexedRules.containsKey("tracker.example.org"))

        // Subdomain & exact host match for ||ads.example.com^
        val subMatch = dnrAdapter.evaluateRequest("https://cdn.ads.example.com/ad.js", "script")
        assertNotNull(subMatch)
        assertEquals("block", subMatch!!.actionType)

        // Subdomain/path match for ||tracker.example.org/pixel.js
        val pathMatch = dnrAdapter.evaluateRequest("https://sub.tracker.example.org/pixel.js?v=1", "script")
        assertNotNull(pathMatch)
        assertEquals(2, pathMatch!!.matchedRuleId)

        // Must NOT match lookalike suffix domain ads.example.com.attacker.org
        val lookalikeMiss = dnrAdapter.evaluateRequest("https://ads.example.com.attacker.org/ad.js", "script")
        assertNull(lookalikeMiss)

        // Wildcard global rule still matches
        val globalMatch = dnrAdapter.evaluateRequest("https://other.example.net/assets/banner.png", "image")
        assertNotNull(globalMatch)
        assertEquals(3, globalMatch!!.matchedRuleId)
    }

    @Test
    fun dnrDeactivateAndReactivateRestoresSnapshotWithoutDiskReload() {
        val ext = createMv3Extension(id = "dnrtoggleabcdefghijklmnopabcdefg")
        registry.register(ext)

        val rules = listOf(
            DnrRule(
                id = 10,
                priority = 1,
                action = DnrAction(type = "block"),
                condition = DnrCondition(urlFilter = "||blocked.example.com^")
            )
        )
        dnrAdapter.registerStaticRuleset(ext.id, "default", true, rules)
        assertTrue(dnrAdapter.ruleStore.hasStaticRulesetsLoaded(ext.id))
        assertNotNull(dnrAdapter.evaluateRequest("https://blocked.example.com/script.js", "script"))

        dnrAdapter.deactivateExtension(ext.id)
        assertNull(dnrAdapter.ruleStore.getSnapshot(ext.id))
        assertNull(dnrAdapter.evaluateRequest("https://blocked.example.com/script.js", "script"))
        assertTrue(dnrAdapter.ruleStore.hasStaticRulesetsLoaded(ext.id))

        dnrAdapter.reactivateExtension(ext.id)
        assertNotNull(dnrAdapter.ruleStore.getSnapshot(ext.id))
        val restored = dnrAdapter.evaluateRequest("https://blocked.example.com/script.js", "script")
        assertNotNull(restored)
        assertEquals(10, restored!!.matchedRuleId)
    }

    private fun buildBridge(
        ext: ParsedExtension,
        webView: WebView,
        swRegistry: ServiceWorkerRegistry = ServiceWorkerRegistry(),
        onReloadRequested: ((String) -> Unit)? = null
    ): RuntimeBridge {
        val db = ExtensionDatabase.getInstance(context)
        val storageManager = StorageManager(db)
        val storageBackend = ExtensionStorageBackend(storageManager)
        val tabMessenger = TabMessenger(messageBus)
        val activeTabManager = ActiveTabManager(null)
        val tabBridge = TabBridge(tabMessenger, activeTabManager, portManager)
        val eventManager = EventManager(messageBus)
        val webRequestAdapter = ExtensionWebRequestAdapter(permissionAdapter, registry, eventManager, dnrAdapter)
        val scriptInjector = ScriptInjector()
        val cssInjector = CssInjector()
        val contentScriptManager = ContentScriptManager(context, permissionManager, scriptInjector, cssInjector, registry)
        val worldAwareScriptExecutor = WorldAwareScriptExecutor()
        val scriptingAdapter = ExtensionScriptingAdapter(
            permissionAdapter = permissionAdapter,
            registry = registry,
            contentScriptManager = contentScriptManager,
            scriptInjector = scriptInjector,
            cssInjector = cssInjector,
            worldAwareScriptExecutor = worldAwareScriptExecutor,
            permissionManager = permissionManager
        )
        val coreServices = BrowserCoreServices.get(context)
        val tabsAdapter = ExtensionTabsAdapter(
            tabEngine = coreServices.tabs,
            registry = registry,
            permissionManager = permissionManager,
            messageBus = messageBus,
            portManager = portManager
        )
        return RuntimeBridge(
            context = context,
            webView = webView,
            storageManager = storageManager,
            storageBackend = storageBackend,
            messageBus = messageBus,
            delegate = null,
            eventManager = eventManager,
            tabId = null,
            portManager = portManager,
            tabBridge = tabBridge,
            registry = registry,
            permissionManager = permissionManager,
            isPrivate = false,
            privateSessionId = null,
            permissionsAdapter = permissionAdapter,
            dnrAdapter = dnrAdapter,
            webRequestAdapter = webRequestAdapter,
            scriptingAdapter = scriptingAdapter,
            actionAdapter = ExtensionActionAdapter(permissionManager, registry, eventManager, context),
            contextMenusAdapter = ExtensionContextMenusAdapter(permissionManager, registry, eventManager),
            commandsAdapter = ExtensionCommandsAdapter(permissionManager, registry, eventManager),
            omniboxAdapter = ExtensionOmniboxAdapter(permissionManager, registry, eventManager),
            sidePanelAdapter = ExtensionSidePanelAdapter(permissionManager, registry),
            managementAdapter = ExtensionManagementAdapter(permissionManager, registry, eventManager),
            topSitesAdapter = ExtensionTopSitesAdapter(permissionManager, registry),
            idleAdapter = ExtensionIdleAdapter(permissionManager, registry),
            ttsAdapter = ExtensionTtsAdapter(permissionManager, registry),
            searchAdapter = ExtensionSearchAdapter(permissionManager, registry),
            alarmsAdapter = ExtensionAlarmsAdapter(permissionManager, registry, eventManager),
            systemAdapter = ExtensionSystemAdapter(permissionManager, registry),
            notificationsAdapter = ExtensionNotificationsAdapter(context, permissionManager, registry, eventManager),
            coreServices = coreServices,
            webNavigationAdapter = ExtensionWebNavigationAdapter(permissionAdapter, registry, eventManager, coreServices.tabs),
            tabsAdapter = tabsAdapter,
            windowsAdapter = ExtensionWindowsAdapter(coreServices.tabs, tabsAdapter, registry, permissionManager),
            tabGroupsAdapter = ExtensionTabGroupsAdapter(coreServices.tabs, registry, permissionManager),
            sessionsAdapter = ExtensionSessionsAdapter(context, coreServices.tabs, tabsAdapter, registry, permissionManager),
            cookieAdapter = ExtensionCookieAdapter(context, permissionAdapter, registry, eventManager),
            bookmarksAdapter = ExtensionBookmarksAdapter(context, permissionManager, registry, eventManager, coreServices.bookmarks),
            historyAdapter = ExtensionHistoryAdapter(permissionManager, registry, eventManager, coreServices.history),
            downloadsAdapter = ExtensionDownloadsAdapter(context, permissionManager, registry, eventManager, coreServices.downloads),
            browsingDataAdapter = ExtensionBrowsingDataAdapter(context, permissionManager, registry, coreServices.history, coreServices.bookmarks, coreServices.downloads),
            privacyAdapter = ExtensionPrivacyAdapter(context, permissionManager, registry),
            contentSettingsAdapter = ExtensionContentSettingsAdapter(context, permissionManager, registry),
            offscreenAdapter = ExtensionOffscreenAdapter(context, permissionManager, registry),
            userScriptsAdapter = ExtensionUserScriptsAdapter(context, permissionManager, registry, worldAwareScriptExecutor),
            powerAdapter = ExtensionPowerAdapter(context, permissionManager, registry),
            serviceWorkerRegistry = swRegistry,
            onReloadRequested = onReloadRequested
        )
    }

    @Test
    fun runtimeBridgeExecutesOffMainAndQuotesStringResult() {
        val ext = createMv3Extension(id = "bridgeextabcdefghijklmnopabcdefg")
        registry.register(ext)

        val callbackOnWorkerThread = AtomicBoolean(false)
        val reloadLatch = CountDownLatch(1)
        val evaluatedScripts = CopyOnWriteArrayList<String>()

        val webView = object : WebView(context) {
            override fun getUrl(): String = ExtensionUrl.toWebViewUrl(ext.id, "popup/index.html")
            override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
                evaluatedScripts.add(script)
                super.evaluateJavascript(script, resultCallback)
            }
        }

        val bridge = buildBridge(
            ext = ext,
            webView = webView,
            onReloadRequested = {
                callbackOnWorkerThread.set(Thread.currentThread() != Looper.getMainLooper().thread)
                reloadLatch.countDown()
            }
        )
        bridge.updateCurrentUrl(ExtensionUrl.toWebViewUrl(ext.id, "popup/index.html"))

        // 1. Verify runtime.reload runs off Main thread
        val reloadPayload = JSONObject().apply {
            put("api", "runtime.reload")
            put("extensionId", ext.id)
            put("args", JSONArray())
        }
        bridge.postMessage(reloadPayload.toString(), "cb_reload_1")
        assertTrue("onReloadRequested should fire", reloadLatch.await(3, TimeUnit.SECONDS))
        assertTrue("Bridge call must execute off Main thread", callbackOnWorkerThread.get())

        // 2. Verify String result from identity.getRedirectURL is JSON-quoted in window._extResponse
        val redirectPayload = JSONObject().apply {
            put("api", "identity.getRedirectURL")
            put("extensionId", ext.id)
            put("args", JSONArray().put("oauth2"))
        }
        bridge.postMessage(redirectPayload.toString(), "cb_redir_1")

        val deadline = System.currentTimeMillis() + 3000
        var scriptCaptured: String? = null
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            scriptCaptured = evaluatedScripts.firstOrNull { it.contains("cb_redir_1") }
                ?: Shadows.shadowOf(webView).lastEvaluatedJavascript?.takeIf { it.contains("cb_redir_1") }
            if (scriptCaptured != null) break
            Thread.sleep(20)
        }

        assertNotNull("Expected evaluateJavascript call for cb_redir_1", scriptCaptured)
        val expectedUrl = "https://${ext.id}.chromiumapp.org/oauth2"
        assertTrue(
            "Expected quoted redirect URL in JS response, got: $scriptCaptured",
            scriptCaptured!!.contains(JSONObject.quote(expectedUrl))
        )
        bridge.dispose()
    }

    @Test
    fun jsRouterSupportsManagementGetSelfRuntimeGetContextsAndIdentityRedirect() = runBlocking {
        val ext = createMv3Extension(
            id = "routerextabcdefghijklmnopabcdefg",
            permissions = listOf("storage")
        )
        registry.register(ext)

        val swRegistry = ServiceWorkerRegistry()
        swRegistry.register(ext.id, "background.js", isMV3 = true)
        assertTrue(swRegistry.transitionState(ext.id, ServiceWorkerState.DORMANT))
        assertTrue(swRegistry.transitionState(ext.id, ServiceWorkerState.WAKE))
        assertTrue(swRegistry.transitionState(ext.id, ServiceWorkerState.ACTIVE))

        val webView = object : WebView(context) {
            override fun getUrl(): String = ExtensionUrl.toWebViewUrl(ext.id, "popup/index.html")
        }
        val bridge = buildBridge(ext, webView, swRegistry = swRegistry)
        bridge.updateCurrentUrl(ExtensionUrl.toWebViewUrl(ext.id, "popup/index.html"))

        val sender = ExtensionSender(
            extensionId = ext.id,
            contextType = ExtensionContextType.EXTENSION_PAGE,
            url = ExtensionUrl.toWebViewUrl(ext.id, "popup/index.html"),
            origin = ExtensionUrl.toWebViewOrigin(ext.id),
            frameId = 0,
            documentId = "doc_popup_1"
        )

        // 1. management.getSelf works WITHOUT "management" permission in manifest
        val selfInfo = bridge.jsRouter.handleCall(sender, "management.getSelf", JSONArray()) as JSONObject
        assertEquals(ext.id, selfInfo.getString("id"))
        assertTrue(selfInfo.getBoolean("enabled"))

        // 2. runtime.getContexts filters accurately on contextTypes=["BACKGROUND"]
        val bgFilter = JSONObject().put("contextTypes", JSONArray().put("BACKGROUND"))
        val bgContexts = bridge.jsRouter.handleCall(
            sender,
            "runtime.getContexts",
            JSONArray().put(bgFilter)
        ) as JSONArray
        assertEquals(1, bgContexts.length())
        assertEquals("BACKGROUND", bgContexts.getJSONObject(0).getString("contextType"))
        assertEquals(
            "chrome-extension://${ext.id}/background.js",
            bgContexts.getJSONObject(0).getString("documentUrl")
        )

        // Also check unfiltered includes both BACKGROUND and canonicalized POPUP URL
        val allContexts = bridge.jsRouter.handleCall(sender, "runtime.getContexts", JSONArray()) as JSONArray
        assertEquals(2, allContexts.length())
        val popupCtx = (0 until allContexts.length())
            .map { allContexts.getJSONObject(it) }
            .first { it.getString("contextType") == "POPUP" }
        assertEquals("chrome-extension://${ext.id}/popup/index.html", popupCtx.getString("documentUrl"))

        // 3. identity.getRedirectURL returns canonical chromiumapp.org redirect URL
        val redirectUrl = bridge.jsRouter.handleCall(
            sender,
            "identity.getRedirectURL",
            JSONArray().put("oauth2")
        ) as String
        assertEquals("https://${ext.id}.chromiumapp.org/oauth2", redirectUrl)

        bridge.dispose()
    }

    @Test
    fun resourceResolverRewritesExtensionSchemeUrlsInCss() {
        val extId = "cssresolverabcdefghijklmnopabcde"
        val ext = createMv3Extension(id = extId)
        registry.register(ext)

        val extDir = ExtensionDirectoryResolver.getExtensionDir(context, extId, ext.name)
        val cssDir = File(extDir, "styles").apply { mkdirs() }
        val cssFile = File(cssDir, "popup.css")
        cssFile.writeText(
            """
            @font-face {
              font-family: 'Material Icons';
              src: url("chrome-extension://__MSG_@@extension_id__/fonts/material.woff2") format('woff2');
            }
            .hero {
              background-image: url("chrome-extension://$extId/img/bg.png");
            }
            """.trimIndent()
        )

        val resolver = ExtensionResourceResolver(context, registry, permissionManager)
        val result = resolver.resolveResource(
            requestUrlStr = "chrome-extension://$extId/styles/popup.css",
            initiatorUrlStr = ExtensionUrl.toWebViewUrl(extId, "popup/index.html")
        )
        assertEquals("text/css", result.mimeType)
        val rewritten = result.inputStreamProvider!!.invoke().bufferedReader().readText()
        val expectedOrigin = ExtensionUrl.toWebViewOrigin(extId)
        assertTrue(rewritten.contains("url(\"$expectedOrigin/fonts/material.woff2\")"))
        assertTrue(rewritten.contains("url(\"$expectedOrigin/img/bg.png\")"))
        assertFalse(rewritten.contains("__MSG_@@extension_id__"))
        assertFalse(rewritten.contains("chrome-extension://"))
    }

    @Test
    fun manifestParserNormalizesLeadingSlashAndRejectsTraversal() {
        val parser = ManifestParser()
        val validManifest = JSONObject().apply {
            put("manifest_version", 3)
            put("name", "uBOL Style Test")
            put("version", "1.0.0")
            put("background", JSONObject().put("service_worker", "/js/background.js"))
            put("action", JSONObject().put("default_popup", "/popup.html"))
            put("content_scripts", JSONArray().put(JSONObject().apply {
                put("matches", JSONArray().put("https://*.example.com/*"))
                put("js", JSONArray().put("/js/content.js"))
                put("css", JSONArray().put("/css/style.css"))
            }))
            put("declarative_net_request", JSONObject().put("rule_resources", JSONArray().put(JSONObject().apply {
                put("id", "ruleset_1")
                put("path", "/rulesets/main.json")
                put("enabled", true)
            })))
            put("web_accessible_resources", JSONArray().put(JSONObject().apply {
                put("resources", JSONArray().put("/web_accessible_resources/noop.txt").put("./images/icon.png"))
                put("matches", JSONArray().put("<all_urls>"))
            }))
        }.toString()

        val parsed = parser.parse(validManifest)
        assertEquals("js/background.js", parsed.backgroundSpec.serviceWorker)
        assertEquals("popup.html", parsed.actionPopup)
        assertEquals(listOf("js/content.js"), parsed.contentScripts[0].js)
        assertEquals(listOf("css/style.css"), parsed.contentScripts[0].css)
        assertEquals("rulesets/main.json", parsed.declarativeNetRequest.rulesets[0].path)
        assertEquals("web_accessible_resources/noop.txt", parsed.webAccessibleResources[0].resources[0])
        assertEquals("images/icon.png", parsed.webAccessibleResources[0].resources[1])

        // Verify dangerous traversal / double-slash paths remain strictly rejected
        for (unsafe in listOf("//etc/passwd", "/../secret.txt", "/%2e%2e/secret.txt", "/%2fetc/passwd")) {
            val badManifest = JSONObject().apply {
                put("manifest_version", 3)
                put("name", "Unsafe Test")
                put("version", "1.0.0")
                put("web_accessible_resources", JSONArray().put(JSONObject().apply {
                    put("resources", JSONArray().put(unsafe))
                    put("matches", JSONArray().put("<all_urls>"))
                }))
            }.toString()
            val result = parser.validateAndParse(badManifest)
            assertTrue("Expected SecurityPolicyViolation for '$unsafe'", result is ManifestParseResult.Failure)
        }
    }

    @Test
    fun dnrWithHostAccessWorksThroughJsRouterAndPersistsAtomically() = runBlocking {
        val extId = "dnrhostaccessabcdefghijklmnopab"
        val ext = createMv3Extension(
            id = extId,
            permissions = listOf("declarativeNetRequestWithHostAccess"),
            hostPermissions = listOf("https://*.ads.example/*")
        )
        registry.register(ext)

        val webView = WebView(context)
        val bridge = buildBridge(ext, webView)
        val sender = ExtensionSender(
            extensionId = extId,
            contextType = ExtensionContextType.SERVICE_WORKER,
            url = "chrome-extension://$extId/background.js",
            origin = "chrome-extension://$extId"
        )

        val ruleObj = JSONObject().apply {
            put("id", 77)
            put("priority", 2)
            put("action", JSONObject().put("type", "block"))
            put(
                "condition",
                JSONObject()
                    .put("urlFilter", "||tracker.ads.example^")
                    .put("resourceTypes", JSONArray().put("script"))
            )
        }
        val updateArgs = JSONArray().put(JSONObject().put("addRules", JSONArray().put(ruleObj)))
        val res = bridge.jsRouter.handleCall(sender, "declarativeNetRequest.updateDynamicRules", updateArgs) as JSONObject
        assertEquals("success", res.getString("status"))

        // Persisted in atomic file under filesDir/orion_dnr_dynamic, not SharedPreferences XML
        val atomicFile = File(File(context.filesDir, "orion_dnr_dynamic"), "$extId.json")
        assertTrue("Expected atomic DNR JSON file to exist", atomicFile.exists())
        val prefs = context.getSharedPreferences("orion_dnr_dynamic_rules_v1", Context.MODE_PRIVATE)
        assertFalse("SharedPreferences should not hold dynamic DNR rules", prefs.contains(extId))

        // Reload store into a fresh adapter and verify rule evaluation + matched history synchronization
        val reloadedAdapter = ExtensionDnrAdapter(permissionAdapter, registry, ExtensionDnrRuleStore(context))
        val match = reloadedAdapter.evaluateRequest("https://cdn.tracker.ads.example/pixel.js", "script")
        assertNotNull(match)
        assertEquals(77, match!!.matchedRuleId)
        val matchedInfo = reloadedAdapter.getMatchedRules(sender)
        assertEquals(1, matchedInfo.getJSONArray("rulesMatchedInfo").length())

        bridge.dispose()
    }

    @Test
    fun sidePanelAdapterOpenUsesInjectedContextWithoutExplicitContextArg() {
        val extId = "sidepanelctxabcdefghijklmnopabcd"
        val extDir = ExtensionDirectoryResolver.getExtensionDir(context, extId, "Side Panel Ext")
        extDir.mkdirs()
        File(extDir, "panel.html").writeText("<html><body>Panel</body></html>")

        val ext = ParsedExtension(
            id = extId,
            name = "Side Panel Ext",
            version = "1.0.0",
            manifestVersion = 3,
            sidePanelPath = "/panel.html?mode=compact",
            permissions = listOf("sidePanel"),
            manifestJson = JSONObject().apply {
                put("manifest_version", 3)
                put("name", "Side Panel Ext")
                put("version", "1.0.0")
                put("permissions", JSONArray().put("sidePanel"))
                put("side_panel", JSONObject().put("default_path", "/panel.html?mode=compact"))
            }.toString()
        )
        registry.register(ext)

        val adapter = ExtensionSidePanelAdapter(permissionManager, registry, context)
        val sender = ExtensionSender(extensionId = extId, contextType = ExtensionContextType.SERVICE_WORKER)
        val openResult = adapter.open(sender, JSONObject())
        assertTrue(openResult.getBoolean("opened"))
        assertEquals("panel.html", openResult.getString("path"))
    }
}
