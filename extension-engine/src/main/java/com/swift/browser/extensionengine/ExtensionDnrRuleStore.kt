package com.swift.browser.extensionengine

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

/**
 * Unified, atomic, thread-safe, persistent DNR rule store and snapshot compiler.
 * Guarantees transactional dynamic rule persistence across restarts and publishes
 * immutable snapshots (`DnrRuleSnapshot`) with compiled matchers.
 */
class ExtensionDnrRuleStore(private val context: Context? = null) {
    private val ruleStore = ConcurrentHashMap<String, ExtensionRulesBundle>()
    private val snapshots = ConcurrentHashMap<String, DnrRuleSnapshot>()

    companion object {
        const val MAX_DYNAMIC_RULES = 5000
        const val MAX_SESSION_RULES = 5000
        const val MAX_REGEX_RULES = 1000
        private const val DYNAMIC_RULES_PREFS = "orion_dnr_dynamic_rules_v1"
        private const val DYNAMIC_RULES_DIR = "orion_dnr_dynamic"
        private const val ENABLED_RULESETS_PREFS = "orion_dnr_enabled_rulesets_v1"
    }

    init {
        loadPersistedDynamicRules()
    }

    internal fun loadPersistedEnabledRulesets(extensionId: String): Set<String>? {
        if (context == null) return null
        return try {
            val prefs = context.getSharedPreferences(ENABLED_RULESETS_PREFS, Context.MODE_PRIVATE)
            prefs.getStringSet(extensionId.lowercase(), null)
        } catch (e: Exception) {
            null
        }
    }

    fun hasEnabledRulesetOverride(extensionId: String): Boolean {
        if (context == null) return false
        return try {
            context.getSharedPreferences(ENABLED_RULESETS_PREFS, Context.MODE_PRIVATE)
                .contains(extensionId.lowercase().trim())
        } catch (_: Throwable) {
            false
        }
    }

    private fun persistEnabledRulesets(extensionId: String, enabledIds: Set<String>) {
        if (context == null) return
        try {
            val prefs = context.getSharedPreferences(ENABLED_RULESETS_PREFS, Context.MODE_PRIVATE)
            prefs.edit().putStringSet(extensionId.lowercase(), enabledIds).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun dynamicRulesFile(extensionId: String): File? {
        val ctx = context ?: return null
        val dir = File(ctx.filesDir, DYNAMIC_RULES_DIR)
        if (!dir.exists()) dir.mkdirs()
        val safeName = extensionId.lowercase().trim().replace(Regex("[^a-z0-9_-]"), "_")
        if (safeName.isBlank()) return null
        return File(dir, "$safeName.json")
    }

    /**
     * Loads dynamic rules from atomic per-extension JSON files on initialization,
     * migrating any legacy SharedPreferences entries once.
     */
    private fun loadPersistedDynamicRules() {
        val ctx = context ?: return
        try {
            val dir = File(ctx.filesDir, DYNAMIC_RULES_DIR)
            if (dir.exists() && dir.isDirectory) {
                dir.listFiles()?.forEach { file ->
                    if (!file.isFile || !file.name.endsWith(".json")) return@forEach
                    val extId = file.name.removeSuffix(".json").lowercase()
                    try {
                        val jsonStr = file.readText(Charsets.UTF_8)
                        if (jsonStr.isNotBlank()) {
                            val rulesList = parseRulesJson(jsonStr)
                            val bundle = ruleStore[extId] ?: ExtensionRulesBundle()
                            val updated = bundle.copy(dynamicRules = rulesList)
                            ruleStore[extId] = updated
                            publishSnapshot(extId, updated)
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }

            // Migrate legacy SharedPreferences dynamic rules if any remain.
            val prefs = ctx.getSharedPreferences(DYNAMIC_RULES_PREFS, Context.MODE_PRIVATE)
            val allEntries = prefs.all
            if (allEntries.isNotEmpty()) {
                val editor = prefs.edit()
                for ((rawExtId, jsonStr) in allEntries) {
                    val cleanId = rawExtId.lowercase().trim()
                    if (jsonStr is String && jsonStr.isNotBlank() && !ruleStore.containsKey(cleanId)) {
                        try {
                            val rulesList = parseRulesJson(jsonStr)
                            val bundle = ruleStore[cleanId] ?: ExtensionRulesBundle()
                            val updated = bundle.copy(dynamicRules = rulesList)
                            ruleStore[cleanId] = updated
                            persistDynamicRules(cleanId, rulesList)
                            publishSnapshot(cleanId, updated)
                        } catch (e: Exception) {
                            e.printStackTrace()
                        }
                    }
                    editor.remove(rawExtId)
                }
                editor.apply()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Persists dynamic rules atomically for an extension off SharedPreferences QueuedWork.
     */
    private fun persistDynamicRules(extensionId: String, rules: List<DnrRule>) {
        val target = dynamicRulesFile(extensionId) ?: return
        try {
            if (rules.isEmpty()) {
                if (target.exists()) target.delete()
                return
            }
            val jsonArr = JSONArray()
            rules.forEach { rule ->
                jsonArr.put(ruleToJson(rule))
            }
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(jsonArr.toString(), Charsets.UTF_8)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(jsonArr.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun removePersistedDynamicRules(extensionId: String) {
        val ctx = context ?: return
        try {
            dynamicRulesFile(extensionId)?.let { if (it.exists()) it.delete() }
            val prefs = ctx.getSharedPreferences(DYNAMIC_RULES_PREFS, Context.MODE_PRIVATE)
            val cleanId = extensionId.lowercase().trim()
            if (prefs.contains(cleanId)) {
                prefs.edit().remove(cleanId).apply()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Atomically updates dynamic rules for an extension.
     */
    @Synchronized
    fun updateDynamicRules(
        extensionId: String,
        removeRuleIds: Set<Int>,
        addRules: List<DnrRule>
    ): List<DnrRule> {
        val cleanExtId = extensionId.lowercase().trim()
        val currentBundle = ruleStore[cleanExtId] ?: ExtensionRulesBundle()

        // 1. Snapshot and filter out removals
        val workingList = currentBundle.dynamicRules.filterNot { removeRuleIds.contains(it.id) }.toMutableList()

        // 2. Validate and add all new rules atomically
        for (newRule in addRules) {
            validateRule(newRule)
            if (workingList.any { it.id == newRule.id }) {
                throw IllegalArgumentException("DNR_RULE_DUPLICATE: Duplicate dynamic rule ID ${newRule.id}")
            }
            workingList.add(newRule)
        }

        // 3. Validate constraints
        if (workingList.size > MAX_DYNAMIC_RULES) {
            throw IllegalStateException("DNR_RULE_LIMIT_EXCEEDED: Dynamic rules limit of $MAX_DYNAMIC_RULES exceeded (found ${workingList.size})")
        }

        val regexCount = workingList.count { it.condition.regexFilter != null }
        if (regexCount > MAX_REGEX_RULES) {
            throw IllegalStateException("DNR_REGEX_LIMIT_EXCEEDED: Regex rules limit of $MAX_REGEX_RULES exceeded (found $regexCount)")
        }

        // 4. Commit atomic snapshot & persist
        val updatedBundle = currentBundle.copy(dynamicRules = workingList.toList())
        ruleStore[cleanExtId] = updatedBundle
        persistDynamicRules(cleanExtId, updatedBundle.dynamicRules)
        publishSnapshot(cleanExtId, updatedBundle)

        return updatedBundle.dynamicRules
    }

    /**
     * Atomically updates session rules for an extension.
     */
    @Synchronized
    fun updateSessionRules(
        extensionId: String,
        removeRuleIds: Set<Int>,
        addRules: List<DnrRule>
    ): List<DnrRule> {
        val cleanExtId = extensionId.lowercase().trim()
        val currentBundle = ruleStore[cleanExtId] ?: ExtensionRulesBundle()

        // 1. Snapshot and filter out removals
        val workingList = currentBundle.sessionRules.filterNot { removeRuleIds.contains(it.id) }.toMutableList()

        // 2. Validate and add all new rules atomically
        for (newRule in addRules) {
            validateRule(newRule)
            if (workingList.any { it.id == newRule.id }) {
                throw IllegalArgumentException("DNR_RULE_DUPLICATE: Duplicate session rule ID ${newRule.id}")
            }
            workingList.add(newRule)
        }

        // 3. Validate constraints
        if (workingList.size > MAX_SESSION_RULES) {
            throw IllegalStateException("DNR_RULE_LIMIT_EXCEEDED: Session rules limit of $MAX_SESSION_RULES exceeded (found ${workingList.size})")
        }

        val regexCount = workingList.count { it.condition.regexFilter != null }
        if (regexCount > MAX_REGEX_RULES) {
            throw IllegalStateException("DNR_REGEX_LIMIT_EXCEEDED: Regex rules limit of $MAX_REGEX_RULES exceeded (found $regexCount)")
        }

        // 4. Commit atomic snapshot (session rules are not saved to disk)
        val updatedBundle = currentBundle.copy(sessionRules = workingList.toList())
        ruleStore[cleanExtId] = updatedBundle
        publishSnapshot(cleanExtId, updatedBundle)

        return updatedBundle.sessionRules
    }

    private val NESTED_QUANTIFIER_PATTERN = Pattern.compile("(\\([^)]+\\)[*+?])[*+?]")

    /**
     * Registers a static ruleset for an extension, respecting persisted enable/disable overrides.
     */
    @Synchronized
    fun registerStaticRuleset(
        extensionId: String,
        rulesetId: String,
        enabledByDefault: Boolean,
        rules: List<DnrRule>
    ) {
        registerStaticRulesets(
            extensionId = extensionId,
            rulesets = mapOf(rulesetId to (enabledByDefault to rules))
        )
    }

    /**
     * Atomically registers multiple static rulesets for an extension, building a single snapshot.
     */
    @Synchronized
    fun registerStaticRulesets(
        extensionId: String,
        rulesets: Map<String, Pair<Boolean, List<DnrRule>>>
    ) {
        if (rulesets.isEmpty()) return
        val cleanExtId = extensionId.lowercase().trim()
        val persisted = loadPersistedEnabledRulesets(cleanExtId)
        val currentBundle = ruleStore[cleanExtId] ?: ExtensionRulesBundle()
        val updatedMap = currentBundle.staticRulesets.toMutableMap()

        for ((rulesetId, pair) in rulesets) {
            val (enabledByDefault, rawRules) = pair
            val validRules = ArrayList<DnrRule>(rawRules.size)
            for (r in rawRules) {
                try {
                    validateRule(r)
                    validRules.add(r)
                } catch (_: Exception) {}
            }
            val isEnabled = persisted?.contains(rulesetId) ?: enabledByDefault
            updatedMap[rulesetId] = isEnabled to validRules
        }

        val updatedBundle = currentBundle.copy(staticRulesets = updatedMap)
        ruleStore[cleanExtId] = updatedBundle
        publishSnapshot(cleanExtId, updatedBundle)
    }

    /**
     * Updates the enabled state of static rulesets for an extension.
     */
    @Synchronized
    fun updateEnabledRulesets(
        extensionId: String,
        enableRulesetIds: Set<String>,
        disableRulesetIds: Set<String>
    ): Set<String> {
        val cleanExtId = extensionId.lowercase().trim()
        val currentBundle = ruleStore[cleanExtId] ?: ExtensionRulesBundle()
        val unknownEnable = enableRulesetIds - currentBundle.staticRulesets.keys
        val unknownDisable = disableRulesetIds - currentBundle.staticRulesets.keys
        if (unknownEnable.isNotEmpty() || unknownDisable.isNotEmpty()) {
            throw IllegalArgumentException(
                "Unknown ruleset IDs: ${(unknownEnable + unknownDisable).sorted().joinToString(", ")}"
            )
        }
        if (enableRulesetIds.intersect(disableRulesetIds).isNotEmpty()) {
            throw IllegalArgumentException("A ruleset cannot be enabled and disabled in the same request")
        }
        val updatedMap = currentBundle.staticRulesets.toMutableMap()

        for ((id, pair) in currentBundle.staticRulesets) {
            val shouldEnable = if (enableRulesetIds.contains(id)) {
                true
            } else if (disableRulesetIds.contains(id)) {
                false
            } else {
                pair.first
            }
            updatedMap[id] = shouldEnable to pair.second
        }

        val updatedBundle = currentBundle.copy(staticRulesets = updatedMap)
        ruleStore[cleanExtId] = updatedBundle

        val enabledIds = updatedMap.filter { it.value.first }.keys
        persistEnabledRulesets(cleanExtId, enabledIds)
        publishSnapshot(cleanExtId, updatedBundle)
        return enabledIds
    }

    fun getEnabledRulesetIds(extensionId: String): Set<String> {
        val cleanExtId = extensionId.lowercase().trim()
        val currentBundle = ruleStore[cleanExtId] ?: return emptySet()
        return currentBundle.staticRulesets.filter { it.value.first }.keys
    }

    fun getEnabledStaticRuleCount(extensionId: String): Int {
        val cleanExtId = extensionId.lowercase().trim()
        val currentBundle = ruleStore[cleanExtId] ?: return 0
        var total = 0
        for ((_, pair) in currentBundle.staticRulesets) {
            if (pair.first) total += pair.second.size
        }
        return total
    }

    fun isStaticRulesetPopulated(extensionId: String, rulesetId: String): Boolean {
        val cleanExtId = extensionId.lowercase().trim()
        val pair = ruleStore[cleanExtId]?.staticRulesets?.get(rulesetId) ?: return false
        return pair.second.isNotEmpty()
    }

    @Synchronized
    fun populateStaticRuleset(extensionId: String, rulesetId: String, rawRules: List<DnrRule>) {
        val cleanExtId = extensionId.lowercase().trim()
        val currentBundle = ruleStore[cleanExtId] ?: return
        val existing = currentBundle.staticRulesets[rulesetId] ?: return
        val validRules = ArrayList<DnrRule>(rawRules.size)
        for (r in rawRules) {
            try {
                validateRule(r)
                validRules.add(r)
            } catch (_: Exception) {}
        }
        val updatedMap = currentBundle.staticRulesets.toMutableMap()
        updatedMap[rulesetId] = existing.first to validRules
        val updatedBundle = currentBundle.copy(staticRulesets = updatedMap)
        ruleStore[cleanExtId] = updatedBundle
        if (existing.first) {
            publishSnapshot(cleanExtId, updatedBundle)
        }
    }

    @Synchronized
    fun unloadDisabledStaticRulesets(extensionId: String, rulesetIds: Set<String>) {
        if (rulesetIds.isEmpty()) return
        val cleanExtId = extensionId.lowercase().trim()
        val currentBundle = ruleStore[cleanExtId] ?: return
        var changed = false
        val updatedMap = currentBundle.staticRulesets.toMutableMap()
        for (id in rulesetIds) {
            val existing = updatedMap[id] ?: continue
            if (!existing.first && existing.second.isNotEmpty()) {
                updatedMap[id] = false to emptyList()
                changed = true
            }
        }
        if (changed) {
            ruleStore[cleanExtId] = currentBundle.copy(staticRulesets = updatedMap)
        }
    }

    fun getDynamicRules(extensionId: String): List<DnrRule> {
        val cleanExtId = extensionId.lowercase().trim()
        return ruleStore[cleanExtId]?.dynamicRules ?: emptyList()
    }

    fun getSessionRules(extensionId: String): List<DnrRule> {
        val cleanExtId = extensionId.lowercase().trim()
        return ruleStore[cleanExtId]?.sessionRules ?: emptyList()
    }

    fun getBundle(extensionId: String): ExtensionRulesBundle {
        val cleanExtId = extensionId.lowercase().trim()
        return ruleStore[cleanExtId] ?: ExtensionRulesBundle()
    }

    fun getSnapshot(extensionId: String): DnrRuleSnapshot? {
        val cleanExtId = extensionId.lowercase().trim()
        return snapshots[cleanExtId]
    }

    fun getAllSnapshots(): List<DnrRuleSnapshot> {
        return snapshots.values.toList()
    }

    /**
     * Temporarily remove an extension from the active matcher without deleting persisted rules.
     * For disk-backed static rulesets, [unloadStaticRules] clears parsed rule lists from RAM while
     * preserving ruleset metadata so re-enabling reloads cleanly from disk.
     */
    @Synchronized
    fun deactivateExtension(extensionId: String, unloadStaticRules: Boolean = false) {
        val cleanExtId = extensionId.lowercase().trim()
        snapshots.remove(cleanExtId)
        if (unloadStaticRules) {
            val bundle = ruleStore[cleanExtId]
            if (bundle != null && bundle.staticRulesets.isNotEmpty()) {
                val unloadedStatic = bundle.staticRulesets.mapValues { (_, pair) ->
                    pair.first to emptyList<DnrRule>()
                }
                ruleStore[cleanExtId] = bundle.copy(staticRulesets = unloadedStatic)
            }
        }
    }

    fun hasStaticRulesetsLoaded(extensionId: String): Boolean {
        val cleanExtId = extensionId.lowercase().trim()
        return ruleStore[cleanExtId]?.staticRulesets?.values?.any { it.second.isNotEmpty() } == true
    }

    /** Rebuild an active snapshot after an extension has been enabled. */
    @Synchronized
    fun reactivateExtension(extensionId: String) {
        val cleanExtId = extensionId.lowercase().trim()
        ruleStore[cleanExtId]?.let { publishSnapshot(cleanExtId, it) }
    }

    @Synchronized
    fun clearExtension(extensionId: String) {
        val cleanExtId = extensionId.lowercase().trim()
        ruleStore.remove(cleanExtId)
        snapshots.remove(cleanExtId)
        removePersistedDynamicRules(cleanExtId)
        val ctx = context
        if (ctx != null) {
            runCatching {
                ctx.getSharedPreferences(ENABLED_RULESETS_PREFS, Context.MODE_PRIVATE)
                    .edit().remove(cleanExtId).apply()
            }
        }
    }

    fun clear() {
        ruleStore.clear()
        snapshots.clear()
    }

    private fun extractUrlFilterDomainInfo(filter: String?, caseSensitive: Boolean): Pair<String?, String?> {
        if (filter.isNullOrBlank() || !filter.startsWith("||")) return null to null
        val rest = filter.substring(2)
        if (rest.isEmpty()) return null to null

        var sepIdx = -1
        for (i in rest.indices) {
            val c = rest[i]
            if (c == '^' || c == '/' || c == ':' || c == '?' || c == '|') {
                sepIdx = i
                break
            }
            val isValidDomainChar = (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '.' || c == '-'
            if (!isValidDomainChar) return null to null
        }
        if (sepIdx <= 0) return null to null

        val hostCandidate = rest.substring(0, sepIdx)
        if (!hostCandidate.contains('.') || hostCandidate.startsWith('.') || hostCandidate.endsWith('.')) {
            return null to null
        }
        val lowerHost = hostCandidate.lowercase()
        val isPureDomainAnchor = !caseSensitive && rest[sepIdx] == '^' && sepIdx == rest.length - 1
        return lowerHost to (if (isPureDomainAnchor) lowerHost else null)
    }

    /**
     * Compiles and publishes an immutable rule snapshot with pre-compiled matchers.
     */
    private fun publishSnapshot(extensionId: String, bundle: ExtensionRulesBundle) {
        val compiledList = ArrayList<CompiledDnrRule>(bundle.ruleCount())

        bundle.forEachRuleWithSource { rule, source ->
            try {
                val compiledRegex = rule.condition.regexFilter?.let { reg ->
                    val flags = if (!rule.condition.isUrlFilterCaseSensitive) Pattern.CASE_INSENSITIVE else 0
                    try {
                        Pattern.compile(reg, flags)
                    } catch (_: Exception) {
                        null
                    }
                }

                val (urlIndexDomain, urlExactHost) = extractUrlFilterDomainInfo(
                    rule.condition.urlFilter,
                    rule.condition.isUrlFilterCaseSensitive
                )

                // Avoid compiling heavy java.util.regex.Pattern graphs for urlFilter rules;
                // ExtensionDnrAdapter evaluates urlFilter syntax (||, |, ^, *) via a zero-regex
                // linear matcher, cutting ART heap usage by 100-200 MB on large adblockers.
                val compiledUrlPattern: Pattern? = null

                val cleanDomains = HashSet<String>(rule.condition.domains.size + rule.condition.requestDomains.size + 2)
                rule.condition.domains.forEach { cleanDomains.add(it.lowercase().removePrefix(".")) }
                rule.condition.requestDomains.forEach { cleanDomains.add(it.lowercase().removePrefix(".")) }

                val cleanExDomains = rule.condition.excludedDomains.map { it.lowercase().removePrefix(".") }.toSet()
                val cleanInitDomains = rule.condition.initiatorDomains.map { it.lowercase().removePrefix(".") }.toSet()
                val cleanExInitDomains = rule.condition.excludedInitiatorDomains.map { it.lowercase().removePrefix(".") }.toSet()
                val resourceTypes = rule.condition.resourceTypes.map { it.lowercase() }.toSet()
                val exResourceTypes = rule.condition.excludedResourceTypes.map { it.lowercase() }.toSet()
                val requestMethods = rule.condition.requestMethods.map { it.uppercase() }.toSet()
                val exRequestMethods = rule.condition.excludedRequestMethods.map { it.uppercase() }.toSet()

                compiledList.add(
                    CompiledDnrRule(
                        rule = rule,
                        source = source,
                        extensionId = extensionId,
                        compiledRegex = compiledRegex,
                        compiledUrlFilterPattern = compiledUrlPattern,
                        urlFilterIndexDomain = urlIndexDomain,
                        urlFilterAnchoredExactHost = urlExactHost,
                        cleanDomains = cleanDomains,
                        cleanExcludedDomains = cleanExDomains,
                        cleanInitiatorDomains = cleanInitDomains,
                        cleanExcludedInitiatorDomains = cleanExInitDomains,
                        resourceTypeSet = resourceTypes,
                        excludedResourceTypeSet = exResourceTypes,
                        requestMethodSet = requestMethods,
                        excludedRequestMethodSet = exRequestMethods,
                        isRustOffloadableBlock = ExtensionRustDnrAccelerator.toAbpBlockFilterOrNull(rule) != null
                    )
                )
            } catch (e: Exception) {
                // Ignore individual invalid rules
            }
        }

        snapshots[extensionId] = DnrRuleSnapshot(
            extensionId = extensionId,
            compiledRules = compiledList,
            generationId = System.currentTimeMillis()
        )
    }

    private fun compileUrlFilterToPattern(filter: String, caseSensitive: Boolean): Pattern? {
        if (filter.isBlank()) return null
        // If filter is plain text without any wildcards, anchors, or special characters,
        // return null so it evaluates via fast substring contains() in matchesCompiledRule!
        if (!filter.contains('*') && !filter.contains('^') && !filter.contains('|')) {
            return null
        }
        try {
            var p = filter
            var startAnchor = false
            var domainAnchor = false
            var endAnchor = false

            if (p.startsWith("||")) {
                domainAnchor = true
                p = p.substring(2)
            } else if (p.startsWith("|")) {
                startAnchor = true
                p = p.substring(1)
            }

            if (p.endsWith("|") && !p.endsWith("\\|")) {
                endAnchor = true
                p = p.substring(0, p.length - 1)
            }

            val sb = StringBuilder()
            if (domainAnchor) {
                sb.append("^https?://([^/]+\\.)?")
            } else if (startAnchor) {
                sb.append("^")
            }

            var i = 0
            while (i < p.length) {
                val c = p[i]
                when (c) {
                    '*' -> sb.append(".*")
                    '^' -> sb.append("([^a-zA-Z0-9_.-]|$)")
                    '.', '?', '+', '{', '}', '[', ']', '(', ')', '\\', '$' -> sb.append("\\").append(c)
                    else -> sb.append(c)
                }
                i++
            }

            if (endAnchor) {
                sb.append("$")
            }

            val flags = if (!caseSensitive) Pattern.CASE_INSENSITIVE else 0
            return Pattern.compile(sb.toString(), flags)
        } catch (e: Exception) {
            return null
        }
    }

    private fun validateRule(rule: DnrRule) {
        if (rule.id <= 0) {
            throw IllegalArgumentException("DNR_RULE_INVALID: Rule ID must be > 0")
        }
        val allowedActions = listOf("block", "allow", "redirect", "modifyheaders", "upgradescheme", "allowallrequests")
        if (rule.action.type.lowercase() !in allowedActions) {
            throw IllegalArgumentException("DNR_ACTION_UNSUPPORTED: Action type '${rule.action.type}' is not supported")
        }
        if (rule.action.type.equals("redirect", ignoreCase = true)) {
            val redirectUrl = rule.action.redirectUrl
            val redirectObj = rule.action.redirect
            if (redirectUrl.isNullOrBlank() && (redirectObj == null || !redirectObj.hasTarget())) {
                throw IllegalArgumentException("DNR_REDIRECT_UNSUPPORTED: Redirect action requires redirectUrl or redirect target")
            }
            if (!redirectObj?.regexSubstitution.isNullOrBlank() && rule.condition.regexFilter.isNullOrBlank()) {
                throw IllegalArgumentException("DNR_REDIRECT_UNSUPPORTED: regexSubstitution requires condition.regexFilter")
            }
        }
        if (rule.action.type.equals("modifyHeaders", ignoreCase = true)) {
            if (rule.action.requestHeaders.isEmpty() && rule.action.responseHeaders.isEmpty()) {
                throw IllegalArgumentException("DNR_HEADER_MODIFICATION_UNSUPPORTED: ModifyHeaders action requires requestHeaders or responseHeaders")
            }
        }

        // Header injections validation (CRLF / NUL)
        for (hdr in rule.action.requestHeaders) {
            if (!hdr.isValid()) {
                throw IllegalArgumentException("DNR_HEADER_MODIFICATION_UNSUPPORTED: Invalid request header ${hdr.header}")
            }
        }
        for (hdr in rule.action.responseHeaders) {
            if (!hdr.isValid()) {
                throw IllegalArgumentException("DNR_HEADER_MODIFICATION_UNSUPPORTED: Invalid response header ${hdr.header}")
            }
        }

        if (rule.condition.regexFilter != null) {
            validateRegex(rule.condition.regexFilter)
        }
    }

    private fun validateRegex(pattern: String) {
        if (pattern.length > 500) {
            throw IllegalArgumentException("DNR_REGEX_UNSUPPORTED: Regex pattern exceeds maximum allowed length of 500 chars")
        }
        if (NESTED_QUANTIFIER_PATTERN.matcher(pattern).find() || pattern.contains("*+") || pattern.contains("++")) {
            throw IllegalArgumentException("DNR_REGEX_UNSUPPORTED: Catastrophic nested quantifiers are not allowed")
        }
        try {
            Pattern.compile(pattern)
        } catch (e: Exception) {
            throw IllegalArgumentException("DNR_REGEX_UNSUPPORTED: Invalid regex pattern: ${e.message}")
        }
    }

    internal fun serializeRedirectToJson(redirect: DnrRedirect): JSONObject {
        val redObj = JSONObject()
        redirect.url?.let { redObj.put("url", it) }
        redirect.extensionPath?.let { redObj.put("extensionPath", it) }
        redirect.regexSubstitution?.let { redObj.put("regexSubstitution", it) }
        redirect.transform?.let { tf ->
            val tfObj = JSONObject()
            tf.scheme?.let { tfObj.put("scheme", it) }
            tf.host?.let { tfObj.put("host", it) }
            tf.port?.let { tfObj.put("port", it) }
            tf.path?.let { tfObj.put("path", it) }
            tf.query?.let { tfObj.put("query", it) }
            tf.fragment?.let { tfObj.put("fragment", it) }
            tf.username?.let { tfObj.put("username", it) }
            tf.password?.let { tfObj.put("password", it) }
            tf.queryTransform?.let { qt ->
                val qtObj = JSONObject()
                if (qt.removeParams.isNotEmpty()) {
                    qtObj.put("removeParams", JSONArray(qt.removeParams))
                }
                if (qt.addOrReplaceParams.isNotEmpty()) {
                    val addArr = JSONArray()
                    qt.addOrReplaceParams.forEach { kv ->
                        addArr.put(JSONObject().apply {
                            put("key", kv.key)
                            put("value", kv.value)
                            if (kv.replaceOnly) put("replaceOnly", true)
                        })
                    }
                    qtObj.put("addOrReplaceParams", addArr)
                }
                tfObj.put("queryTransform", qtObj)
            }
            redObj.put("transform", tfObj)
        }
        return redObj
    }

    internal fun parseRedirectObj(redObj: JSONObject?): DnrRedirect? {
        if (redObj == null) return null
        val url = if (redObj.has("url") && !redObj.isNull("url")) redObj.getString("url") else null
        val extensionPath = if (redObj.has("extensionPath") && !redObj.isNull("extensionPath")) redObj.getString("extensionPath") else null
        val regexSubstitution = if (redObj.has("regexSubstitution") && !redObj.isNull("regexSubstitution")) redObj.getString("regexSubstitution") else null
        val tfObj = redObj.optJSONObject("transform")
        val transform = if (tfObj != null) {
            val qtObj = tfObj.optJSONObject("queryTransform")
            val queryTransform = if (qtObj != null) {
                val removeParams = jsonArrayToList(qtObj.optJSONArray("removeParams"))
                val addOrReplace = mutableListOf<DnrQueryKeyValue>()
                val addArr = qtObj.optJSONArray("addOrReplaceParams")
                if (addArr != null) {
                    for (i in 0 until addArr.length()) {
                        val item = addArr.optJSONObject(i) ?: continue
                        val k = item.optString("key", "")
                        if (k.isNotEmpty()) {
                            addOrReplace.add(
                                DnrQueryKeyValue(
                                    key = k,
                                    value = item.optString("value", ""),
                                    replaceOnly = item.optBoolean("replaceOnly", false)
                                )
                            )
                        }
                    }
                }
                DnrQueryTransform(removeParams = removeParams, addOrReplaceParams = addOrReplace)
            } else null
            DnrUrlTransform(
                scheme = if (tfObj.has("scheme") && !tfObj.isNull("scheme")) tfObj.getString("scheme") else null,
                host = if (tfObj.has("host") && !tfObj.isNull("host")) tfObj.getString("host") else null,
                port = if (tfObj.has("port") && !tfObj.isNull("port")) tfObj.getString("port") else null,
                path = if (tfObj.has("path") && !tfObj.isNull("path")) tfObj.getString("path") else null,
                query = if (tfObj.has("query") && !tfObj.isNull("query")) tfObj.getString("query") else null,
                queryTransform = queryTransform,
                fragment = if (tfObj.has("fragment") && !tfObj.isNull("fragment")) tfObj.getString("fragment") else null,
                username = if (tfObj.has("username") && !tfObj.isNull("username")) tfObj.getString("username") else null,
                password = if (tfObj.has("password") && !tfObj.isNull("password")) tfObj.getString("password") else null
            )
        } else null
        val parsed = DnrRedirect(url = url, extensionPath = extensionPath, transform = transform, regexSubstitution = regexSubstitution)
        return if (parsed.hasTarget()) parsed else null
    }

    private fun ruleToJson(rule: DnrRule): JSONObject {
        val obj = JSONObject()
        obj.put("id", rule.id)
        obj.put("priority", rule.priority)

        val actObj = JSONObject()
        actObj.put("type", rule.action.type)
        rule.action.redirectUrl?.let { actObj.put("redirectUrl", it) }
        rule.action.redirect?.let { actObj.put("redirect", serializeRedirectToJson(it)) }

        if (rule.action.requestHeaders.isNotEmpty()) {
            val reqArr = JSONArray()
            rule.action.requestHeaders.forEach { h ->
                reqArr.put(JSONObject().apply {
                    put("header", h.header)
                    put("operation", h.operation)
                    h.value?.let { put("value", it) }
                })
            }
            actObj.put("requestHeaders", reqArr)
        }

        if (rule.action.responseHeaders.isNotEmpty()) {
            val resArr = JSONArray()
            rule.action.responseHeaders.forEach { h ->
                resArr.put(JSONObject().apply {
                    put("header", h.header)
                    put("operation", h.operation)
                    h.value?.let { put("value", it) }
                })
            }
            actObj.put("responseHeaders", resArr)
        }
        obj.put("action", actObj)

        val condObj = JSONObject()
        rule.condition.urlFilter?.let { condObj.put("urlFilter", it) }
        rule.condition.regexFilter?.let { condObj.put("regexFilter", it) }
        condObj.put("isUrlFilterCaseSensitive", rule.condition.isUrlFilterCaseSensitive)

        if (rule.condition.resourceTypes.isNotEmpty()) {
            condObj.put("resourceTypes", JSONArray(rule.condition.resourceTypes))
        }
        if (rule.condition.excludedResourceTypes.isNotEmpty()) {
            condObj.put("excludedResourceTypes", JSONArray(rule.condition.excludedResourceTypes))
        }
        if (rule.condition.domains.isNotEmpty()) {
            condObj.put("domains", JSONArray(rule.condition.domains))
        }
        if (rule.condition.excludedDomains.isNotEmpty()) {
            condObj.put("excludedDomains", JSONArray(rule.condition.excludedDomains))
        }
        if (rule.condition.initiatorDomains.isNotEmpty()) {
            condObj.put("initiatorDomains", JSONArray(rule.condition.initiatorDomains))
        }
        if (rule.condition.excludedInitiatorDomains.isNotEmpty()) {
            condObj.put("excludedInitiatorDomains", JSONArray(rule.condition.excludedInitiatorDomains))
        }
        if (rule.condition.requestMethods.isNotEmpty()) {
            condObj.put("requestMethods", JSONArray(rule.condition.requestMethods))
        }
        if (rule.condition.excludedRequestMethods.isNotEmpty()) {
            condObj.put("excludedRequestMethods", JSONArray(rule.condition.excludedRequestMethods))
        }
        rule.condition.domainType?.let { condObj.put("domainType", it) }

        obj.put("condition", condObj)
        return obj
    }

    private fun parseRulesJson(jsonStr: String): List<DnrRule> {
        val list = mutableListOf<DnrRule>()
        val jsonArr = JSONArray(jsonStr)
        for (i in 0 until jsonArr.length()) {
            val obj = jsonArr.getJSONObject(i)
            list.add(parseRuleObj(obj))
        }
        return list
    }

    private fun parseRuleObj(obj: JSONObject): DnrRule {
        val id = obj.getInt("id")
        val priority = obj.optInt("priority", 1)

        val actObj = obj.getJSONObject("action")
        val type = actObj.getString("type")
        val redirectObj = parseRedirectObj(actObj.optJSONObject("redirect"))
        val redirectUrl = if (actObj.has("redirectUrl") && !actObj.isNull("redirectUrl")) {
            actObj.getString("redirectUrl")
        } else {
            redirectObj?.url
        }

        val reqHeaders = mutableListOf<DnrHeader>()
        val reqArr = actObj.optJSONArray("requestHeaders")
        if (reqArr != null) {
            for (i in 0 until reqArr.length()) {
                val h = reqArr.getJSONObject(i)
                reqHeaders.add(
                    DnrHeader(
                        header = h.getString("header"),
                        operation = h.getString("operation"),
                        value = h.optString("value", null)
                    )
                )
            }
        }

        val resHeaders = mutableListOf<DnrHeader>()
        val resArr = actObj.optJSONArray("responseHeaders")
        if (resArr != null) {
            for (i in 0 until resArr.length()) {
                val h = resArr.getJSONObject(i)
                resHeaders.add(
                    DnrHeader(
                        header = h.getString("header"),
                        operation = h.getString("operation"),
                        value = h.optString("value", null)
                    )
                )
            }
        }

        val action = DnrAction(type, redirectUrl, reqHeaders, resHeaders, redirectObj)

        val condObj = obj.getJSONObject("condition")
        val urlFilter = condObj.optString("urlFilter", null)
        val regexFilter = condObj.optString("regexFilter", null)
        val isCaseSens = condObj.optBoolean("isUrlFilterCaseSensitive", false)

        val resTypes = jsonArrayToList(condObj.optJSONArray("resourceTypes"))
        val exResTypes = jsonArrayToList(condObj.optJSONArray("excludedResourceTypes"))
        val domains = jsonArrayToList(condObj.optJSONArray("domains"))
        val exDomains = jsonArrayToList(condObj.optJSONArray("excludedDomains"))
        val initDomains = jsonArrayToList(condObj.optJSONArray("initiatorDomains"))
        val exInitDomains = jsonArrayToList(condObj.optJSONArray("excludedInitiatorDomains"))
        val reqMethods = jsonArrayToList(condObj.optJSONArray("requestMethods"))
        val exReqMethods = jsonArrayToList(condObj.optJSONArray("excludedRequestMethods"))
        val domainType = condObj.optString("domainType", null)

        val condition = DnrCondition(
            urlFilter = urlFilter,
            regexFilter = regexFilter,
            isUrlFilterCaseSensitive = isCaseSens,
            resourceTypes = resTypes,
            excludedResourceTypes = exResTypes,
            domains = domains,
            excludedDomains = exDomains,
            initiatorDomains = initDomains,
            excludedInitiatorDomains = exInitDomains,
            requestMethods = reqMethods,
            excludedRequestMethods = exReqMethods,
            domainType = domainType
        )

        return DnrRule(id, priority, action, condition)
    }

    private fun jsonArrayToList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            list.add(arr.getString(i))
        }
        return list
    }
}
