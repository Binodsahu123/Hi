package com.swift.browser.extensionengine

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Production-grade Canonical Extension Update Manager.
 *
 * Responsibilities:
 * - Update discovery via Omaha XML / JSON update manifests
 * - Secure download to bounded temporary files
 * - Strict CRX3 / CRX2 cryptographic verification
 * - Developer public key continuity & key-rotation protection
 * - Chrome-compatible 4-component version comparison & downgrade rejection
 * - Atomic update transactions with full rollback on failure
 * - Startup crash recovery & orphan directory reconciliation
 * - Runtime event dispatch (runtime.onUpdateAvailable / runtime.onInstalled)
 */
class ExtensionUpdateManager(
    private val context: Context,
    private val registry: ExtensionRegistry,
    private val database: ExtensionDatabase? = null,
    private val eventManager: EventManager? = null,
    private val updateManifestParser: ExtensionUpdateManifestParser = ExtensionUpdateManifestParser(),
    private val updateDownloader: UpdateDownloader = UpdateDownloader(context),
    private val installer: ZipExtensionInstaller = ZipExtensionInstaller(context, registry = registry)
) {

    private val updateLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val activeTransactions = ConcurrentHashMap<String, ExtensionUpdateTransaction>()
    private val ioScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t ->
            android.util.Log.e("ExtensionUpdateManager", "Uncaught coroutine exception in update scope", t)
        }
    )

    var onUpdateAvailable: ((extensionId: String, version: String) -> Unit)? = null
    var onUpdateInstalled: ((extensionId: String, previousVersion: String, newVersion: String) -> Unit)? = null

    init {
        // Startup reconciliation and crash cleanup
        reconcileAndRecoverCrashState()
    }

    private fun getLockForExtension(extensionId: String): ReentrantLock {
        return updateLocks.computeIfAbsent(extensionId) { ReentrantLock() }
    }

    /**
     * Checks if a newer update is available for an extension.
     */
    fun checkForUpdate(extensionId: String, explicitUpdateUrl: String? = null): ExtensionUpdateInfo? {
        val currentExt = registry.getExtension(extensionId) ?: return null
        if (!ExtensionInstallPolicy.evaluatePreInstallPolicy(
                context = context,
                extensionId = extensionId,
                source = ExtensionInstallPolicy.InstallSource.EXTENSION_UPDATE
            ).allowed
        ) {
            return null
        }

        val updateUrl = explicitUpdateUrl ?: try {
            JSONObject(currentExt.manifestJson).optString("update_url", "")
        } catch (_: Exception) {
            ""
        }

        if (updateUrl.isBlank()) return null

        val manifestContent = try {
            fetchRemoteManifest(updateUrl)
        } catch (e: Exception) {
            return null
        }

        val updateInfos = updateManifestParser.parseUpdateManifest(manifestContent)
        val matchingUpdate = updateInfos.firstOrNull {
            it.extensionId.equals(currentExt.id, ignoreCase = true) || updateInfos.size == 1
        } ?: return null

        if (ExtensionVersionComparator.isNewerVersion(matchingUpdate.version, currentExt.version)) {
            onUpdateAvailable?.invoke(extensionId, matchingUpdate.version)
            eventManager?.triggerEventForExtension(
                extensionId,
                "runtime.onUpdateAvailable",
                JSONObject().apply { put("version", matchingUpdate.version) }
            )
            return matchingUpdate
        }

        return null
    }

    /**
     * Downloads an update payload to an isolated temporary file in cacheDir.
     */
    fun downloadUpdate(codebaseUrl: String): File {
        val tempFile = File(context.cacheDir, "ext_update_temp_${System.currentTimeMillis()}_${(1000..9999).random()}.crx")
        updateDownloader.downloadPackageToFile(codebaseUrl, tempFile)
        return tempFile
    }

    /**
     * Validates an update package file against the currently installed extension record.
     */
    fun verifyUpdate(packageFile: File, currentExt: ParsedExtension): PackageVerificationSummary {
        val summary = ExtensionPackageVerifier.verifyPackage(
            packageFile = packageFile,
            sourceName = "update_${currentExt.id}",
            expectedExtensionId = currentExt.id,
            expectedPublicKeyBytes = currentExt.identity.publicKeyBytes
        )

        if (summary.verificationState == PackageVerificationState.REJECTED) {
            throw summary.error ?: ExtensionUpdateError.CrxSignatureInvalid("Update package validation rejected")
        }

        val newVersion = summary.extensionVersion
            ?: throw ExtensionUpdateError.ManifestInvalid("Manifest version missing in update package")

        if (!ExtensionVersionComparator.isNewerVersion(newVersion, currentExt.version)) {
            throw ExtensionUpdateError.UpdateNotNewer(newVersion, currentExt.version)
        }

        return summary
    }

    /**
     * Validates an update package against the currently installed extension record.
     */
    fun verifyUpdate(packageBytes: ByteArray, currentExt: ParsedExtension): PackageVerificationSummary {
        val summary = ExtensionPackageVerifier.verifyPackage(
            packageBytes = packageBytes,
            sourceName = "update_${currentExt.id}",
            expectedExtensionId = currentExt.id,
            expectedPublicKeyBytes = currentExt.identity.publicKeyBytes
        )

        if (summary.verificationState == PackageVerificationState.REJECTED) {
            throw summary.error ?: ExtensionUpdateError.CrxSignatureInvalid("Update package validation rejected")
        }

        val newVersion = summary.extensionVersion
            ?: throw ExtensionUpdateError.ManifestInvalid("Manifest version missing in update package")

        if (!ExtensionVersionComparator.isNewerVersion(newVersion, currentExt.version)) {
            throw ExtensionUpdateError.UpdateNotNewer(newVersion, currentExt.version)
        }

        return summary
    }

    /**
     * Executes an atomic update transaction with guaranteed rollback.
     */
    fun updateExtensionFromFile(extensionId: String, newPackageFile: File): ParsedExtension {
        val lock = getLockForExtension(extensionId)
        return lock.withLock {
            val currentExt = registry.getExtension(extensionId)
                ?: throw ExtensionError.SecurityError.ExtensionNotFound(extensionId)

            val prePolicy = ExtensionInstallPolicy.evaluatePreInstallPolicy(
                context = context,
                extensionId = extensionId,
                source = ExtensionInstallPolicy.InstallSource.EXTENSION_UPDATE
            )
            if (!prePolicy.allowed) {
                throw prePolicy.error
                    ?: ExtensionError.InstallerError.BlockedByPolicy(prePolicy.reason, prePolicy.status.wireValue)
            }

            val transaction = ExtensionUpdateTransaction(
                extensionId = extensionId,
                currentVersion = currentExt.version
            )
            activeTransactions[transaction.transactionId] = transaction

            try {
                // 1. Verification phase (enforce extensionId AND existing publicKeyBytes pinning)
                transaction.transition(UpdateTransactionState.VERIFYING)
                val verificationSummary = ExtensionPackageVerifier.verifyPackage(
                    packageFile = newPackageFile,
                    sourceName = "update_$extensionId",
                    expectedExtensionId = extensionId,
                    expectedPublicKeyBytes = currentExt.identity.publicKeyBytes
                )
                transaction.candidateVersion = verificationSummary.extensionVersion
                transaction.trustState = verificationSummary.trustState
                transaction.verificationState = verificationSummary.verificationState

                if (verificationSummary.verificationState == PackageVerificationState.REJECTED) {
                    throw verificationSummary.error
                        ?: ExtensionUpdateError.CrxSignatureInvalid("Update package verification rejected")
                }

                // 2. Staging and installation via atomic installer
                transaction.transition(UpdateTransactionState.STAGED)
                val targetDir = File(currentExt.installPath)
                transaction.targetDir = targetDir
                val wasEnabled = registry.isExtensionEnabled(extensionId)

                val updatedExt = installer.installFromFile(
                    file = newPackageFile,
                    expectedExtensionId = extensionId,
                    expectedExistingVersion = currentExt.version
                )

                if (updatedExt.id != extensionId) {
                    throw ExtensionUpdateError.IdentityMismatch(extensionId, updatedExt.id)
                }

                val effectiveUpdated = updatedExt.copy(isEnabled = wasEnabled)

                // 3. Commit Phase (persist Room DB synchronously inside lock before deleting backup journal)
                transaction.transition(UpdateTransactionState.COMMITTING)

                database?.let { db ->
                    val entity = ExtensionEntity(
                        extensionId = effectiveUpdated.id,
                        name = effectiveUpdated.name,
                        shortName = effectiveUpdated.shortName,
                        version = effectiveUpdated.version,
                        description = effectiveUpdated.description,
                        iconPath = effectiveUpdated.iconPath,
                        installPath = effectiveUpdated.installPath,
                        popupPath = effectiveUpdated.popupPath,
                        manifestPath = effectiveUpdated.manifestPath,
                        backgroundPath = effectiveUpdated.backgroundPath,
                        enabledState = wasEnabled,
                        manifestJson = effectiveUpdated.manifestJson
                    )
                    kotlinx.coroutines.runBlocking {
                        db.extensionDao().insertExtension(entity)
                    }
                }

                installer.finalizeCommittedInstall(effectiveUpdated.id, effectiveUpdated.version)

                // Register into canonical registry preserving enabled state
                registry.register(
                    effectiveUpdated,
                    if (wasEnabled) ExtensionState.INSTALLED_ENABLED else ExtensionState.INSTALLED_DISABLED
                )

                transaction.transition(UpdateTransactionState.COMMITTED)

                // 4. Post-commit event dispatch
                onUpdateInstalled?.invoke(extensionId, transaction.currentVersion, updatedExt.version)
                eventManager?.triggerEventForExtension(
                    extensionId,
                    "runtime.onInstalled",
                    JSONObject().apply {
                        put("reason", "update")
                        put("previousVersion", transaction.currentVersion)
                    }
                )

                transaction.cleanupTemporaryFiles()
                activeTransactions.remove(transaction.transactionId)
                return updatedExt

            } catch (e: Exception) {
                // Rollback Phase
                transaction.transition(UpdateTransactionState.ROLLING_BACK)
                transaction.error = e
                rollbackUpdate(transaction)
                transaction.transition(UpdateTransactionState.FAILED)
                transaction.cleanupTemporaryFiles()
                activeTransactions.remove(transaction.transactionId)
                throw e
            }
        }
    }

    /**
     * Executes atomic update for a specific extension using byte payload.
     */
    fun updateExtension(extensionId: String, newPackageBytes: ByteArray): ParsedExtension {
        val tempFile = File.createTempFile("ext_upd_byte_", ".tmp", context.cacheDir)
        try {
            tempFile.writeBytes(newPackageBytes)
            return updateExtensionFromFile(extensionId, tempFile)
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    /**
     * Checks for update, downloads package, and executes update atomically.
     */
    fun checkAndApplyUpdate(extensionId: String, explicitUpdateUrl: String? = null): ParsedExtension? {
        val updateInfo = checkForUpdate(extensionId, explicitUpdateUrl) ?: return null
        val tempFile = downloadUpdate(updateInfo.codebaseUrl)
        return try {
            updateExtensionFromFile(extensionId, tempFile)
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    /**
     * Checks for updates across all active extensions.
     */
    fun checkForUpdatesForAllExtensions() {
        val activeExts = registry.getAllActiveExtensions()
        for (ext in activeExts) {
            ioScope.launch {
                try {
                    checkAndApplyUpdate(ext.id)
                } catch (_: Exception) {
                    // Non-fatal per-extension update check failure
                }
            }
        }
    }

    /**
     * Performs rollback of a failed transaction.
     */
    fun rollbackUpdate(transaction: ExtensionUpdateTransaction): Boolean {
        return try {
            transaction.backupDir?.let { bDir ->
                if (bDir.exists() && transaction.targetDir != null) {
                    val tDir = transaction.targetDir!!
                    if (tDir.exists()) tDir.deleteRecursively()
                    bDir.copyRecursively(tDir, overwrite = true)
                    bDir.deleteRecursively()
                }
            }
            transaction.transition(UpdateTransactionState.ROLLED_BACK)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Crash recovery & reconciliation routine called on startup.
     * Removes stale staging directories, dangling temporary download files,
     * and ensures filesystem consistency.
     */
    fun reconcileAndRecoverCrashState() {
        try {
            val cacheDir = context.cacheDir ?: return
            val staleFiles = cacheDir.listFiles { f ->
                f.name.startsWith("ext_staging_") ||
                        f.name.startsWith("ext_backup_") ||
                        f.name.startsWith("ext_update_temp_")
            } ?: emptyArray()

            for (file in staleFiles) {
                try {
                    if (file.isDirectory) file.deleteRecursively() else file.delete()
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    private fun fetchRemoteManifest(updateUrl: String): String {
        val maxManifestBytes = 2L * 1024L * 1024L
        var url = ExtensionNetworkSecurity.validateUpdateUrl(updateUrl)
        var redirects = 0
        while (true) {
            val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 10_000
                requestMethod = "GET"
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("Accept", "text/xml, application/xml, application/json")
            }
            try {
                val status = conn.responseCode
                if (status in 300..399) {
                    val location = conn.getHeaderField("Location")
                        ?: throw ExtensionUpdateError.NetworkFailed(url.toString(), "Redirect missing Location")
                    url = ExtensionNetworkSecurity.resolveRedirect(url, location, redirects++)
                    continue
                }
                if (status != java.net.HttpURLConnection.HTTP_OK) {
                    throw ExtensionUpdateError.NetworkFailed(url.toString(), "HTTP $status")
                }
                if (conn.contentLengthLong > maxManifestBytes) {
                    throw ExtensionUpdateError.NetworkFailed(url.toString(), "Update manifest exceeds size limit")
                }
                val out = java.io.ByteArrayOutputStream()
                conn.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > maxManifestBytes) {
                            throw ExtensionUpdateError.NetworkFailed(url.toString(), "Update manifest exceeds size limit")
                        }
                        out.write(buffer, 0, read)
                    }
                }
                return out.toString(Charsets.UTF_8.name())
            } finally {
                conn.disconnect()
            }
        }
    }
}
