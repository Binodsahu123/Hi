package com.swift.browser.extensionengine

import android.content.Context
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
class KiwiInstallerRulesTest {

    private lateinit var context: Context
    private lateinit var registry: ExtensionRegistry
    private lateinit var installer: ZipExtensionInstaller
    private val manifestParser = ManifestParser()

    private val testPublicKeyBase64: String by lazy {
        val gen = java.security.KeyPairGenerator.getInstance("RSA")
        gen.initialize(1024)
        android.util.Base64.encodeToString(gen.generateKeyPair().public.encoded, android.util.Base64.NO_WRAP)
    }

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(ExtensionEngineApi.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("swift_extension_install_policy", Context.MODE_PRIVATE).edit().clear().commit()
        registry = ExtensionRegistryImpl()
        installer = ZipExtensionInstaller(context, manifestParser = manifestParser, registry = registry)
    }

    private fun buildZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            entries.forEach { (name, data) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun policyRejectsUnsupportedPackageTypesAndMinimumChromeVersion() {
        val themeErr = ExtensionInstallPolicy.validateManifestPackageTypeAndCompat(
            JSONObject("""{"manifest_version":3,"name":"Dark Theme","version":"1.0","theme":{"colors":{}}}""")
        )
        assertTrue(themeErr is ExtensionError.ManifestError.UnsupportedExtensionType)

        val appErr = ExtensionInstallPolicy.validateManifestPackageTypeAndCompat(
            JSONObject("""{"manifest_version":2,"name":"Legacy App","version":"1.0","app":{"launch":{"local_path":"index.html"}}}""")
        )
        assertTrue(appErr is ExtensionError.ManifestError.UnsupportedExtensionType)

        val sharedModuleErr = ExtensionInstallPolicy.validateManifestPackageTypeAndCompat(
            JSONObject("""{"manifest_version":2,"name":"Shared Lib","version":"1.0","export":{"whitelist":[]}}""")
        )
        assertTrue(sharedModuleErr is ExtensionError.ManifestError.UnsupportedExtensionType)

        val importErr = ExtensionInstallPolicy.validateManifestPackageTypeAndCompat(
            JSONObject("""{"manifest_version":3,"name":"Dep Consumer","version":"1.0","import":[{"id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]}""")
        )
        assertTrue(importErr is ExtensionError.ManifestError.MissingDependency)

        val chromeOsErr = ExtensionInstallPolicy.validateManifestPackageTypeAndCompat(
            JSONObject("""{"manifest_version":3,"name":"CrOS","version":"1.0","chromeos_system_extension":{}}""")
        )
        assertTrue(chromeOsErr is ExtensionError.ManifestError.UnsupportedExtensionType)

        val naclErr = ExtensionInstallPolicy.validateManifestPackageTypeAndCompat(
            JSONObject("""{"manifest_version":2,"name":"NaCl","version":"1.0","nacl_modules":[{"path":"mod.nmf","mime_type":"application/x-nacl"}]}""")
        )
        assertTrue(naclErr is ExtensionError.ManifestError.UnsupportedExtensionType)

        val compatFail = ExtensionInstallPolicy.validateManifestPackageTypeAndCompat(
            JSONObject("""{"manifest_version":3,"name":"Future Ext","version":"1.0","minimum_chrome_version":"999.0.0.0"}""")
        )
        assertTrue(compatFail is ExtensionError.ManifestError.IncompatibleChromeVersion)

        val compatPass = ExtensionInstallPolicy.validateManifestPackageTypeAndCompat(
            JSONObject("""{"manifest_version":3,"name":"Compat Ext","version":"1.0","minimum_chrome_version":"120.0"}""")
        )
        assertNull(compatPass)
    }

    @Test
    fun policyEvaluatesBlocklistAllowlistCorruptedAndEscalation() {
        val sampleId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

        ExtensionInstallPolicy.setBlacklisted(context, sampleId, true)
        val blacklisted = ExtensionInstallPolicy.evaluatePreInstallPolicy(
            context,
            sampleId,
            ExtensionInstallPolicy.InstallSource.CHROME_WEB_STORE
        )
        assertFalse(blacklisted.allowed)
        assertEquals(ExtensionInstallPolicy.WebStoreStatus.BLACKLISTED, blacklisted.status)
        assertEquals(ExtensionInstallPolicy.WebStoreStatus.BLACKLISTED, ExtensionInstallPolicy.getWebStoreStatus(context, sampleId, null))
        ExtensionInstallPolicy.setBlacklisted(context, sampleId, false)

        ExtensionInstallPolicy.setPolicyBlocked(context, sampleId, true)
        val policyBlocked = ExtensionInstallPolicy.evaluatePreInstallPolicy(
            context,
            sampleId,
            ExtensionInstallPolicy.InstallSource.CHROME_WEB_STORE
        )
        assertFalse(policyBlocked.allowed)
        assertEquals(ExtensionInstallPolicy.WebStoreStatus.BLOCKED_BY_POLICY, policyBlocked.status)

        ExtensionInstallPolicy.setPolicyAllowed(context, sampleId, true)
        val allowlistOverride = ExtensionInstallPolicy.evaluatePreInstallPolicy(
            context,
            sampleId,
            ExtensionInstallPolicy.InstallSource.CHROME_WEB_STORE
        )
        assertTrue(allowlistOverride.allowed)
        assertEquals(ExtensionInstallPolicy.WebStoreStatus.INSTALLABLE, allowlistOverride.status)

        ExtensionInstallPolicy.markCorrupted(context, sampleId, "missing background")
        assertEquals(ExtensionInstallPolicy.WebStoreStatus.CORRUPTED, ExtensionInstallPolicy.getWebStoreStatus(context, sampleId, null))
        ExtensionInstallPolicy.clearCorrupted(context, sampleId)

        val prev = ParsedExtension(id = sampleId, name = "Ext", version = "1.0", permissions = listOf("storage"))
        val next = ParsedExtension(
            id = sampleId,
            name = "Ext",
            version = "2.0",
            permissions = listOf("storage", "webRequestBlocking", "tabs"),
            hostPermissions = listOf("https://example.com/*")
        )
        val escalated = ExtensionInstallPolicy.getNewlyAddedPrivilegedPermissions(prev, next)
        assertTrue(escalated.contains("webRequestBlocking"))
        assertTrue(escalated.contains("tabs"))
        assertTrue(escalated.contains("https://example.com/*"))
        assertFalse(escalated.contains("storage"))
    }

    @Test
    fun policyIdentifiesOsJunkAndReservedFilenames() {
        assertTrue(ExtensionInstallPolicy.isJunkOrMetadataArtifact("__MACOSX/foo/._manifest.json"))
        assertTrue(ExtensionInstallPolicy.isJunkOrMetadataArtifact("folder/.DS_Store"))
        assertTrue(ExtensionInstallPolicy.isJunkOrMetadataArtifact("Thumbs.db"))
        assertTrue(ExtensionInstallPolicy.isJunkOrMetadataArtifact("desktop.ini"))
        assertFalse(ExtensionInstallPolicy.isJunkOrMetadataArtifact("manifest.json"))

        assertTrue(ExtensionInstallPolicy.isReservedOsFilename("CON"))
        assertTrue(ExtensionInstallPolicy.isReservedOsFilename("CON.js"))
        assertTrue(ExtensionInstallPolicy.isReservedOsFilename("aux.json"))
        assertTrue(ExtensionInstallPolicy.isReservedOsFilename("nul"))
        assertTrue(ExtensionInstallPolicy.isReservedOsFilename("com1.txt"))
        assertTrue(ExtensionInstallPolicy.isReservedOsFilename("LPT9"))
        assertFalse(ExtensionInstallPolicy.isReservedOsFilename("content.js"))
    }

    @Test
    fun manifestParserAndLocaleStripUtf8BomAndEnforceStrictRules() {
        val bomManifest = "\uFEFF" + """
            {
                "manifest_version": 3,
                "name": "__MSG_extName__",
                "default_locale": "en",
                "version": "1.2.3",
                "key": "$testPublicKeyBase64"
            }
        """.trimIndent()
        val parsed = manifestParser.parse(bomManifest, sourceSeed = "fallback")
        assertEquals("1.2.3", parsed.version)
        assertEquals("en", parsed.defaultLocale)
        assertEquals(ExtensionIdGenerator.generateFromPublicKey(testPublicKeyBase64).id, parsed.id)

        val tempDir = File(context.cacheDir, "bom_locale_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val enDir = File(tempDir, "_locales/en").apply { mkdirs() }
            File(enDir, "messages.json").writeText("\uFEFF" + """{"extName":{"message":"Kiwi Test"}}""", Charsets.UTF_8)
            val resolved = ExtensionLocaleResolver.resolveManifestString(tempDir, "__MSG_extName__", "en")
            assertEquals("Kiwi Test", resolved)
        } finally {
            tempDir.deleteRecursively()
        }

        // Invalid key must throw InvalidFieldValue
        try {
            manifestParser.parse("""{"manifest_version":3,"name":"Bad Key","version":"1.0","key":"not_a_valid_key"}""", "fallback")
            fail("Expected invalid manifest key to fail")
        } catch (expected: ExtensionError.ManifestError.InvalidFieldValue) {
            assertEquals("key", expected.fieldName)
        }

        // Duplicate JSON keys must fail
        try {
            manifestParser.parse("""{"manifest_version":3,"name":"A","name":"B","version":"1.0"}""", "fallback")
            fail("Expected duplicate JSON key failure")
        } catch (_: ExtensionError.ManifestError) {
        }

        // Conflicting MV3 action + browser_action must fail
        try {
            manifestParser.parse(
                """{"manifest_version":3,"name":"DualAction","version":"1.0","action":{},"browser_action":{}}""",
                "fallback"
            )
            fail("Expected multiple action keys failure")
        } catch (_: ExtensionError.ManifestError) {
        }

        // __MSG_ without default_locale must fail
        try {
            manifestParser.parse("""{"manifest_version":3,"name":"__MSG_missing__","version":"1.0"}""", "fallback")
            fail("Expected missing default_locale failure")
        } catch (_: ExtensionError.ManifestError.LocaleError) {
        }

        // Predefined @@extension_id does NOT require default_locale
        val predefined = manifestParser.parse("""{"manifest_version":3,"name":"Predef __MSG_@@extension_id__","version":"1.0"}""", "fallback")
        assertEquals("Predef __MSG_@@extension_id__", predefined.name)

        // MV3 insecure remote http:// CSP rejected, localhost permitted
        try {
            manifestParser.parse(
                """{"manifest_version":3,"name":"BadCSP","version":"1.0","content_security_policy":{"extension_pages":"script-src 'self' http://evil.example; object-src 'self'"}}""",
                "fallback"
            )
            fail("Expected insecure http CSP failure")
        } catch (_: ExtensionError.ManifestError.SecurityPolicyViolation) {
        }

        val localhostCsp = manifestParser.parse(
            """{"manifest_version":3,"name":"LocalDevCSP","version":"1.0","content_security_policy":{"extension_pages":"script-src 'self' http://localhost:8080; object-src 'self'"}}""",
            "fallback"
        )
        assertTrue(localhostCsp.contentSecurityPolicy.extensionPages.contains("http://localhost:8080"))
    }

    @Test
    fun unpackerBlocksUnsignedMetadataButAllowsCrx3VerifiedContentsAndSkipsOsJunk() {
        val manifestBytes = """
            {
                "manifest_version": 3,
                "name": "Junk Filter Ext",
                "version": "1.0.0",
                "key": "$testPublicKeyBase64"
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        // Unsigned ZIP with OS junk must install cleanly and omit junk files
        val cleanWithJunkZip = buildZipBytes(
            mapOf(
                "manifest.json" to manifestBytes,
                "__MACOSX/._manifest.json" to "junk".toByteArray(),
                ".DS_Store" to "junk".toByteArray(),
                "assets/Thumbs.db" to "junk".toByteArray()
            )
        )
        val parsed = installer.installFromBytes(cleanWithJunkZip, sourceName = "junk_test.zip")
        assertFalse(File(parsed.installPath, "__MACOSX").exists())
        assertFalse(File(parsed.installPath, ".DS_Store").exists())
        assertFalse(File(parsed.installPath, "assets/Thumbs.db").exists())

        // Unsigned ZIP with _metadata/verified_contents.json MUST fail
        val badUnsignedMetadataZip = buildZipBytes(
            mapOf(
                "manifest.json" to manifestBytes,
                "_metadata/verified_contents.json" to "{}".toByteArray()
            )
        )
        try {
            installer.installFromBytes(badUnsignedMetadataZip, sourceName = "unsigned_metadata.zip")
            fail("Unsigned ZIP containing _metadata/ must be rejected")
        } catch (expected: ExtensionError.InstallerError.InstallationRejected) {
            assertTrue(expected.message.contains("_metadata"))
        }

        // CRX3 / unpacker with allowVerifiedContents = true allows _metadata/ directory,
        // _metadata/verified_contents.json, and _metadata/computed_hashes.json (as shipped by Chrome Web Store)
        val tempZipFile = File.createTempFile("crx_vc_", ".zip", context.cacheDir)
        val staging = File(context.cacheDir, "vc_stage_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            ZipOutputStream(FileOutputStream(tempZipFile)).use { zos ->
                zos.putNextEntry(ZipEntry("_metadata/"))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write(manifestBytes)
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("_metadata/verified_contents.json"))
                zos.write("""{"item_id":"test"}""".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("_metadata/computed_hashes.json"))
                zos.write("""{"version":2}""".toByteArray())
                zos.closeEntry()
            }
            val count = KiwiExtensionUnpacker.extractArchiveFast(
                context = context,
                archiveFile = tempZipFile,
                stagingDir = staging,
                zipOffset = 0L,
                maxEntryCount = 1000,
                maxSingleEntryBytes = 1024L * 1024L,
                maxTotalUncompressedBytes = 10L * 1024L * 1024L,
                allowVerifiedContents = true
            )
            assertTrue(count >= 3)
            assertTrue(File(staging, "_metadata/verified_contents.json").exists())
            assertTrue(File(staging, "_metadata/computed_hashes.json").exists())
        } finally {
            tempZipFile.delete()
            staging.deleteRecursively()
        }

        // Arbitrary unexpected file under _metadata/ must STILL be rejected even in CRX3
        val badCrxMetaFile = File.createTempFile("crx_bad_meta_", ".zip", context.cacheDir)
        val badStaging = File(context.cacheDir, "vc_bad_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            FileOutputStream(badCrxMetaFile).use {
                it.write(
                    buildZipBytes(
                        mapOf(
                            "manifest.json" to manifestBytes,
                            "_metadata/evil.js" to "alert(1)".toByteArray()
                        )
                    )
                )
            }
            try {
                KiwiExtensionUnpacker.extractArchiveFast(
                    context = context,
                    archiveFile = badCrxMetaFile,
                    stagingDir = badStaging,
                    zipOffset = 0L,
                    maxEntryCount = 1000,
                    maxSingleEntryBytes = 1024L * 1024L,
                    maxTotalUncompressedBytes = 10L * 1024L * 1024L,
                    allowVerifiedContents = true
                )
                fail("Unexpected _metadata/evil.js must be rejected")
            } catch (expected: ExtensionError.InstallerError.InstallationRejected) {
                assertTrue(expected.message.contains("_metadata"))
            }
        } finally {
            badCrxMetaFile.delete()
            badStaging.deleteRecursively()
        }

        // Windows reserved filename inside archive must fail
        val reservedZip = buildZipBytes(
            mapOf(
                "manifest.json" to manifestBytes,
                "scripts/CON.js" to "console.log(1);".toByteArray()
            )
        )
        try {
            installer.installFromBytes(reservedZip, sourceName = "reserved.zip")
            fail("Reserved filename CON.js must be rejected")
        } catch (_: ExtensionError.SecurityError.PathTraversalDetected) {
        }
    }

    @Test
    fun installerRejectsDowngradeSameVersionAndMissingDnrResource() {
        val manifestV2 = """
            {
                "manifest_version": 3,
                "name": "Upgrade Rules Ext",
                "version": "2.0.0",
                "key": "$testPublicKeyBase64"
            }
        """.trimIndent()
        val expectedId = ExtensionIdGenerator.generateFromPublicKey(testPublicKeyBase64).id

        val pkgV2 = buildZipBytes(mapOf("manifest.json" to manifestV2.toByteArray()))
        val installedV2 = installer.installFromBytes(pkgV2, sourceName = "v2.zip")
        assertEquals(expectedId, installedV2.id)

        // Same version when NOT corrupted must fail
        try {
            installer.installFromBytes(
                pkgV2,
                sourceName = "v2_dup.zip",
                expectedExistingVersion = "2.0.0",
                expectedExtensionId = expectedId
            )
            fail("Expected same-version reinstall to fail when extension is not corrupted")
        } catch (_: ExtensionError.InstallerError.InstallationRejected) {
        }

        // Downgrade must fail
        val pkgV1 = buildZipBytes(
            mapOf(
                "manifest.json" to manifestV2.replace("2.0.0", "1.0.0").toByteArray()
            )
        )
        try {
            installer.installFromBytes(
                pkgV1,
                sourceName = "v1_downgrade.zip",
                expectedExistingVersion = "2.0.0",
                expectedExtensionId = expectedId
            )
            fail("Expected downgrade to fail")
        } catch (_: ExtensionError.InstallerError.InstallationRejected) {
        }

        // Marked corrupted allows same-version repair and clears flag after finalize
        ExtensionInstallPolicy.markCorrupted(context, expectedId, "corrupt state")
        val repaired = installer.installFromBytes(
            pkgV2,
            sourceName = "v2_repair.zip",
            expectedExistingVersion = "2.0.0",
            expectedExtensionId = expectedId
        )
        installer.finalizeCommittedInstall(repaired.id, repaired.version)
        assertFalse(ExtensionInstallPolicy.isCorrupted(context, expectedId))

        // Missing DNR ruleset resource must fail
        val dnrManifest = """
            {
                "manifest_version": 3,
                "name": "Missing DNR Ext",
                "version": "1.0.0",
                "permissions": ["declarativeNetRequest"],
                "declarative_net_request": {
                    "rule_resources": [{"id": "ruleset_1", "enabled": true, "path": "rules/missing.json"}]
                }
            }
        """.trimIndent()
        try {
            installer.installFromBytes(buildZipBytes(mapOf("manifest.json" to dnrManifest.toByteArray())), sourceName = "bad_dnr.zip")
            fail("Expected missing DNR ruleset resource failure")
        } catch (expected: ExtensionError.InstallerError.InstallationRejected) {
            assertTrue(expected.message.contains("declarative_net_request.rule_resources"))
        }
    }

    @Test
    fun crxPromptValidatesSecurityAndDeveloperModePersistence() {
        val api = ExtensionEngineApi.getInstance(context)
        api.setDeveloperModeEnabled(true)
        assertTrue(api.uiState.value.isDeveloperModeEnabled)
        assertTrue(
            context.getSharedPreferences(ExtensionEngineApi.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(ExtensionEngineApi.PREF_DEVELOPER_MODE, false)
        )

        api.setDeveloperModeEnabled(false)
        assertFalse(api.uiState.value.isDeveloperModeEnabled)

        // Insecure http CRX URL must surface ERROR prompt instead of silently succeeding
        api.promptCrxUrlInstall("http://untrusted.example.com/plugin.crx", "Bad Plugin")
        val blockedState = api.uiState.value
        assertTrue(blockedState.showWebStoreInstallDialog)
        assertEquals("ERROR", blockedState.webStoreInstallPrompt?.status)
        assertNotNull(blockedState.errorMessage)
        assertTrue(blockedState.webStoreInstallPrompt?.isOffStore == true)

        // HTTPS off-store CRX URL opens READY prompt awaiting confirmation
        api.promptCrxUrlInstall("https://extensions.example.com/release.crx", "Good Plugin")
        val readyState = api.uiState.value
        assertTrue(readyState.showWebStoreInstallDialog)
        assertEquals("READY", readyState.webStoreInstallPrompt?.status)
        assertEquals("https://extensions.example.com/release.crx", readyState.webStoreInstallPrompt?.sourceUrl)
        assertTrue(readyState.webStoreInstallPrompt?.isOffStore == true)
        api.cancelWebStoreInstall()
    }
}
