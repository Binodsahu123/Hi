package com.swift.browser.extensionengine

import android.content.Context
import android.net.Uri
import java.io.File

class ExtensionLoader(
    private val context: Context,
    private val manifestParser: ManifestParser,
    private val database: ExtensionDatabase,
    private val registryProvider: (() -> ExtensionRegistry)? = null
) {

    private val extensionDao = database.extensionDao()
    private val zipInstaller by lazy {
        ZipExtensionInstaller(context, manifestParser, registryProvider?.invoke())
    }

    /**
     * Unpacks, extracts, parses, stages and indexes a ZIP or CRX extension archive.
     */
    suspend fun loadAndInstallFromZip(
        uri: Uri,
        expectedExtensionId: String? = null,
        expectedExistingVersion: String? = null
    ): ParsedExtension {
        // Package staging/commit belongs to ZipExtensionInstaller.  Persistence and activation
        // belong exclusively to ExtensionEngineImpl so registry + Room state cannot diverge
        // halfway through installation.
        return zipInstaller.installFromUri(uri, expectedExtensionId, expectedExistingVersion)
    }


    fun finalizeCommittedInstall(extensionId: String, version: String) {
        zipInstaller.finalizeCommittedInstall(extensionId, version)
    }

    fun recoverPendingInstallTransactions(dbVersions: Map<String, String>) {
        zipInstaller.recoverPendingTransactions(dbVersions)
    }

    /**
     * Loads an extension record from the local database.
     */
    suspend fun loadFromDatabase(entity: ExtensionEntity): ParsedExtension {
        val parsed = manifestParser.parse(entity.manifestJson)
        val extDir = entity.installPath.takeIf { it.isNotBlank() }?.let(::File)
        val canResolveLocale = extDir != null && extDir.exists() && extDir.isDirectory
        val resolvedName = if (canResolveLocale) {
            ExtensionLocaleResolver.resolveManifestString(extDir!!, entity.name, parsed.defaultLocale)
        } else entity.name
        val resolvedShortName = if (canResolveLocale) {
            ExtensionLocaleResolver.resolveManifestString(extDir!!, entity.shortName, parsed.defaultLocale)
        } else entity.shortName
        val resolvedDescription = if (canResolveLocale) {
            ExtensionLocaleResolver.resolveManifestString(extDir!!, entity.description, parsed.defaultLocale)
        } else entity.description
        val resolvedActionSpec = parsed.actionSpec.let { spec ->
            val rawTitle = spec.defaultTitle
            if (canResolveLocale && !rawTitle.isNullOrBlank()) {
                spec.copy(
                    defaultTitle = ExtensionLocaleResolver.resolveManifestString(extDir!!, rawTitle, parsed.defaultLocale)
                )
            } else {
                spec
            }
        }

        return parsed.copy(
            id = entity.extensionId,
            name = resolvedName,
            shortName = resolvedShortName,
            version = entity.version,
            description = resolvedDescription,
            actionSpec = resolvedActionSpec,
            iconPath = entity.iconPath,
            installPath = entity.installPath,
            popupPath = entity.popupPath,
            manifestPath = entity.manifestPath,
            backgroundPath = entity.backgroundPath,
            isEnabled = entity.enabledState
        )
    }
}
