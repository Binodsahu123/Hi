package com.swift.browser.extensionengine

import android.content.Context
import java.io.File

/**
 * Single source of truth for extension package paths.
 *
 * An extension's immutable ID is its filesystem identity.  Display names are metadata only;
 * they must never influence where an extension is installed or resolved.  This prevents
 * duplicate folders caused by renamed/localized extensions and eliminates name/ID split-brain.
 */
object ExtensionDirectoryResolver {

    fun getExtensionsRootDir(context: Context): File {
        val dir = File(context.filesDir, "extensions")
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IllegalStateException("Unable to create extension storage root: ${dir.absolutePath}")
        }
        return dir
    }

    fun getExtensionArchivesDir(context: Context): File {
        val dir = File(context.filesDir, "extensions_archives")
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IllegalStateException("Unable to create extension archives root: ${dir.absolutePath}")
        }
        return dir
    }

    /**
     * Kiwi Browser / Chromium Android profile extension directory root:
     * `<filesDir>/app_chrome/Default/Extensions`
     */
    fun getKiwiProfileExtensionsRootDir(context: Context): File {
        val dir = File(context.filesDir, "app_chrome/Default/Extensions")
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IllegalStateException("Unable to create Kiwi profile extensions root: ${dir.absolutePath}")
        }
        return dir
    }

    /**
     * Returns the Kiwi Browser versioned unpacked directory:
     * `<filesDir>/app_chrome/Default/Extensions/<extension-id>/<version>_0`
     */
    fun getKiwiVersionedExtensionDir(context: Context, id: String, version: String): File {
        val cleanId = id.trim()
        require(cleanId.isNotBlank() && !cleanId.contains('/') && !cleanId.contains('\\') && cleanId != "." && cleanId != "..") {
            "Invalid extension ID: $id"
        }
        val cleanVersion = version.trim().ifBlank { "1.0.0" }
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val extRoot = File(getKiwiProfileExtensionsRootDir(context), cleanId)
        val versionDir = File(extRoot, "${cleanVersion}_0")
        if (!versionDir.exists() && !versionDir.mkdirs() && !versionDir.isDirectory) {
            throw IllegalStateException("Unable to create Kiwi versioned directory: ${versionDir.absolutePath}")
        }
        return versionDir
    }

    /**
     * Synchronizes the canonical `<filesDir>/extensions/<id>` package with Kiwi Browser's
     * `<filesDir>/app_chrome/Default/Extensions/<id>/<version>_0` profile structure and
     * builds the O(1) in-memory resource & `_metadata/` index.
     */
    fun syncKiwiProfileLayout(
        context: Context,
        id: String,
        version: String,
        canonicalDir: File,
        parsed: ParsedExtension? = null
    ): File? {
        return try {
            KiwiExtensionUnpacker.buildMetadataAndIndex(
                extensionId = id,
                version = version,
                extensionDir = canonicalDir,
                parsed = parsed
            )
            val kiwiExtRoot = File(getKiwiProfileExtensionsRootDir(context), id.trim())
            if (kiwiExtRoot.exists()) {
                // Remove older version_0 folders so only the active version_0 remains
                kiwiExtRoot.listFiles()?.forEach { child ->
                    if (child.name != "${version.trim()}_0") {
                        runCatching { child.deleteRecursively() }
                    }
                }
            }
            val versionDir = getKiwiVersionedExtensionDir(context, id, version)
            val metaTarget = File(versionDir, "_metadata")
            val linkFile = File(metaTarget, "kiwi_install_link.json")
            val existingLinkMatches = runCatching {
                if (!linkFile.isFile) false
                else {
                    val obj = org.json.JSONObject(linkFile.readText())
                    obj.optString("version") == version &&
                        obj.optString("canonical_install_path") == canonicalDir.absolutePath &&
                        File(versionDir, "manifest.json").isFile
                }
            }.getOrDefault(false)

            if (!existingLinkMatches) {
                val canonicalManifest = File(canonicalDir, "manifest.json")
                if (canonicalManifest.isFile) {
                    canonicalManifest.copyTo(File(versionDir, "manifest.json"), overwrite = true)
                }
                val metaSource = File(canonicalDir, "_metadata")
                if (!metaTarget.exists()) metaTarget.mkdirs()
                if (metaSource.isDirectory) {
                    metaSource.listFiles()?.forEach { f ->
                        if (f.isFile) {
                            runCatching { f.copyTo(File(metaTarget, f.name), overwrite = true) }
                        }
                    }
                }
                val linkInfo = org.json.JSONObject().apply {
                    put("extension_id", id)
                    put("version", version)
                    put("canonical_install_path", canonicalDir.absolutePath)
                    put("kiwi_versioned_path", versionDir.absolutePath)
                    put("crx_archive_path", File(getExtensionArchivesDir(context), "${id.trim().lowercase()}.crx").absolutePath)
                    put("synced_at", System.currentTimeMillis())
                }
                linkFile.writeText(linkInfo.toString())
            }
            versionDir
        } catch (_: Throwable) {
            null
        }
    }

    fun saveExtensionCrxArchive(
        context: Context,
        id: String,
        sourceFile: File,
        moveIfPossible: Boolean = false
    ): File? {
        return try {
            val cleanId = id.trim().lowercase()
            if (cleanId.isBlank() || cleanId.contains('/') || cleanId.contains('\\')) return null
            val archivesDir = getExtensionArchivesDir(context)
            val destFile = File(archivesDir, "${cleanId}.crx")
            if (moveIfPossible) {
                if (destFile.exists()) destFile.delete()
                if (sourceFile.renameTo(destFile)) {
                    return destFile
                }
            }
            sourceFile.copyTo(destFile, overwrite = true)
            destFile
        } catch (_: Throwable) {
            null
        }
    }

    private fun getLegacyExternalRootDir(context: Context): File? {
        val extFilesDir = try { context.getExternalFilesDir(null) } catch (_: Throwable) { null }
        val parent = extFilesDir?.parentFile ?: return null
        return File(parent, "extensions")
    }


    private fun validateCanonicalId(context: Context, id: String): Pair<File, File> {
        val cleanId = id.trim()
        require(cleanId.isNotBlank()) { "Extension ID must not be blank" }
        require(!cleanId.contains('/') && !cleanId.contains('\\') && cleanId != "." && cleanId != "..") {
            "Invalid extension ID/path segment: $id"
        }
        val rootDir = getExtensionsRootDir(context)
        val dir = File(rootDir, cleanId)
        val canonicalRoot = rootDir.canonicalFile
        val canonicalDir = dir.canonicalFile
        require(canonicalDir.path.startsWith(canonicalRoot.path + File.separator)) {
            "Extension path escapes storage root: $id"
        }
        return rootDir to dir
    }

    /** Returns the canonical ID directory without creating it. */
    fun getCanonicalExtensionDir(context: Context, id: String): File {
        return validateCanonicalId(context, id).second
    }

    /**
     * Returns the canonical directory: <extensions-root>/<extension-id>.
     * The optional name parameter is retained for source compatibility and is intentionally
     * ignored. New code must always address an extension by ID.
     */
    fun getExtensionDir(context: Context, id: String, name: String? = null): File {
        val dir = validateCanonicalId(context, id).second
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IllegalStateException("Unable to create extension directory: ${dir.absolutePath}")
        }
        return dir
    }

    /** Delete only the canonical ID directory and verify containment before removing it. */
    fun deleteExtensionDir(context: Context, id: String): Boolean {
        KiwiExtensionUnpacker.invalidateIndex(id.trim())
        runCatching {
            val archiveFile = File(getExtensionArchivesDir(context), "${id.trim().lowercase()}.crx")
            if (archiveFile.exists()) archiveFile.delete()
        }
        runCatching {
            val kiwiDir = File(getKiwiProfileExtensionsRootDir(context), id.trim())
            if (kiwiDir.exists()) kiwiDir.deleteRecursively()
        }
        val dir = getExtensionDir(context, id)
        if (!dir.exists()) return true
        val root = getExtensionsRootDir(context).canonicalFile
        val canonicalDir = dir.canonicalFile
        if (canonicalDir.parentFile?.canonicalPath != root.canonicalPath) {
            throw SecurityException("Refusing to delete non-canonical extension directory: ${dir.absolutePath}")
        }
        return dir.deleteRecursively()
    }

    /**
     * Migrates a DB-tracked legacy install directory (internal or prior external storage) to the
     * canonical ID directory inside app-private internal storage.
     */
    fun migrateLegacyInstallPath(context: Context, extensionId: String, recordedInstallPath: String): File? {
        val root = getExtensionsRootDir(context).canonicalFile
        val legacyExternalRoot = getLegacyExternalRootDir(context)?.canonicalFile
        val canonicalDir = File(root, extensionId).canonicalFile
        val source = File(recordedInstallPath)
        if (!source.exists() || !source.isDirectory) return null
        val canonicalSource = source.canonicalFile
        if (canonicalSource.path == canonicalDir.path) return canonicalDir
        val sourceParentPath = canonicalSource.parentFile?.canonicalPath
        val allowedParent = sourceParentPath == root.path ||
            (legacyExternalRoot != null && sourceParentPath == legacyExternalRoot.path)
        if (!allowedParent) {
            throw SecurityException("Legacy extension path is outside extension root: $recordedInstallPath")
        }
        if (canonicalDir.exists()) {
            val canonicalManifest = File(canonicalDir, "manifest.json")
            if (canonicalManifest.isFile) {
                runCatching { source.deleteRecursively() }
                return canonicalDir
            }
            runCatching { canonicalDir.deleteRecursively() }
        }
        if (!source.renameTo(canonicalDir)) {
            source.copyRecursively(canonicalDir, overwrite = true)
            runCatching { source.deleteRecursively() }
        }
        return canonicalDir
    }

    fun findFileCaseInsensitive(rootDir: File, relativePath: String): File? {
        val cleanPath = try {
            PathSanitizer.sanitizeRelativePath(relativePath)
        } catch (_: Exception) {
            return null
        }

        // Fast-path 1: O(1) in-memory Kiwi package index
        val indexed = KiwiExtensionUnpacker.findIndexedFile(rootDir, cleanPath)
        if (indexed != null) {
            try {
                if (PathSanitizer.verifyCanonicalContainment(rootDir, indexed)) {
                    return indexed
                }
            } catch (_: Exception) {}
        }

        // Fast-path 2: direct exact match
        val directFile = File(rootDir, cleanPath)
        try {
            if (directFile.exists() && directFile.isFile && PathSanitizer.verifyCanonicalContainment(rootDir, directFile)) {
                return directFile
            }
        } catch (_: Exception) {}

        val segments = cleanPath.split('/', '\\').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null

        var currentDir = rootDir
        for (i in segments.indices) {
            val segment = segments[i]
            val children = currentDir.listFiles() ?: return null
            var foundChild: File? = null
            for (child in children) {
                if (child.name == segment) {
                    foundChild = child
                    break
                }
            }
            if (foundChild == null) {
                foundChild = children.firstOrNull { it.name.equals(segment, ignoreCase = true) }
            }
            if (foundChild == null) return null
            if (i == segments.size - 1) {
                if (!foundChild.isFile) return null
                return if (PathSanitizer.verifyCanonicalContainment(rootDir, foundChild)) foundChild else null
            }
            currentDir = foundChild
        }
        return null
    }

    var bootstrapProvider: ((String) -> String)? = null

    private lateinit var globalRegistry: ExtensionRegistry
    private var globalPermissionManager: PermissionManager? = null

    /** Called exactly once by the owning ExtensionEngineImpl. */
    fun configure(
        registry: ExtensionRegistry,
        permissionManager: PermissionManager
    ) {
        if (::globalRegistry.isInitialized && globalRegistry !== registry) {
            throw IllegalStateException("ExtensionDirectoryResolver is already bound to another registry")
        }
        globalRegistry = registry
        globalPermissionManager = permissionManager
    }

    fun handleExtensionRequest(
        context: Context,
        urlStr: String,
        isPrivate: Boolean = false
    ): android.webkit.WebResourceResponse? {
        check(::globalRegistry.isInitialized) { "ExtensionDirectoryResolver is not configured with the canonical ExtensionRegistry" }
        val server = com.swift.browser.extensionengine.resources.ExtensionResourceServer(
            context,
            globalRegistry,
            globalPermissionManager
        )
        return server.handleUrlRequest(urlStr, isPrivate = isPrivate)
    }
}
