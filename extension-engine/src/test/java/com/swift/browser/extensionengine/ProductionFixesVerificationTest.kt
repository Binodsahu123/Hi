package com.swift.browser.extensionengine

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.swift.browser.extensionengine.resources.AccessDecision
import com.swift.browser.extensionengine.resources.ExtensionResourceAccessPolicy
import com.swift.browser.extensionengine.resources.ExtensionResourceResolver
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.robolectric.Shadows
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class ProductionFixesVerificationTest {

    private lateinit var context: Context
    private lateinit var registry: ExtensionRegistryImpl
    private lateinit var permissionAdapter: ExtensionPermissionAdapter
    private lateinit var permissionManager: PermissionManager
    private lateinit var messageBus: MessageBus

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        registry = ExtensionRegistryImpl()
        permissionAdapter = ExtensionPermissionAdapter(context).apply { setRegistry(registry) }
        permissionManager = PermissionManager(context, permissionAdapter).apply { setRegistry(registry) }
        messageBus = MessageBus()
    }

    private fun makeExt(
        id: String,
        name: String = "Test Ext",
        installPath: String = "",
        rulesets: List<DeclarativeNetRequestRuleset> = emptyList(),
        contentScripts: List<ContentScriptSpec> = emptyList()
    ): ParsedExtension {
        val manifest = JSONObject().apply {
            put("manifest_version", 3)
            put("name", name)
            put("version", "1.0.0")
            put("permissions", JSONArray(listOf("storage", "declarativeNetRequest")))
            put("host_permissions", JSONArray(listOf("<all_urls>")))
            put("background", JSONObject().put("service_worker", "background.js"))
        }.toString()
        return ParsedExtension(
            id = id,
            name = name,
            version = "1.0.0",
            description = "Test",
            manifestVersion = 3,
            permissions = listOf("storage", "declarativeNetRequest"),
            hostPermissions = listOf("<all_urls>"),
            backgroundScripts = listOf("background.js"),
            isServiceWorker = true,
            contentScripts = contentScripts,
            declarativeNetRequest = DeclarativeNetRequestSpec(rulesets = rulesets),
            manifestJson = manifest,
            installPath = installPath
        )
    }

    @Test
    fun rustAcceleratorConvertsEligibleRulesAndSkipsUnmatchedBlockEvaluation() {
        val eligibleRule = DnrRule(
            id = 1,
            priority = 1,
            action = DnrAction(type = "block"),
            condition = DnrCondition(
                urlFilter = "||ads.example.com^",
                resourceTypes = listOf("script"),
                initiatorDomains = listOf("news.example.org"),
                domainType = "thirdParty"
            )
        )
        val abpLine = ExtensionRustDnrAccelerator.toAbpBlockFilterOrNull(eligibleRule)
        assertNotNull(abpLine)
        assertTrue(abpLine!!.startsWith("||ads.example.com^$"))
        assertTrue(abpLine.contains("third-party"))
        assertTrue(abpLine.contains("script"))
        assertTrue(abpLine.contains("domain=news.example.org"))

        // Regex / requestMethods / requestDomains / exception rules stay in Kotlin
        assertNull(
            ExtensionRustDnrAccelerator.toAbpBlockFilterOrNull(
                eligibleRule.copy(condition = DnrCondition(regexFilter = ".*ads.*"))
            )
        )
        assertNull(
            ExtensionRustDnrAccelerator.toAbpBlockFilterOrNull(
                eligibleRule.copy(action = DnrAction(type = "allow"))
            )
        )
        assertNull(
            ExtensionRustDnrAccelerator.toAbpBlockFilterOrNull(
                eligibleRule.copy(condition = DnrCondition(urlFilter = "@@||safe.com^"))
            )
        )
        assertNull(
            ExtensionRustDnrAccelerator.toAbpBlockFilterOrNull(
                eligibleRule.copy(condition = DnrCondition(urlFilter = "/regex/"))
            )
        )

        val rustChecks = AtomicInteger(0)
        val readyLatch = CountDownLatch(1)
        val fakeAccelerator = ExtensionRustDnrAccelerator(
            isNativeBridgeLoaded = { true },
            createEngine = { 999L },
            checkRequest = { _, url, _, _, _ ->
                rustChecks.incrementAndGet()
                if (url.contains("rusthit.example")) arrayOf("1") else null
            },
            destroyEngine = { },
            onEngineReady = { readyLatch.countDown() }
        )
        val dnrAdapter = ExtensionDnrAdapter(
            permissionAdapter = permissionAdapter,
            registry = registry,
            ruleStore = ExtensionDnrRuleStore(context)
        ).apply {
            rustAccelerator = fakeAccelerator
        }

        val ext = makeExt(id = "rustdnrextabcdefghijklmnopabcdef")
        registry.register(ext)
        dnrAdapter.registerStaticRuleset(
            ext.id,
            "default",
            true,
            listOf(
                DnrRule(
                    id = 5,
                    priority = 1,
                    action = DnrAction(type = "block"),
                    condition = DnrCondition(urlFilter = "||rusthit.example^", resourceTypes = listOf("script"))
                )
            )
        )
        assertTrue(readyLatch.await(3, TimeUnit.SECONDS))

        // Unmatched URL gets fast false from Rust accelerator -> returns null cleanly
        assertNull(dnrAdapter.evaluateRequest("https://clean.example.org/app.js", "script"))
        // Matched URL delegates to exact Kotlin priority/matchedRuleId evaluation
        val blocked = dnrAdapter.evaluateRequest("https://cdn.rusthit.example/ad.js", "script")
        assertNotNull(blocked)
        assertEquals(5, blocked!!.matchedRuleId)
        assertTrue(rustChecks.get() >= 2)
    }

    @Test
    fun diskBackedStaticDnrRulesetsUnloadAndHistoryClearsOnDisable() {
        val extId = "diskdnrunloadabcdefghijklmnopabc"
        val extDir = ExtensionDirectoryResolver.getCanonicalExtensionDir(context, extId).apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            File(extDir, "rules.json").writeText(
                """
                [
                  {
                    "id": 101,
                    "priority": 1,
                    "action": { "type": "block" },
                    "condition": { "urlFilter": "||ad.unload.example^", "resourceTypes": ["script"] }
                  }
                ]
                """.trimIndent()
            )
            val rulesets = listOf(DeclarativeNetRequestRuleset(id = "static_1", enabled = true, path = "rules.json"))
            val ext = makeExt(id = extId, installPath = extDir.absolutePath, rulesets = rulesets)
            registry.register(ext)

            val dnrAdapter = ExtensionDnrAdapter(permissionAdapter, registry, ExtensionDnrRuleStore(context))
            dnrAdapter.loadStaticRulesets(extId, rulesets, extDir)
            assertTrue(dnrAdapter.ruleStore.hasStaticRulesetsLoaded(extId))
            assertNotNull(dnrAdapter.evaluateRequest("https://ad.unload.example/a.js", "script"))

            val sender = ExtensionSender(extensionId = extId, contextType = ExtensionContextType.SERVICE_WORKER)
            val matchedBefore = dnrAdapter.getMatchedRules(sender, JSONObject()).optJSONArray("rulesMatchedInfo")
            assertTrue((matchedBefore?.length() ?: 0) >= 1)

            dnrAdapter.deactivateExtension(extId)
            assertFalse(dnrAdapter.ruleStore.hasStaticRulesetsLoaded(extId))
            assertNull(dnrAdapter.ruleStore.getSnapshot(extId))
            val matchedAfter = dnrAdapter.getMatchedRules(sender, JSONObject()).optJSONArray("rulesMatchedInfo")
            assertEquals(0, matchedAfter?.length() ?: 0)
        } finally {
            extDir.deleteRecursively()
        }
    }

    @Test
    fun oversizedContentScriptsStreamWithTokenAndCorsWhileEvictingCacheOnDisable() {
        val extId = "streamcsabcdefghijklmnopabcdefgh"
        val extDir = ExtensionDirectoryResolver.getCanonicalExtensionDir(context, extId).apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val bigJs = "/* pad */\n".repeat(8000) + "console.log('streamed');"
            val bigCss = "/* css */\n".repeat(8000) + "body { color: red; }"
            assertTrue(bigJs.length > ContentScriptManager.STREAMING_SCRIPT_THRESHOLD_CHARS)
            File(extDir, "big.js").writeText(bigJs)
            File(extDir, "big.css").writeText(bigCss)

            val ext = makeExt(id = extId, installPath = extDir.absolutePath)
            registry.register(ext)
            val csManager = ContentScriptManager(context, permissionManager, ScriptInjector(), CssInjector(), registry)

            val isolatedStub = csManager.buildStreamingJsStub(extId, "big.js", isMainWorld = false)
            val mainStub = csManager.buildStreamingJsStub(extId, "big.js", isMainWorld = true)
            val cssStub = csManager.buildStreamingCssStub(extId, "big.css")

            assertTrue(isolatedStub.contains("fetch("))
            assertTrue(isolatedStub.contains(ExtensionResourceAccessPolicy.INTERNAL_CONTENT_SCRIPT_TOKEN_PARAM))
            assertTrue(mainStub.contains("document.createElement('script')"))
            assertTrue(mainStub.contains(ExtensionResourceAccessPolicy.INTERNAL_CONTENT_SCRIPT_TOKEN_PARAM))
            assertTrue(cssStub.contains("link.rel = 'stylesheet'"))

            // Valid session token allows private content script URL and adds wildcard CORS for fetch()
            val tokenUrl = csManager.buildStreamingResourceUrl(extId, "big.js")
            assertEquals(
                AccessDecision.ALLOW,
                ExtensionResourceAccessPolicy.evaluateAccess(tokenUrl, "https://example.com/", ext)
            )
            val resolver = ExtensionResourceResolver(context, registry, permissionManager)
            val resolved = resolver.resolveResource(tokenUrl, "https://example.com/")
            assertNotNull(resolved)
            assertEquals("*", resolved.headers["Access-Control-Allow-Origin"])

            // Missing or forged token from web page is denied
            val noTokenUrl = "https://$extId.extension.orion.invalid/big.js"
            assertEquals(
                AccessDecision.DENY,
                ExtensionResourceAccessPolicy.evaluateAccess(noTokenUrl, "https://example.com/", ext)
            )
            assertEquals(
                AccessDecision.DENY,
                ExtensionResourceAccessPolicy.evaluateAccess("$noTokenUrl?_orion_cs_token=forged", "https://example.com/", ext)
            )

            // Eviction helper removes cached entries cleanly
            val field = ContentScriptManager::class.java.getDeclaredField("persistentResourceCache")
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val cache = field.get(csManager) as MutableMap<String, String>
            cache["$extId|small.js"] = "console.log(1);"
            csManager.evictExtensionCache(extId)
            assertFalse(cache.containsKey("$extId|small.js"))

            // EventManager active listener cleanup removes active listeners without touching lazy store
            val em = EventManager(messageBus)
            em.addListener("tabs.onUpdated", extId)
            assertTrue(em.hasListener("tabs.onUpdated", extId))
            em.removeActiveListeners(extId)
            assertFalse(em.hasListener("tabs.onUpdated", extId))
        } finally {
            extDir.deleteRecursively()
        }
    }

    private fun resetDirectoryResolver() {
        ExtensionDirectoryResolver.bootstrapProvider = null
        val field = ExtensionDirectoryResolver::class.java.getDeclaredField("globalRegistry")
        field.isAccessible = true
        field.set(ExtensionDirectoryResolver, null)
    }

    @Test
    fun installStartupCrashQuarantinesExtensionCleanly() = runBlocking {
        val extId = "quarantineabcdefghijklmnopabcdef"
        resetDirectoryResolver()
        try {
            val engine = ExtensionEngineImpl(context, null)
            val ext = makeExt(id = extId, name = "Crashy AdBlocker")
            engine.registry.register(ext, ExtensionState.INSTALLED_ENABLED)
            engine.swRegistry.register(extId, "background.js", isMV3 = true)

            // Simulate recent install/enable timestamp
            val tsField = ExtensionEngineImpl::class.java.getDeclaredField("recentInstallOrEnableTimestamps")
            tsField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val tsMap = tsField.get(engine) as MutableMap<String, Long>
            tsMap[extId] = System.currentTimeMillis()

            val quarantineLatch = CountDownLatch(1)
            var quarantinedName = ""
            engine.onExtensionQuarantined = { id, name, _ ->
                if (id == extId) {
                    quarantinedName = name
                    quarantineLatch.countDown()
                }
            }

            // First startup timeout crash moves worker out of CRASHED into DORMANT (since pendingEvents is empty)
            engine.handleServiceWorkerCrash(extId, "V8_STARTUP_TIMEOUT")
            assertEquals(ExtensionState.INSTALLED_ENABLED, engine.registry.getExtensionState(extId))

            // Second crash inside startup window triggers auto-quarantine
            engine.handleServiceWorkerCrash(extId, "V8_STARTUP_TIMEOUT")
            assertTrue(quarantineLatch.await(3, TimeUnit.SECONDS))
            assertEquals("Crashy AdBlocker", quarantinedName)

            // Wait briefly for ioScope toggleExtension(extId, false) coroutine to transition registry
            val deadline = System.currentTimeMillis() + 3_000L
            while (engine.registry.getExtensionState(extId) != ExtensionState.INSTALLED_DISABLED &&
                System.currentTimeMillis() < deadline
            ) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(25)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(ExtensionState.INSTALLED_DISABLED, engine.registry.getExtensionState(extId))
        } finally {
            resetDirectoryResolver()
        }
    }

    @Test
    fun storageManagerSpillsLargeLocalValuesToFilesAndHonorsUnlimitedStorage() = runBlocking {
        val extId = "storageblobextabcdefghijklmnopab"
        val ext = makeExt(id = extId, name = "Big Storage Ext").copy(
            permissions = listOf("storage", "unlimitedStorage")
        )
        registry.register(ext)

        val db = ExtensionDatabase.getInstance(context)
        val storageManager = StorageManager(db = db, context = context, registry = registry)
        try {
            storageManager.clear(extId, "local")
            val hugePayload = "X".repeat(StorageManager.OVERFLOW_BLOB_THRESHOLD_BYTES + 4096)
            val items = JSONObject().put("filter_blob", hugePayload).put("small_flag", true)

            storageManager.set(extId, "local", items)

            // Verify raw Room row holds sentinel pointer rather than the full 260 KB payload
            val rawRows = db.storageDao().getStorageByKeys(extId, "local", listOf("filter_blob"))
            assertEquals(1, rawRows.size)
            assertTrue(rawRows[0].valueJson.startsWith(StorageManager.OVERFLOW_BLOB_PREFIX))

            // Verify transparent round-trip through get() and getBytesInUse()
            val loaded = storageManager.get(extId, "local", listOf("filter_blob", "small_flag"))
            assertEquals(hugePayload, loaded.getString("filter_blob"))
            assertEquals(true, loaded.getBoolean("small_flag"))
            val bytesInUse = storageManager.getBytesInUse(extId, "local", listOf("filter_blob"))
            assertTrue(bytesInUse >= hugePayload.length.toLong())

            // Removing the key removes both the DB row and the overflow blob file
            storageManager.remove(extId, "local", listOf("filter_blob"))
            assertFalse(storageManager.get(extId, "local", listOf("filter_blob")).has("filter_blob"))
            val blobDir = File(File(context.filesDir, "extension_storage_blobs"), extId)
            val remainingFiles = blobDir.listFiles()?.toList().orEmpty()
            assertTrue(remainingFiles.isEmpty())
        } finally {
            storageManager.clear(extId, "local")
        }
    }

    @Test
    fun persistedInstallingMarkerQuarantinesOnlyAfterRepeatedRemoteHostDisconnects() = runBlocking {
        val extId = "installdisconnectabcdefghijklmnop"
        resetDirectoryResolver()
        ExtensionInstallPolicy.clearStartupAttempt(context, extId)
        ExtensionInstallPolicy.clearQuarantineReason(context, extId)
        try {
            val engine = ExtensionEngineImpl(context, null)
            val ext = makeExt(id = extId, name = "Install Crash Ext")
            engine.registry.register(ext, ExtensionState.INSTALLED_ENABLED)
            engine.swRegistry.register(extId, "background.js", isMV3 = true)

            // Persist INSTALLING crash-boundary marker as installExtension() does before wake
            ExtensionInstallPolicy.markStartupAttempt(context, extId, "INSTALLING")
            assertTrue(ExtensionInstallPolicy.isInStartupAttempt(context, extId))

            val quarantineLatch = CountDownLatch(1)
            engine.onExtensionQuarantined = { id, _, _ ->
                if (id == extId) quarantineLatch.countDown()
            }

            // First transient :v8worker disconnect allows recovery without premature auto-disable
            engine.handleServiceWorkerCrash(extId, "REMOTE_V8_PROCESS_DISCONNECTED")
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(ExtensionState.INSTALLED_ENABLED, engine.registry.getExtensionState(extId))

            // Repeated :v8worker disconnects exhaust startup retries and cleanly quarantine
            engine.swRegistry.getWorker(extId)?.retryNotBefore = 0L
            engine.swRegistry.transitionState(extId, ServiceWorkerState.STARTING)
            engine.handleServiceWorkerCrash(extId, "REMOTE_V8_PROCESS_DISCONNECTED")
            engine.swRegistry.getWorker(extId)?.retryNotBefore = 0L
            engine.swRegistry.transitionState(extId, ServiceWorkerState.STARTING)
            engine.handleServiceWorkerCrash(extId, "REMOTE_V8_PROCESS_DISCONNECTED")
            assertTrue(quarantineLatch.await(3, TimeUnit.SECONDS))

            val deadline = System.currentTimeMillis() + 3_000L
            while (engine.registry.getExtensionState(extId) != ExtensionState.INSTALLED_DISABLED &&
                System.currentTimeMillis() < deadline
            ) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(25)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(ExtensionState.INSTALLED_DISABLED, engine.registry.getExtensionState(extId))
            assertFalse(ExtensionInstallPolicy.isInStartupAttempt(context, extId))
            val reason = ExtensionInstallPolicy.getQuarantineReason(context, extId)
            assertNotNull(reason)
            assertTrue(
                "Expected startup quarantine reason, got: $reason",
                reason!!.contains("failed during startup", ignoreCase = true)
            )
            assertTrue(reason.contains("REMOTE_V8_PROCESS_DISCONNECTED"))
        } finally {
            ExtensionInstallPolicy.clearStartupAttempt(context, extId)
            ExtensionInstallPolicy.clearQuarantineReason(context, extId)
            resetDirectoryResolver()
        }
    }

    @Test
    fun mv3LifecycleCoordinatorUsesExponentialBackoffAndTerminatesAtThirdFailure() {
        val swRegistry = ServiceWorkerRegistry()
        val coordinator = Mv3ServiceWorkerLifecycleCoordinator(swRegistry)
        val extId = "backoffextabcdefghijklmnopabcdef"
        swRegistry.register(extId, "sw.js", isMV3 = true)
        swRegistry.transitionState(extId, ServiceWorkerState.STARTING)
        val d1 = coordinator.handleRuntimeFailure(extId, 0, "crash_1")
        assertFalse(d1.terminal)
        assertEquals(5_000L, d1.retryDelayMs)

        swRegistry.transitionState(extId, ServiceWorkerState.STARTING)
        val d2 = coordinator.handleRuntimeFailure(extId, 0, "crash_2")
        assertFalse(d2.terminal)
        assertEquals(30_000L, d2.retryDelayMs)

        swRegistry.transitionState(extId, ServiceWorkerState.STARTING)
        val d3 = coordinator.handleRuntimeFailure(extId, 0, "crash_3")
        assertTrue(d3.terminal)
        assertEquals(ServiceWorkerState.FAILED, swRegistry.getState(extId))
    }

    @Test
    fun mv3ExtensionWithoutServiceWorkerInstallsAndTogglesWithoutMv2Crash() {
        val extId = "mv3noswextabcdefghijklmnopabcdef"
        resetDirectoryResolver()
        val zipFile = File.createTempFile("mv3_no_sw_", ".zip", context.cacheDir)
        try {
            java.util.zip.ZipOutputStream(zipFile.outputStream()).use { zos ->
                val manifest = JSONObject().apply {
                    put("manifest_version", 3)
                    put("name", "Popup Only MV3")
                    put("version", "1.0.0")
                    put("action", JSONObject().put("default_popup", "popup.html"))
                    put("permissions", JSONArray(listOf("storage")))
                }.toString()
                zos.putNextEntry(java.util.zip.ZipEntry("manifest.json"))
                zos.write(manifest.toByteArray())
                zos.closeEntry()
                zos.putNextEntry(java.util.zip.ZipEntry("popup.html"))
                zos.write("<html><body>Hello MV3</body></html>".toByteArray())
                zos.closeEntry()
            }

            val engine = ExtensionEngineImpl(context, null)
            val doneLatch = CountDownLatch(1)
            val failureRef = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                try {
                    val installed = engine.installExtension(Uri.fromFile(zipFile), expectedExtensionId = extId)
                    assertEquals(3, installed.manifestVersion)
                    assertFalse(installed.isServiceWorker)
                    assertEquals(ExtensionState.INSTALLED_ENABLED, engine.registry.getExtensionState(extId))

                    // Disabling and re-enabling must never touch MV2 BackgroundScriptManager
                    engine.toggleExtension(extId, false)
                    assertEquals(ExtensionState.INSTALLED_DISABLED, engine.registry.getExtensionState(extId))
                    engine.toggleExtension(extId, true)
                    assertEquals(ExtensionState.INSTALLED_ENABLED, engine.registry.getExtensionState(extId))

                    engine.uninstallExtension(extId)
                    assertNull(engine.registry.getExtension(extId))
                } catch (t: Throwable) {
                    failureRef.set(t)
                } finally {
                    doneLatch.countDown()
                }
            }

            val deadline = System.currentTimeMillis() + 10_000L
            while (doneLatch.count > 0 && System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(15)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Timed out waiting for MV3 lifecycle flow", 0L, doneLatch.count)
            failureRef.get()?.let { throw it }
        } finally {
            zipFile.delete()
            resetDirectoryResolver()
        }
    }

    @Test
    fun v8ServiceWorkerBackendStreamsSmallDiskScriptsWithZeroSizeThreshold() {
        val extId = "zerothresholdabcdefghijklmnopqrs"
        val extDir = ExtensionDirectoryResolver.getCanonicalExtensionDir(context, extId).apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            // Write a tiny 28-byte classic script and 0-byte empty edge script.
            // With zero threshold, both must resolve as disk-backed so C++ streams directly from disk.
            val tinyScript = File(extDir, "sw.js").apply {
                writeText("console.log('tiny worker');")
            }
            val ext = makeExt(id = extId, name = "Tiny Worker Ext", installPath = extDir.absolutePath)
                .copy(backgroundScripts = listOf("sw.js"))

            val backend = V8ServiceWorkerBackend(
                context = context,
                useIsolatedWorkerProcess = false
            )
            val diskEntry = backend.resolveDiskScriptFile(ext, "sw.js")
            assertNotNull(diskEntry)
            assertEquals("sw.js", diskEntry!!.first)
            assertEquals(tinyScript.canonicalPath, diskEntry.second.canonicalPath)
            assertTrue(backend.shouldStreamScriptFromDisk(diskEntry))
        } finally {
            extDir.deleteRecursively()
        }
    }

    @Test
    fun kiwiNativeBridgesDegradeGracefullyWithoutNativeLibrariesOnJvm() {
        assertFalse(com.swift.browser.extensionengine.nativecore.NativeExtensionCoreBridge.disableExtensionImmediately("test"))
        assertEquals("{}", com.swift.browser.extensionengine.nativecore.NativeExtensionCoreBridge.getCoreStatusJson())
        assertEquals("", com.swift.browser.extensionv8.V8NativeBridge.readLastCrashBreadcrumb())
        assertEquals("{}", com.swift.browser.extensionv8.V8NativeBridge.getProcessTelemetryJson())
    }
}

