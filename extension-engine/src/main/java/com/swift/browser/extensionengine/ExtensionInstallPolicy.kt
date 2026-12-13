package com.swift.browser.extensionengine

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Canonical Chromium / Kiwi Browser Extension Installing & Blocking Policy Engine.
 *
 * Implements:
 * - Supported Chromium milestone compatibility (`minimum_chrome_version`)
 * - Unsupported Chromium package type blocking (`theme`, legacy `app`, `shared_module`, `nacl_modules`, `plugins`, ChromeOS system/login extensions)
 * - Malware / incompatible extension ID blocklist & management policy rules
 * - Corrupted package quarantine state & repair eligibility
 * - Update permission-escalation detection (`CrxInstaller::CheckPermissions`)
 * - Off-store / Developer Mode / Web Store status mapping (`webstorePrivate.ExtensionInstallStatus`)
 */
object ExtensionInstallPolicy {

    const val CHROMIUM_MILESTONE_VERSION = "134.0.6998.89"
    const val CHROMIUM_USER_AGENT_MILESTONE = "134"
    private const val PREFS_NAME = "swift_extension_install_policy"
    private const val KEY_BLACKLISTED_IDS = "blacklisted_ids"
    private const val KEY_POLICY_BLOCKED_IDS = "policy_blocked_ids"
    private const val KEY_POLICY_ALLOWED_IDS = "policy_allowed_ids"
    private const val KEY_CORRUPTED_IDS = "corrupted_ids"
    private const val KEY_REQUIRE_DEV_MODE_UNSIGNED_CRX_URL = "require_dev_mode_unsigned_url"
    private const val KEY_LAST_ESCALATION_PREFIX = "perm_escalation_"
    private const val KEY_STARTUP_STAGE_PREFIX = "startup_stage_"
    private const val KEY_STARTUP_TS_PREFIX = "startup_ts_"
    private const val KEY_QUARANTINE_REASON_PREFIX = "quarantine_reason_"

    enum class InstallSource {
        CHROME_WEB_STORE,
        EDGE_ADDONS,
        DIRECT_CRX_URL,
        LOCAL_ARCHIVE,
        DEVELOPER_UNPACKED,
        EXTENSION_UPDATE
    }

    enum class WebStoreStatus(val wireValue: String, val installResult: String) {
        INSTALLABLE("installable", ""),
        ENABLED("enabled", "already_installed"),
        DISABLED("disabled", "already_installed"),
        BLACKLISTED("blacklisted", "blacklisted"),
        BLOCKED_BY_POLICY("blocked_by_policy", "blocked_by_policy"),
        CORRUPTED("corrupted", "install_error"),
        DEPRECATED_MANIFEST_VERSION("deprecated_manifest_version", "manifest_error"),
        UNSUPPORTED_EXTENSION_TYPE("blocked_by_policy", "unsupported_extension_type"),
        MISSING_DEPENDENCIES("blocked_by_policy", "missing_dependencies")
    }

    data class PolicyDecision(
        val allowed: Boolean,
        val status: WebStoreStatus = WebStoreStatus.INSTALLABLE,
        val reason: String = "",
        val error: ExtensionError? = null
    )

    private val BUILTIN_BLOCKLIST: Map<String, String> = mapOf(
        "ahfgeienlihckogmohjhadlkjgocpleb" to "Chrome Web Store built-in application ID cannot be installed as an extension",
        "pkedcjkdefgpdelpbcmbmeomcjbeemfm" to "Chrome Media Router component extension is system-managed",
        "nkeimhogjdpnpccoofpliimaahmaaome" to "Chromium Hangouts internal component is blocked",
        "temp_malicious_blocked_ext" to "Blocked extension signature"
    )

    private val BANNED_PRIVILEGED_PERMISSIONS: Set<String> = setOf(
        "nativeMessaging",
        "enterprise.deviceAttributes",
        "enterprise.platformKeys",
        "fileBrowserHandler",
        "fileSystemProvider",
        "vpnProvider",
        "certificateProvider",
        "terminalPrivate",
        "crashReportPrivate"
    )

    private val HIGH_PRIVILEGE_ESCALATION_PERMISSIONS: Set<String> = setOf(
        "<all_urls>",
        "*://*/*",
        "http://*/*",
        "https://*/*",
        "cookies",
        "webRequest",
        "webRequestBlocking",
        "declarativeNetRequest",
        "debugger",
        "history",
        "bookmarks",
        "management",
        "downloads",
        "tabs",
        "proxy",
        "privacy",
        "clipboardRead",
        "geolocation"
    )

    private val WINDOWS_RESERVED_BASENAMES = setOf(
        "con", "prn", "aux", "nul", "clock$",
        "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
        "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"
    )

    fun isReservedOsFilename(segment: String): Boolean {
        val base = segment.trim().substringBefore('.').lowercase(Locale.ROOT)
        return base in WINDOWS_RESERVED_BASENAMES
    }

    fun isJunkOrMetadataArtifact(relativePath: String): Boolean {
        val norm = relativePath.replace('\\', '/').trimStart('/')
        if (norm == "__MACOSX" || norm.startsWith("__MACOSX/")) return true
        val fileName = norm.substringAfterLast('/')
        return fileName.equals(".DS_Store", ignoreCase = true) ||
            fileName.equals("Thumbs.db", ignoreCase = true) ||
            fileName.equals("desktop.ini", ignoreCase = true)
    }

    fun validateManifestPackageTypeAndCompat(root: JSONObject): ExtensionError.ManifestError? {
        if (root.has("theme")) {
            return ExtensionError.ManifestError.UnsupportedExtensionType(
                "theme",
                "Chrome themes are not supported on Swift Browser"
            )
        }
        if (root.has("app")) {
            return ExtensionError.ManifestError.UnsupportedExtensionType(
                "legacy_chrome_app",
                "Legacy Chrome Apps (hosted/packaged platform apps) are deprecated and blocked"
            )
        }
        if (root.has("export")) {
            return ExtensionError.ManifestError.UnsupportedExtensionType(
                "shared_module",
                "Chrome shared_module packages cannot be installed standalone"
            )
        }
        if (root.has("import")) {
            val imports = root.optJSONArray("import")
            if (imports != null && imports.length() > 0) {
                val depId = imports.optJSONObject(0)?.optString("id", "").orEmpty().ifBlank { "shared_module" }
                return ExtensionError.ManifestError.MissingDependency(depId)
            }
        }
        if (root.has("chromeos_system_extension") || root.optBoolean("login_screen_extension", false)) {
            return ExtensionError.ManifestError.UnsupportedExtensionType(
                "chromeos_system_extension",
                "ChromeOS system and login-screen extensions are not supported on Android"
            )
        }
        val bg = root.optJSONObject("background")
        if (bg?.has("login_screen_extension") == true) {
            return ExtensionError.ManifestError.UnsupportedExtensionType(
                "login_screen_extension",
                "Login screen extensions are only supported on ChromeOS"
            )
        }
        if (root.has("nacl_modules") || root.has("plugins")) {
            return ExtensionError.ManifestError.UnsupportedExtensionType(
                "npapi_or_nacl",
                "NPAPI plugins and Native Client (NaCl) modules are deprecated and blocked"
            )
        }

        if (root.has("minimum_chrome_version")) {
            val rawMin = root.opt("minimum_chrome_version")
            if (rawMin !is String) {
                return ExtensionError.ManifestError.InvalidFieldType(
                    "minimum_chrome_version",
                    "String",
                    rawMin?.toString() ?: "null"
                )
            }
            val minVersion = rawMin.trim()
            if (minVersion.isNotEmpty()) {
                if (!ExtensionVersionComparator.isValidVersion(minVersion)) {
                    return ExtensionError.ManifestError.InvalidVersionFormat(minVersion)
                }
                if (ExtensionVersionComparator.compareVersions(minVersion, CHROMIUM_MILESTONE_VERSION) > 0) {
                    return ExtensionError.ManifestError.IncompatibleChromeVersion(
                        requiredVersion = minVersion,
                        currentVersion = CHROMIUM_MILESTONE_VERSION
                    )
                }
            }
        }
        return null
    }

    fun evaluatePreInstallPolicy(
        context: Context,
        extensionId: String,
        source: InstallSource,
        isDeveloperModeEnabled: Boolean = false,
        manifestJson: String? = null
    ): PolicyDecision {
        val cleanId = extensionId.trim().lowercase(Locale.ROOT)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val builtinReason = BUILTIN_BLOCKLIST[cleanId]
        if (builtinReason != null) {
            return PolicyDecision(
                allowed = false,
                status = WebStoreStatus.BLACKLISTED,
                reason = builtinReason,
                error = ExtensionError.InstallerError.Blacklisted(cleanId, builtinReason)
            )
        }
        val dynamicBlacklist = prefs.getStringSet(KEY_BLACKLISTED_IDS, emptySet()).orEmpty()
        if (cleanId in dynamicBlacklist) {
            val reason = "Extension '$cleanId' is listed on the blocklist"
            return PolicyDecision(
                allowed = false,
                status = WebStoreStatus.BLACKLISTED,
                reason = reason,
                error = ExtensionError.InstallerError.Blacklisted(cleanId, reason)
            )
        }

        val allowlist = prefs.getStringSet(KEY_POLICY_ALLOWED_IDS, emptySet()).orEmpty()
        val blocklist = prefs.getStringSet(KEY_POLICY_BLOCKED_IDS, emptySet()).orEmpty()
        if ("*" in blocklist && cleanId !in allowlist) {
            val reason = "Extensions are blocked by browser management policy"
            return PolicyDecision(
                allowed = false,
                status = WebStoreStatus.BLOCKED_BY_POLICY,
                reason = reason,
                error = ExtensionError.InstallerError.BlockedByPolicy(reason, WebStoreStatus.BLOCKED_BY_POLICY.wireValue)
            )
        }
        if (cleanId in blocklist && cleanId !in allowlist) {
            val reason = "Extension '$cleanId' is blocked by management policy"
            return PolicyDecision(
                allowed = false,
                status = WebStoreStatus.BLOCKED_BY_POLICY,
                reason = reason,
                error = ExtensionError.InstallerError.BlockedByPolicy(reason, WebStoreStatus.BLOCKED_BY_POLICY.wireValue)
            )
        }

        val requireDevForRemoteOffstore = prefs.getBoolean(KEY_REQUIRE_DEV_MODE_UNSIGNED_CRX_URL, false)
        if (requireDevForRemoteOffstore &&
            source == InstallSource.DIRECT_CRX_URL &&
            !isDeveloperModeEnabled
        ) {
            val reason = "Off-store direct package URL installs require Extension Developer Mode"
            return PolicyDecision(
                allowed = false,
                status = WebStoreStatus.BLOCKED_BY_POLICY,
                reason = reason,
                error = ExtensionError.InstallerError.DeveloperModeRequired("Direct off-store URL install")
            )
        }

        if (!manifestJson.isNullOrBlank()) {
            try {
                val root = JSONObject(manifestJson)
                val typeOrVersionErr = validateManifestPackageTypeAndCompat(root)
                if (typeOrVersionErr != null) {
                    val status = when (typeOrVersionErr) {
                        is ExtensionError.ManifestError.UnsupportedExtensionType -> WebStoreStatus.UNSUPPORTED_EXTENSION_TYPE
                        is ExtensionError.ManifestError.MissingDependency -> WebStoreStatus.MISSING_DEPENDENCIES
                        else -> WebStoreStatus.BLOCKED_BY_POLICY
                    }
                    return PolicyDecision(
                        allowed = false,
                        status = status,
                        reason = typeOrVersionErr.message,
                        error = typeOrVersionErr
                    )
                }
                val mv = root.opt("manifest_version") as? Int
                if (mv != null && mv != 2 && mv != 3) {
                    val err = ExtensionError.ManifestError.UnsupportedVersion(mv)
                    return PolicyDecision(
                        allowed = false,
                        status = WebStoreStatus.DEPRECATED_MANIFEST_VERSION,
                        reason = err.message,
                        error = err
                    )
                }
            } catch (_: Exception) {
            }
        }

        return PolicyDecision(allowed = true, status = WebStoreStatus.INSTALLABLE)
    }

    fun validateStagedExtensionPolicy(
        context: Context,
        parsed: ParsedExtension,
        stagingRoot: File,
        isCrxSigned: Boolean
    ) {
        val preDecision = evaluatePreInstallPolicy(
            context = context,
            extensionId = parsed.id,
            source = if (isCrxSigned) InstallSource.CHROME_WEB_STORE else InstallSource.LOCAL_ARCHIVE
        )
        if (!preDecision.allowed) {
            throw preDecision.error
                ?: ExtensionError.InstallerError.BlockedByPolicy(preDecision.reason, preDecision.status.wireValue)
        }

        val rawUpdateUrl = runCatching {
            JSONObject(parsed.manifestJson).optString("update_url", "").trim()
        }.getOrDefault("")
        if (rawUpdateUrl.isNotEmpty()) {
            try {
                ExtensionNetworkSecurity.validateUpdateUrl(rawUpdateUrl, allowLocalDebug = !isCrxSigned)
            } catch (e: Exception) {
                throw ExtensionError.ManifestError.SecurityPolicyViolation(
                    "Invalid update_url '$rawUpdateUrl': ${e.message}"
                )
            }
        }

        val usesMsgPlaceholder = parsed.name.contains("__MSG_") ||
            parsed.shortName.contains("__MSG_") ||
            parsed.description.contains("__MSG_")
        if (usesMsgPlaceholder && parsed.defaultLocale.isBlank()) {
            throw ExtensionError.ManifestError.LocaleError(
                "",
                "Localization placeholder (__MSG_) used in manifest.json without declaring default_locale"
            )
        }
        if (parsed.defaultLocale.isNotBlank()) {
            val localesDir = File(stagingRoot, "_locales")
            val defaultMessages = ExtensionLocaleResolver.findMessagesFile(stagingRoot, parsed.defaultLocale)
            val hasExactOrCaseMatch = localesDir.isDirectory && defaultMessages != null && defaultMessages.isFile
            if (!hasExactOrCaseMatch) {
                throw ExtensionError.ManifestError.LocaleError(
                    parsed.defaultLocale,
                    "Default locale directory '_locales/${parsed.defaultLocale}/messages.json' is missing"
                )
            }
            try {
                JSONObject(ExtensionLocaleResolver.stripUtf8Bom(defaultMessages!!.readText(Charsets.UTF_8)))
            } catch (e: Exception) {
                throw ExtensionError.ManifestError.LocaleError(
                    parsed.defaultLocale,
                    "Invalid JSON in '_locales/${parsed.defaultLocale}/messages.json': ${e.message}"
                )
            }
        }

        val unsupportedPrivate = parsed.permissions.filter { it in BANNED_PRIVILEGED_PERMISSIONS }
        if (unsupportedPrivate.isNotEmpty()) {
            android.util.Log.w(
                "ExtensionInstallPolicy",
                "Extension ${parsed.id} declares restricted Chromium APIs not available on Android: $unsupportedPrivate"
            )
        }
    }

    fun getNewlyAddedPrivilegedPermissions(
        previous: ParsedExtension?,
        candidate: ParsedExtension
    ): List<String> {
        if (previous == null) return emptyList()
        val oldSet = (previous.permissions + previous.hostPermissions)
            .map { it.trim().lowercase(Locale.ROOT) }
            .toSet()
        val newAll = (candidate.permissions + candidate.hostPermissions).map { it.trim() }
        return newAll.filter { perm ->
            val lower = perm.lowercase(Locale.ROOT)
            lower !in oldSet && (
                lower in HIGH_PRIVILEGE_ESCALATION_PERMISSIONS.map { it.lowercase(Locale.ROOT) } ||
                    perm.contains("://")
                )
        }.distinct()
    }

    fun getWebStoreStatus(
        context: Context,
        extensionId: String,
        installedExtension: ParsedExtension?
    ): WebStoreStatus {
        val cleanId = extensionId.trim().lowercase(Locale.ROOT)
        if (cleanId in BUILTIN_BLOCKLIST || isBlacklisted(context, cleanId)) {
            return WebStoreStatus.BLACKLISTED
        }
        val policy = evaluatePreInstallPolicy(context, cleanId, InstallSource.CHROME_WEB_STORE)
        if (!policy.allowed) {
            return policy.status
        }
        if (isCorrupted(context, cleanId)) {
            return WebStoreStatus.CORRUPTED
        }
        if (installedExtension != null) {
            return if (installedExtension.isEnabled) WebStoreStatus.ENABLED else WebStoreStatus.DISABLED
        }
        return WebStoreStatus.INSTALLABLE
    }

    fun isBlacklisted(context: Context, extensionId: String): Boolean {
        val cleanId = extensionId.trim().lowercase(Locale.ROOT)
        if (cleanId in BUILTIN_BLOCKLIST) return true
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return cleanId in prefs.getStringSet(KEY_BLACKLISTED_IDS, emptySet()).orEmpty()
    }

    fun setBlacklisted(context: Context, extensionId: String, blacklisted: Boolean) {
        updateIdSet(context, KEY_BLACKLISTED_IDS, extensionId, blacklisted)
    }

    fun setPolicyBlocked(context: Context, extensionId: String, blocked: Boolean) {
        updateIdSet(context, KEY_POLICY_BLOCKED_IDS, extensionId, blocked)
    }

    fun setPolicyAllowed(context: Context, extensionId: String, allowed: Boolean) {
        updateIdSet(context, KEY_POLICY_ALLOWED_IDS, extensionId, allowed)
    }

    fun markCorrupted(context: Context, extensionId: String, reason: String = "") {
        updateIdSet(context, KEY_CORRUPTED_IDS, extensionId, true)
        if (reason.isNotBlank()) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("corrupt_reason_${extensionId.trim().lowercase(Locale.ROOT)}", reason)
                .apply()
        }
    }

    fun clearCorrupted(context: Context, extensionId: String) {
        updateIdSet(context, KEY_CORRUPTED_IDS, extensionId, false)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove("corrupt_reason_${extensionId.trim().lowercase(Locale.ROOT)}")
            .apply()
    }

    fun isCorrupted(context: Context, extensionId: String): Boolean {
        val cleanId = extensionId.trim().lowercase(Locale.ROOT)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return cleanId in prefs.getStringSet(KEY_CORRUPTED_IDS, emptySet()).orEmpty()
    }

    fun setRequireDeveloperModeForRemoteCrx(context: Context, required: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_REQUIRE_DEV_MODE_UNSIGNED_CRX_URL, required)
            .apply()
    }

    fun recordPermissionEscalation(context: Context, extensionId: String, addedPermissions: List<String>) {
        val cleanId = extensionId.trim().lowercase(Locale.ROOT)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (addedPermissions.isEmpty()) {
            prefs.edit().remove("$KEY_LAST_ESCALATION_PREFIX$cleanId").apply()
        } else {
            prefs.edit().putString("$KEY_LAST_ESCALATION_PREFIX$cleanId", addedPermissions.joinToString(",")).apply()
        }
    }

    fun getLastPermissionEscalation(context: Context, extensionId: String): List<String> {
        val cleanId = extensionId.trim().lowercase(Locale.ROOT)
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("$KEY_LAST_ESCALATION_PREFIX$cleanId", "")
            .orEmpty()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun markStartupAttempt(context: Context, extensionId: String, stage: String = "INSTALLING") {
        val cleanId = extensionId.trim().lowercase(Locale.ROOT)
        if (cleanId.isBlank()) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("$KEY_STARTUP_STAGE_PREFIX$cleanId", stage.uppercase(Locale.ROOT))
            .putLong("$KEY_STARTUP_TS_PREFIX$cleanId", System.currentTimeMillis())
            .apply()
    }

    fun clearStartupAttempt(context: Context, extensionId: String) {
        val cleanId = extensionId.trim().lowercase(Locale.ROOT)
        if (cleanId.isBlank()) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove("$KEY_STARTUP_STAGE_PREFIX$cleanId")
            .remove("$KEY_STARTUP_TS_PREFIX$cleanId")
            .apply()
    }

    fun getPendingStartupStage(context: Context, extensionId: String): String? {
        val cleanId = extensionId.trim().lowercase(Locale.ROOT)
        if (cleanId.isBlank()) return null
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString("$KEY_STARTUP_STAGE_PREFIX$cleanId", null)?.takeIf { it.isNotBlank() }
    }

    fun getPendingStartupTimestamp(context: Context, extensionId: String): Long {
        val cleanId = extensionId.trim().lowercase(Locale.ROOT)
        if (cleanId.isBlank()) return 0L
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong("$KEY_STARTUP_TS_PREFIX$cleanId", 0L)
    }

    fun isInStartupAttempt(context: Context, extensionId: String): Boolean {
        val stage = getPendingStartupStage(context, extensionId) ?: return false
        return stage == "INSTALLING" || stage == "STARTING"
    }

    fun recordQuarantineReason(context: Context, extensionId: String, reason: String) {
        val cleanId = extensionId.trim().lowercase(Locale.ROOT)
        if (cleanId.isBlank()) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("$KEY_QUARANTINE_REASON_PREFIX$cleanId", reason)
            .apply()
    }

    fun getQuarantineReason(context: Context, extensionId: String): String? {
        val cleanId = extensionId.trim().lowercase(Locale.ROOT)
        if (cleanId.isBlank()) return null
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("$KEY_QUARANTINE_REASON_PREFIX$cleanId", null)
            ?.takeIf { it.isNotBlank() }
    }

    fun clearQuarantineReason(context: Context, extensionId: String) {
        val cleanId = extensionId.trim().lowercase(Locale.ROOT)
        if (cleanId.isBlank()) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove("$KEY_QUARANTINE_REASON_PREFIX$cleanId")
            .apply()
    }

    private fun updateIdSet(context: Context, key: String, extensionId: String, add: Boolean) {
        val cleanId = extensionId.trim().lowercase(Locale.ROOT)
        if (cleanId.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = prefs.getStringSet(key, emptySet()).orEmpty().toMutableSet()
        if (add) current.add(cleanId) else current.remove(cleanId)
        prefs.edit().putStringSet(key, current).apply()
    }
}
