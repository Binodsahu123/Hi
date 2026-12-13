package com.swift.browser.extensionengine

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Kiwi Browser / Chromium-inspired high-speed CRX2, CRX3, and ZIP unpacker (`sandboxed_unpacker.cc`),
 * `_metadata/` generator (`computed_hashes.json` & `kiwi_runtime_index.json`), and O(1) in-memory
 * file resolver for Android WebView extension execution.
 */
object KiwiExtensionUnpacker {

    private const val EXTRACTION_BUFFER_SIZE = 128 * 1024 // 128 KB fast I/O buffer
    private const val HASH_BLOCK_SIZE = 4096 // Chromium _metadata/computed_hashes.json 4KB block size
    private const val MAX_INLINE_HASH_FILE_BYTES = 2 * 1024 * 1024L // 2 MB cap for fast install hashing

    data class IndexedResourceEntry(
        val relativePath: String,
        val lowerRelativePath: String,
        val sizeBytes: Long,
        val mimeType: String,
        val encoding: String?
    )

    data class ExtensionPackageIndex(
        val extensionId: String,
        val version: String,
        val rootPath: String,
        val exactPathMap: Map<String, IndexedResourceEntry>,
        val lowerPathMap: Map<String, IndexedResourceEntry>,
        val contentScriptFiles: List<String>,
        val dnrRulesetFiles: List<String>,
        val timestamp: Long = System.currentTimeMillis()
    )

    private val packageIndexCache = ConcurrentHashMap<String, ExtensionPackageIndex>()
    private val rootPathToExtensionId = ConcurrentHashMap<String, String>()
    private val hashScope = CoroutineScope(
        Dispatchers.IO + SupervisorJob() + kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
            android.util.Log.e("KiwiExtensionUnpacker", "Uncaught coroutine exception in KiwiExtensionUnpacker", t)
        }
    )
    private val activeHashJobs = ConcurrentHashMap.newKeySet<String>()

    /**
     * Inspects the archive header to determine the exact byte offset where the ZIP payload begins.
     * Supports:
     * - Standard ZIP (`PK\x03\x04` -> offset 0)
     * - CRX3 (`Cr24` + version 3 + 4-byte header length -> offset 12 + headerLength)
     * - CRX2 (`Cr24` + version 2 + 4-byte pubKeyLength + 4-byte sigLength -> offset 16 + pubKey + sig)
     */
    fun detectZipPayloadOffset(archiveFile: File): Long {
        if (!archiveFile.isFile || archiveFile.length() < 4L) return -1L
        FileInputStream(archiveFile).use { fis ->
            val header = ByteArray(16)
            val read = fis.read(header)
            if (read < 4) return -1L

            // Raw ZIP signature: PK\x03\x04 or empty ZIP PK\x05\x06
            if (header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
                (header[2] == 0x03.toByte() || header[2] == 0x05.toByte())
            ) {
                return 0L
            }

            // CRX magic: "Cr24"
            if (header[0] == 'C'.code.toByte() &&
                header[1] == 'r'.code.toByte() &&
                header[2] == '2'.code.toByte() &&
                header[3] == '4'.code.toByte()
            ) {
                if (read < 12) return -1L
                val bb = ByteBuffer.wrap(header, 4, read - 4).order(ByteOrder.LITTLE_ENDIAN)
                val version = bb.int
                if (version == 3) {
                    val headerSize = bb.int.toLong() and 0xFFFFFFFFL
                    val offset = 12L + headerSize
                    return if (offset in 12L until archiveFile.length()) offset else -1L
                } else if (version == 2 && read >= 16) {
                    val pubKeyLen = bb.int.toLong() and 0xFFFFFFFFL
                    val sigLen = bb.int.toLong() and 0xFFFFFFFFL
                    val offset = 16L + pubKeyLen + sigLen
                    return if (offset in 16L until archiveFile.length()) offset else -1L
                }
            }
        }
        return -1L
    }

    private const val MAX_COMPRESSION_RATIO = 100.0
    private const val MIN_RATIO_CHECK_BYTES = 10L * 1024L * 1024L

    private fun isDisallowedMetadataEntry(
        cleanRelative: String,
        isDirectory: Boolean,
        allowVerifiedContents: Boolean
    ): Boolean {
        val norm = cleanRelative.replace('\\', '/').trimStart('/').trimEnd('/')
        if (!norm.equals("_metadata", ignoreCase = true) && !norm.startsWith("_metadata/", ignoreCase = true)) {
            return false
        }
        if (allowVerifiedContents) {
            if (isDirectory && norm.equals("_metadata", ignoreCase = true)) return false
            if (norm.equals("_metadata/verified_contents.json", ignoreCase = true)) return false
            if (norm.equals("_metadata/computed_hashes.json", ignoreCase = true)) return false
        }
        return true
    }

    /**
     * High-speed NIO / ZipFile unpacker with parent-directory caching.
     * Enforces Chromium / Kiwi Browser rules: junk filtering, `_metadata/` blocking (except
     * `_metadata/` directory and Chrome Web Store verification files inside CRX3), path-traversal
     * & canonical collision rejection, entry/byte quotas, and zip-bomb compression ratio limits.
     */
    fun extractArchiveFast(
        context: Context,
        archiveFile: File,
        stagingDir: File,
        zipOffset: Long,
        maxEntryCount: Int,
        maxSingleEntryBytes: Long,
        maxTotalUncompressedBytes: Long,
        allowVerifiedContents: Boolean = false
    ): Int {
        val canonicalStaging = stagingDir.canonicalFile
        val canonicalStagingPrefix = canonicalStaging.path + File.separator
        val verifiedParentDirs = HashSet<File>().apply { add(canonicalStaging) }
        val seenFilePaths = HashSet<String>()
        val seenDirPaths = HashSet<String>()
        val buffer = ByteArray(EXTRACTION_BUFFER_SIZE)

        var totalBytes = 0L
        var totalCompressedBytes = 0L
        var entryCount = 0

        fun ensureSafeDestination(rawName: String, isDirectory: Boolean): File? {
            if (rawName.isBlank()) {
                throw ExtensionError.InstallerError.InvalidArchiveFormat("ZIP entry name is blank")
            }
            val candidate = if (isDirectory) rawName.trimEnd('/', '\\') else rawName
            if (ExtensionInstallPolicy.isJunkOrMetadataArtifact(candidate)) return null
            if (candidate.isBlank()) return null

            val cleanRelative = try {
                PathSanitizer.sanitizeRelativePath(candidate).replace('\\', '/')
            } catch (_: Exception) {
                throw ExtensionError.SecurityError.PathTraversalDetected(rawName)
            }
            if (ExtensionInstallPolicy.isJunkOrMetadataArtifact(cleanRelative)) return null
            if (isDisallowedMetadataEntry(cleanRelative, isDirectory, allowVerifiedContents)) {
                throw ExtensionError.InstallerError.InstallationRejected(
                    "Archive contains reserved '_metadata/' entry: $rawName"
                )
            }
            val collisionKey = PathSanitizer.canonicalCollisionKey(cleanRelative)
            if (isDirectory) {
                if (seenFilePaths.contains(collisionKey)) {
                    throw ExtensionError.InstallerError.InvalidArchiveFormat(
                        "Archive contains duplicate/colliding path: $rawName"
                    )
                }
                seenDirPaths.add(collisionKey)
            } else {
                if (!seenFilePaths.add(collisionKey) || seenDirPaths.contains(collisionKey)) {
                    throw ExtensionError.InstallerError.InvalidArchiveFormat(
                        "Archive contains duplicate/colliding path: $rawName"
                    )
                }
            }

            val destFile = File(stagingDir, cleanRelative)
            val parent = if (isDirectory) destFile else (destFile.parentFile ?: stagingDir)

            if (!verifiedParentDirs.contains(parent)) {
                if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                    throw ExtensionError.InstallerError.FileSystemError(
                        parent.absolutePath,
                        IllegalStateException("Failed to create parent directory")
                    )
                }
                val canonicalParent = parent.canonicalFile
                if (canonicalParent.path != canonicalStaging.path &&
                    !canonicalParent.path.startsWith(canonicalStagingPrefix)
                ) {
                    throw ExtensionError.SecurityError.PathTraversalDetected(rawName)
                }
                verifiedParentDirs.add(parent)
            }
            if (!isDirectory) {
                try {
                    PathSanitizer.checkCanonicalContainment(canonicalStaging, destFile)
                } catch (_: Exception) {
                    throw ExtensionError.SecurityError.PathTraversalDetected(rawName)
                }
            }
            return destFile
        }

        fun verifyCompressionRatio(compressedFallbackBytes: Long) {
            val denom = if (totalCompressedBytes > 0L) totalCompressedBytes else compressedFallbackBytes
            if (denom > 0L && totalBytes > MIN_RATIO_CHECK_BYTES) {
                val ratio = totalBytes.toDouble() / denom.toDouble()
                if (ratio > MAX_COMPRESSION_RATIO) {
                    throw ExtensionError.InstallerError.InvalidArchiveFormat(
                        "Archive exceeds safety compression ratio ($ratio)"
                    )
                }
            }
        }

        fun extractWithZipFile(zfFile: File): Int {
            var extracted = 0
            ZipFile(zfFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val rawName = entry.name
                        ?: throw ExtensionError.InstallerError.InvalidArchiveFormat("ZIP entry has no name")
                    if (entry.isDirectory) {
                        ensureSafeDestination(rawName, isDirectory = true)
                        continue
                    }

                    val destFile = ensureSafeDestination(rawName, isDirectory = false) ?: continue
                    entryCount++
                    if (entryCount > maxEntryCount) {
                        throw ExtensionError.InstallerError.QuotaExceeded(
                            entryCount.toLong(),
                            maxEntryCount.toLong()
                        )
                    }
                    if (entry.size > maxSingleEntryBytes) {
                        throw ExtensionError.InstallerError.QuotaExceeded(entry.size, maxSingleEntryBytes)
                    }
                    val compSize = entry.compressedSize
                    if (compSize > 0L) {
                        totalCompressedBytes += compSize
                    }

                    var entryBytes = 0L
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(destFile).use { output ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                entryBytes += read
                                totalBytes += read
                                if (entryBytes > maxSingleEntryBytes) {
                                    throw ExtensionError.InstallerError.QuotaExceeded(entryBytes, maxSingleEntryBytes)
                                }
                                if (totalBytes > maxTotalUncompressedBytes) {
                                    throw ExtensionError.InstallerError.QuotaExceeded(totalBytes, maxTotalUncompressedBytes)
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                    extracted++
                }
            }
            verifyCompressionRatio(zfFile.length())
            return extracted
        }

        if (zipOffset == 0L) {
            return extractWithZipFile(archiveFile)
        }

        // For CRX2/CRX3 payloads (zipOffset > 0), use zero-copy NIO FileChannel.transferTo into a sliced ZIP
        // so Java's native C-backed ZipFile central-directory reader can unpack at maximum speed.
        val slicedZip = File.createTempFile("kiwi_slice_", ".zip", context.cacheDir)
        try {
            FileInputStream(archiveFile).channel.use { srcChannel ->
                FileOutputStream(slicedZip).channel.use { dstChannel ->
                    val payloadSize = (archiveFile.length() - zipOffset).coerceAtLeast(0L)
                    var transferred = 0L
                    while (transferred < payloadSize) {
                        val count = srcChannel.transferTo(
                            zipOffset + transferred,
                            payloadSize - transferred,
                            dstChannel
                        )
                        if (count <= 0L) break
                        transferred += count
                    }
                }
            }

            val count = try {
                extractWithZipFile(slicedZip)
            } catch (e: ExtensionError) {
                throw e
            } catch (_: Exception) {
                0
            }

            if (count > 0) {
                return count
            }

            // Fallback to streaming ZipInputStream if central directory has non-standard offsets
            totalBytes = 0L
            totalCompressedBytes = 0L
            entryCount = 0
            seenFilePaths.clear()
            seenDirPaths.clear()
            var streamExtracted = 0
            FileInputStream(slicedZip).use { fis ->
                streamExtracted = extractZipStream(
                    inputStream = BufferedInputStream(fis, EXTRACTION_BUFFER_SIZE),
                    stagingDir = stagingDir,
                    maxEntryCount = maxEntryCount,
                    maxSingleEntryBytes = maxSingleEntryBytes,
                    maxTotalUncompressedBytes = maxTotalUncompressedBytes,
                    allowVerifiedContents = allowVerifiedContents,
                    compressedArchiveBytes = slicedZip.length()
                )
            }
            return streamExtracted
        } finally {
            runCatching { slicedZip.delete() }
        }
    }

    /**
     * Streaming ZIP unpacker used for `content://` streams and fallback CRX payloads.
     */
    fun extractZipStream(
        inputStream: java.io.InputStream,
        stagingDir: File,
        maxEntryCount: Int,
        maxSingleEntryBytes: Long,
        maxTotalUncompressedBytes: Long,
        allowVerifiedContents: Boolean = false,
        compressedArchiveBytes: Long = 0L
    ): Int {
        val canonicalStaging = stagingDir.canonicalFile
        val canonicalStagingPrefix = canonicalStaging.path + File.separator
        val verifiedParentDirs = HashSet<File>().apply { add(canonicalStaging) }
        val seenFilePaths = HashSet<String>()
        val seenDirPaths = HashSet<String>()
        val buffer = ByteArray(EXTRACTION_BUFFER_SIZE)

        var totalBytes = 0L
        var totalCompressedBytes = 0L
        var entryCount = 0
        var extracted = 0

        ZipInputStream(inputStream).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val rawName = entry.name
                    ?: throw ExtensionError.InstallerError.InvalidArchiveFormat("ZIP entry has no name")
                if (rawName.isBlank()) {
                    throw ExtensionError.InstallerError.InvalidArchiveFormat("ZIP entry name is blank")
                }

                val candidate = if (entry.isDirectory) rawName.trimEnd('/', '\\') else rawName
                if (ExtensionInstallPolicy.isJunkOrMetadataArtifact(candidate) || candidate.isBlank()) {
                    zis.closeEntry()
                    entry = zis.nextEntry
                    continue
                }

                val cleanRelative = try {
                    PathSanitizer.sanitizeRelativePath(candidate).replace('\\', '/')
                } catch (_: Exception) {
                    throw ExtensionError.SecurityError.PathTraversalDetected(rawName)
                }

                if (ExtensionInstallPolicy.isJunkOrMetadataArtifact(cleanRelative)) {
                    zis.closeEntry()
                    entry = zis.nextEntry
                    continue
                }

                if (isDisallowedMetadataEntry(cleanRelative, entry.isDirectory, allowVerifiedContents)) {
                    throw ExtensionError.InstallerError.InstallationRejected(
                        "Archive contains reserved '_metadata/' entry: $rawName"
                    )
                }

                val collisionKey = PathSanitizer.canonicalCollisionKey(cleanRelative)
                if (entry.isDirectory) {
                    if (seenFilePaths.contains(collisionKey)) {
                        throw ExtensionError.InstallerError.InvalidArchiveFormat(
                            "Archive contains duplicate/colliding path: $rawName"
                        )
                    }
                    seenDirPaths.add(collisionKey)
                } else {
                    if (!seenFilePaths.add(collisionKey) || seenDirPaths.contains(collisionKey)) {
                        throw ExtensionError.InstallerError.InvalidArchiveFormat(
                            "Archive contains duplicate/colliding path: $rawName"
                        )
                    }
                }

                val destFile = File(stagingDir, cleanRelative)
                val parent = if (entry.isDirectory) destFile else (destFile.parentFile ?: stagingDir)
                if (!verifiedParentDirs.contains(parent)) {
                    if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                        throw ExtensionError.InstallerError.FileSystemError(
                            parent.absolutePath,
                            IllegalStateException("Failed to create parent directory")
                        )
                    }
                    val canonicalParent = parent.canonicalFile
                    if (canonicalParent.path != canonicalStaging.path &&
                        !canonicalParent.path.startsWith(canonicalStagingPrefix)
                    ) {
                        throw ExtensionError.SecurityError.PathTraversalDetected(rawName)
                    }
                    verifiedParentDirs.add(parent)
                }

                if (!entry.isDirectory) {
                    try {
                        PathSanitizer.checkCanonicalContainment(canonicalStaging, destFile)
                    } catch (_: Exception) {
                        throw ExtensionError.SecurityError.PathTraversalDetected(rawName)
                    }

                    entryCount++
                    if (entryCount > maxEntryCount) {
                        throw ExtensionError.InstallerError.QuotaExceeded(
                            entryCount.toLong(),
                            maxEntryCount.toLong()
                        )
                    }
                    val declaredSize = entry.size
                    if (declaredSize > maxSingleEntryBytes) {
                        throw ExtensionError.InstallerError.QuotaExceeded(declaredSize, maxSingleEntryBytes)
                    }
                    val compSize = entry.compressedSize
                    if (compSize > 0L) {
                        totalCompressedBytes += compSize
                    }

                    java.io.BufferedOutputStream(FileOutputStream(destFile), 64 * 1024).use { out ->
                        var entryBytes = 0L
                        while (true) {
                            val read = zis.read(buffer)
                            if (read == -1) break
                            entryBytes += read
                            totalBytes += read
                            if (entryBytes > maxSingleEntryBytes) {
                                throw ExtensionError.InstallerError.QuotaExceeded(entryBytes, maxSingleEntryBytes)
                            }
                            if (totalBytes > maxTotalUncompressedBytes) {
                                throw ExtensionError.InstallerError.QuotaExceeded(totalBytes, maxTotalUncompressedBytes)
                            }
                            out.write(buffer, 0, read)
                        }
                    }
                    extracted++
                }

                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val compressedDenom = when {
            totalCompressedBytes > 0L -> totalCompressedBytes
            compressedArchiveBytes > 0L -> compressedArchiveBytes
            else -> 0L
        }
        if (compressedDenom > 0L && totalBytes > MIN_RATIO_CHECK_BYTES) {
            val ratio = totalBytes.toDouble() / compressedDenom.toDouble()
            if (ratio > MAX_COMPRESSION_RATIO) {
                throw ExtensionError.InstallerError.InvalidArchiveFormat(
                    "Archive exceeds safety compression ratio ($ratio)"
                )
            }
        }
        return extracted
    }

    /**
     * Locates `manifest.json` in `stagingDir`. If the archive was packaged with a single top-level
     * wrapper folder (common in GitHub / developer ZIP exports), promotes the nested root into
     * `stagingDir` so `File(stagingDir, "manifest.json")` is always canonical.
     */
    fun locateAndNormalizeManifestRoot(stagingDir: File): File? {
        val directManifest = File(stagingDir, "manifest.json")
        if (directManifest.isFile) return directManifest

        // Case-insensitive check at root (e.g. Manifest.json)
        val rootChildren = stagingDir.listFiles() ?: return null
        val caseInsensitiveRoot = rootChildren.firstOrNull {
            it.isFile && it.name.equals("manifest.json", ignoreCase = true)
        }
        if (caseInsensitiveRoot != null) {
            if (caseInsensitiveRoot.name != "manifest.json") {
                caseInsensitiveRoot.renameTo(directManifest)
                return directManifest.takeIf { it.isFile } ?: caseInsensitiveRoot
            }
            return caseInsensitiveRoot
        }

        // Check 1 to 2 levels deep for nested wrapper directories (ignoring __MACOSX, _metadata, and hidden dirs)
        val candidateDirs = rootChildren.filter {
            it.isDirectory &&
                !it.name.equals("__MACOSX", ignoreCase = true) &&
                !it.name.equals("_metadata", ignoreCase = true) &&
                !it.name.startsWith(".")
        }

        var nestedRoot: File? = null
        for (dir in candidateDirs) {
            val m1 = File(dir, "manifest.json")
            if (m1.isFile) {
                nestedRoot = dir
                break
            }
            val subDirs = dir.listFiles()?.filter {
                it.isDirectory &&
                    !it.name.equals("__MACOSX", ignoreCase = true) &&
                    !it.name.equals("_metadata", ignoreCase = true) &&
                    !it.name.startsWith(".")
            }.orEmpty()
            for (subDir in subDirs) {
                if (File(subDir, "manifest.json").isFile) {
                    nestedRoot = subDir
                    break
                }
            }
            if (nestedRoot != null) break
        }

        if (nestedRoot != null && nestedRoot != stagingDir) {
            promoteNestedDirectoryToRoot(nestedRoot, stagingDir)
            return File(stagingDir, "manifest.json").takeIf { it.isFile }
        }

        return null
    }

    private fun promoteNestedDirectoryToRoot(nestedRoot: File, stagingDir: File) {
        val tempPromote = File(stagingDir.parentFile, "${stagingDir.name}_promote_${System.nanoTime()}")
        try {
            if (!nestedRoot.renameTo(tempPromote)) {
                nestedRoot.copyRecursively(tempPromote, overwrite = true)
            }
            stagingDir.listFiles()?.forEach { it.deleteRecursively() }
            tempPromote.listFiles()?.forEach { child ->
                val target = File(stagingDir, child.name)
                if (!child.renameTo(target)) {
                    child.copyRecursively(target, overwrite = true)
                }
            }
        } finally {
            runCatching { tempPromote.deleteRecursively() }
        }
    }

    /**
     * Generates Kiwi / Chromium `_metadata/` files inside the unpacked extension directory
     * (`_metadata/computed_hashes.json` and `_metadata/kiwi_runtime_index.json`) and populates
     * the in-memory O(1) resource lookup table for WebView `shouldInterceptRequest`.
     */
    fun buildMetadataAndIndex(
        extensionId: String,
        version: String,
        extensionDir: File,
        parsed: ParsedExtension? = null
    ): ExtensionPackageIndex {
        val exactMap = LinkedHashMap<String, IndexedResourceEntry>()
        val lowerMap = LinkedHashMap<String, IndexedResourceEntry>()
        val hashCandidates = ArrayList<Pair<String, File>>()

        fun walkDirectory(dir: File, relativePrefix: String) {
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (child.name == "_metadata") continue
                val relPath = if (relativePrefix.isEmpty()) child.name else "$relativePrefix/${child.name}"
                if (child.isDirectory) {
                    walkDirectory(child, relPath)
                } else if (child.isFile) {
                    val mime = guessMimeType(child.extension)
                    val enc = guessEncoding(child.extension)
                    val size = child.length()
                    val entry = IndexedResourceEntry(
                        relativePath = relPath,
                        lowerRelativePath = relPath.lowercase(),
                        sizeBytes = size,
                        mimeType = mime,
                        encoding = enc
                    )
                    exactMap[relPath] = entry
                    lowerMap.putIfAbsent(entry.lowerRelativePath, entry)

                    if (shouldComputeBlockHashes(relPath, size)) {
                        hashCandidates.add(relPath to child)
                    }
                }
            }
        }

        walkDirectory(extensionDir, "")

        val contentScriptPaths = parsed?.contentScripts
            ?.flatMap { it.js + it.css }
            ?.map { it.removePrefix("./").removePrefix("/") }
            ?.distinct()
            .orEmpty()

        val dnrPaths = parsed?.declarativeNetRequest?.rulesets
            ?.map { it.path.removePrefix("./").removePrefix("/") }
            ?.distinct()
            .orEmpty()

        val index = ExtensionPackageIndex(
            extensionId = extensionId,
            version = version,
            rootPath = extensionDir.absolutePath,
            exactPathMap = exactMap,
            lowerPathMap = lowerMap,
            contentScriptFiles = contentScriptPaths,
            dnrRulesetFiles = dnrPaths
        )

        packageIndexCache[extensionId] = index
        runCatching {
            rootPathToExtensionId[extensionDir.canonicalPath] = extensionId
        }
        rootPathToExtensionId[extensionDir.absolutePath] = extensionId

        val metadataDir = File(extensionDir, "_metadata")
        val runtimeIndexFile = File(metadataDir, "kiwi_runtime_index.json")
        val computedHashesFile = File(metadataDir, "computed_hashes.json")

        val indexAlreadyCurrent = runCatching {
            if (!runtimeIndexFile.isFile) false
            else {
                val head = runtimeIndexFile.bufferedReader().use { r ->
                    val buf = CharArray(512)
                    val n = r.read(buf)
                    if (n > 0) String(buf, 0, n) else ""
                }
                head.contains("\"version\":\"$version\"") && head.contains("\"total_files\":${exactMap.size}")
            }
        }.getOrDefault(false)

        if (!indexAlreadyCurrent) {
            runCatching {
                if (!metadataDir.exists()) metadataDir.mkdirs()
                val runtimeIndexJson = JSONObject().apply {
                    put("extension_id", extensionId)
                    put("version", version)
                    put("browser_engine", "Kiwi-Orion-WebView")
                    put("indexed_at", index.timestamp)
                    put("total_files", exactMap.size)
                    put("content_script_files", JSONArray(contentScriptPaths))
                    put("dnr_ruleset_files", JSONArray(dnrPaths))
                    val filesObj = JSONObject()
                    for ((path, info) in exactMap) {
                        filesObj.put(
                            path,
                            JSONObject().apply {
                                put("size", info.sizeBytes)
                                put("mime", info.mimeType)
                            }
                        )
                    }
                    put("files", filesObj)
                }
                runtimeIndexFile.writeText(runtimeIndexJson.toString())
            }
        }

        // Defer Chromium 4KB SHA-256 block hashing off the install/startup critical path.
        val hashesAlreadyCurrent = indexAlreadyCurrent && computedHashesFile.isFile
        if (!hashesAlreadyCurrent && activeHashJobs.add("$extensionId:$version")) {
            val candidatesSnapshot = hashCandidates.toList()
            hashScope.launch {
                try {
                    if (!extensionDir.exists()) return@launch
                    val computedHashesList = JSONArray()
                    for ((relPath, file) in candidatesSnapshot) {
                        if (!file.isFile) continue
                        runCatching {
                            val blockHashes = compute4KbBlockHashes(file)
                            computedHashesList.put(
                                JSONObject().apply {
                                    put("path", relPath)
                                    put("block_size", HASH_BLOCK_SIZE)
                                    put("block_hashes", blockHashes)
                                }
                            )
                        }
                    }
                    if (!metadataDir.exists()) metadataDir.mkdirs()
                    val computedHashesJson = JSONObject().apply {
                        put("version", 2)
                        put("extension_version", version)
                        put("file_hashes", computedHashesList)
                    }
                    computedHashesFile.writeText(computedHashesJson.toString())
                } catch (_: Throwable) {
                } finally {
                    activeHashJobs.remove("$extensionId:$version")
                }
            }
        }

        return index
    }

    /**
     * Fast O(1) in-memory file lookup using the pre-built Kiwi package index.
     * Falls back to filesystem lookup if the directory is not indexed yet.
     */
    fun findIndexedFile(rootDir: File, cleanRelativePath: String): File? {
        val normalized = cleanRelativePath.replace('\\', '/').trimStart('/')
        if (normalized.isEmpty()) return null
        val extId = rootPathToExtensionId[rootDir.absolutePath]
            ?: runCatching { rootPathToExtensionId[rootDir.canonicalPath] }.getOrNull()
            ?: rootDir.name
        val index = packageIndexCache[extId] ?: return null
        val entry = index.exactPathMap[normalized]
            ?: index.lowerPathMap[normalized.lowercase()]
            ?: return null
        val candidate = File(rootDir, entry.relativePath)
        return candidate.takeIf { it.isFile }
    }

    fun getPackageIndex(extensionId: String): ExtensionPackageIndex? {
        return packageIndexCache[extensionId]
    }

    fun invalidateIndex(extensionId: String) {
        val removed = packageIndexCache.remove(extensionId)
        if (removed != null) {
            rootPathToExtensionId.entries.removeIf { it.value == extensionId }
        }
    }

    private fun shouldComputeBlockHashes(relativePath: String, sizeBytes: Long): Boolean {
        if (sizeBytes <= 0L || sizeBytes > MAX_INLINE_HASH_FILE_BYTES) return false
        val lower = relativePath.lowercase()
        return lower == "manifest.json" ||
            lower.endsWith(".js") ||
            lower.endsWith(".mjs") ||
            lower.endsWith(".html") ||
            lower.endsWith(".css")
    }

    private fun compute4KbBlockHashes(file: File): JSONArray {
        val hashes = JSONArray()
        val block = ByteArray(HASH_BLOCK_SIZE)
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            while (true) {
                var offset = 0
                while (offset < HASH_BLOCK_SIZE) {
                    val read = fis.read(block, offset, HASH_BLOCK_SIZE - offset)
                    if (read == -1) break
                    offset += read
                }
                if (offset == 0) break
                digest.reset()
                digest.update(block, 0, offset)
                val sha256 = digest.digest()
                hashes.put(Base64.encodeToString(sha256, Base64.NO_WRAP))
                if (offset < HASH_BLOCK_SIZE) break
            }
        }
        return hashes
    }

    fun guessMimeType(extension: String): String {
        return when (extension.lowercase()) {
            "html", "htm" -> "text/html"
            "js", "mjs", "cjs" -> "application/javascript"
            "css" -> "text/css"
            "json", "map" -> "application/json"
            "wasm" -> "application/wasm"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "avif" -> "image/avif"
            "svg" -> "image/svg+xml"
            "ico" -> "image/x-icon"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "eot" -> "application/vnd.ms-fontobject"
            "mp3" -> "audio/mpeg"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "xml" -> "application/xml"
            "txt" -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    fun guessEncoding(extension: String): String? {
        return when (extension.lowercase()) {
            "html", "htm", "js", "mjs", "cjs", "css", "json", "map", "xml", "txt", "svg" -> "UTF-8"
            else -> null
        }
    }
}
