package com.swift.browser.extensionengine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.swift.browser.extensionengine.origin.ExtensionUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
class Mv3EndToEndFixesTest {

    @Test
    fun localeResolverExpandsFullAndEmbeddedPlaceholdersWithDefaultLocale() {
        val extDir = Files.createTempDirectory("mv3-locale-test").toFile()
        try {
            val frDir = File(extDir, "_locales/fr").apply { mkdirs() }
            File(frDir, "messages.json").writeText(
                """
                {
                  "appName": { "message": "Lecteur Sombre" },
                  "appDesc": { "message": "Mode sombre universel" }
                }
                """.trimIndent()
            )

            val resolvedName = ExtensionLocaleResolver.resolveManifestString(
                extensionDir = extDir,
                rawValue = "__MSG_appName__",
                defaultLocale = "fr",
                locale = Locale("ja", "JP")
            )
            assertEquals("Lecteur Sombre", resolvedName)

            val embedded = ExtensionLocaleResolver.resolveManifestString(
                extensionDir = extDir,
                rawValue = "__MSG_appname__ Pro",
                defaultLocale = "fr",
                locale = Locale("ja", "JP")
            )
            assertEquals("Lecteur Sombre Pro", embedded)

            val json = ExtensionLocaleResolver.loadMessagesJson(extDir, defaultLocale = "fr", locale = Locale("ja", "JP"))
            assertTrue(json.contains("Lecteur Sombre"))
        } finally {
            extDir.deleteRecursively()
        }
    }

    @Test
    fun offscreenAdapterResolvesSyntheticHttpsOriginAndRejectsUnsafeUrls() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val registry = ExtensionRegistryImpl()
        val permissionManager = PermissionManager(context, ExtensionPermissionAdapter(context))
        val adapter = ExtensionOffscreenAdapter(context, permissionManager, registry)
        val extId = "abcdefghijklmnopqrstuvwxyzabcdef"

        val (logicalRel, physicalRel) = adapter.resolveDocumentUrls(extId, "offscreen/audio.html")
        assertEquals("chrome-extension://$extId/offscreen/audio.html", logicalRel)
        assertEquals("https://$extId.extension.orion.invalid/offscreen/audio.html", physicalRel)

        val (logicalFull, physicalFull) = adapter.resolveDocumentUrls(extId, "chrome-extension://$extId/offscreen.html")
        assertEquals("chrome-extension://$extId/offscreen.html", logicalFull)
        assertEquals("https://$extId.extension.orion.invalid/offscreen.html", physicalFull)

        val unsafeUrls = listOf(
            "https://evil.example/page.html",
            "http://example.com/page.html",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "../manifest.json",
            "chrome-extension://aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/offscreen.html"
        )
        for (badUrl in unsafeUrls) {
            try {
                adapter.resolveDocumentUrls(extId, badUrl)
                fail("Expected rejection for unsafe offscreen URL: $badUrl")
            } catch (_: IllegalArgumentException) {
                // Expected
            } catch (_: SecurityException) {
                // Expected
            }
        }
    }

    @Test
    fun extensionUrlNormalizesLeadingSlashesWithoutDoubling() {
        val extId = "abcdefghijklmnopqrstuvwxyzabcdef"
        val parsedChrome = ExtensionUrl.parseExtensionUrl("chrome-extension://$extId/popup/index.html")
        assertNotNull(parsedChrome)
        assertEquals(extId, parsedChrome?.extensionId)
        assertEquals("popup/index.html", parsedChrome?.resourcePath)

        val physical = ExtensionUrl.toWebViewUrl(extId, "/popup/index.html")
        assertEquals("https://$extId.extension.orion.invalid/popup/index.html", physical)

        val parsedPhysical = ExtensionUrl.parseExtensionUrl(physical)
        assertNotNull(parsedPhysical)
        assertEquals(extId, parsedPhysical?.extensionId)
        assertEquals("popup/index.html", parsedPhysical?.resourcePath)
    }

    @Test
    fun realApiSurfaceIncludesModernMv3Adapters() {
        val expected = listOf("offscreen", "i18n", "scripting", "declarativeNetRequest", "userScripts", "power", "debugger")
        expected.forEach { ns ->
            assertTrue("Expected $ns in ExtensionRealApiSurface.namespaces", ns in ExtensionRealApiSurface.namespaces)
        }
    }

    @Test
    fun permissionEngineBlockOverrideAndSessionAllowOnceEnforcedAcrossAdapters() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val registry = ExtensionRegistryImpl()
        val adapter = ExtensionPermissionAdapter(context)
        val permissionManager = PermissionManager(context, adapter)
        permissionManager.setRegistry(registry)

        val extId = "cjpalhdlnbpafiamejdnhcphjbkeiame"
        val ext = ParsedExtension(
            id = extId,
            name = "Test Security Extension",
            version = "1.0.0",
            description = "Tests permission engine overrides",
            manifestVersion = 3,
            isEnabled = true,
            permissions = listOf("history", "downloads", "bookmarks", "cookies", "tabs"),
            hostPermissions = listOf("https://*.example.com/*")
        )
        registry.register(ext)
        adapter.onExtensionRegistered(ext)

        // Initially granted from manifest
        assertTrue(permissionManager.hasApiPermission(extId, ext.permissions, "history"))
        assertTrue(permissionManager.hasApiPermission(extId, ext.permissions, "downloads"))
        assertTrue(permissionManager.hasHostPermission(extId, ext.hostPermissions, ext.permissions, "https://sub.example.com/page"))

        // User explicitly blocks 'history' and 'https://*.example.com/*' in PermissionEngine
        adapter.setPermissionDecision(extId, "history", "BLOCK")
        adapter.setHostDecision(extId, "https://*.example.com/*", "BLOCK")

        org.junit.Assert.assertFalse(
            "Explicit BLOCK in PermissionEngine must override manifest history grant",
            permissionManager.hasApiPermission(extId, ext.permissions, "history")
        )
        org.junit.Assert.assertFalse(
            "Explicit BLOCK in PermissionEngine must override manifest host grant",
            permissionManager.hasHostPermission(extId, ext.hostPermissions, ext.permissions, "https://sub.example.com/page")
        )

        // User grants ALLOW_ONCE for session
        adapter.setPermissionDecision(extId, "history", "ALLOW_ONCE")
        adapter.setHostDecision(extId, "https://*.example.com/*", "ALLOW_ONCE")
        assertTrue(permissionManager.hasApiPermission(extId, ext.permissions, "history"))
        assertTrue(permissionManager.hasHostPermission(extId, ext.hostPermissions, ext.permissions, "https://sub.example.com/page"))
    }

    @Test
    fun kiwiWebStoreCrxUrlExtractionAndDirectCrxDetection() {
        val ublockId = "cjpalhdlnbpafiamejdnhcphjbkeiame"
        assertEquals(
            ublockId,
            ExtensionWebStoreManager.extractExtensionId("https://chromewebstore.google.com/detail/ublock-origin/$ublockId")
        )
        assertEquals(
            ublockId,
            ExtensionWebStoreManager.extractExtensionId("https://microsoftedge.microsoft.com/addons/detail/ublock-origin/$ublockId")
        )
        assertEquals(
            ublockId,
            ExtensionWebStoreManager.extractExtensionId(
                "https://clients2.google.com/service/update2/crx?response=redirect&acceptformat=crx2,crx3&x=id%3D${ublockId}%26uc"
            )
        )
        assertTrue(
            ExtensionWebStoreManager.isDirectCrxDownloadUrl(
                url = "https://cdn.example.com/extensions/darkreader.crx",
                mimeType = "application/octet-stream"
            )
        )
        assertTrue(
            ExtensionWebStoreManager.isDirectCrxDownloadUrl(
                url = "https://clients2.google.com/service/update2/crx?x=id%3D$ublockId",
                mimeType = "application/x-chrome-extension"
            )
        )
    }
}
