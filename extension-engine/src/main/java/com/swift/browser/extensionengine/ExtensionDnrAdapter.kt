package com.swift.browser.extensionengine

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import java.io.InputStreamReader

/**
 * Adapter implementing the Chrome declarativeNetRequest (DNR) API.
 * Uses the canonical ExtensionPermissionAdapter and the unified ExtensionDnrRuleStore.
 */
class ExtensionDnrAdapter(
    val permissionAdapter: ExtensionPermissionAdapter,
    val registry: ExtensionRegistry,
    val ruleStore: ExtensionDnrRuleStore = ExtensionDnrRuleStore()
) {
    internal var rustAccelerator: ExtensionRustDnrAccelerator = ExtensionRustDnrAccelerator(
        onEngineReady = { clearDecisionCache() }
    )

    init {
        if (ruleStore.getAllSnapshots().isNotEmpty()) {
            scheduleRustRebuild()
        }
    }

    private fun scheduleRustRebuild() {
        val currentSnapshots = ruleStore.getAllSnapshots()
        if (currentSnapshots.isEmpty()) {
            rustAccelerator.teardown()
            return
        }
        val aggregateGen = currentSnapshots.fold(17L) { acc, s -> 31L * acc + s.generationId }
        rustAccelerator.rebuildAsync(currentSnapshots, aggregateGen)
    }

    fun deactivateExtension(extensionId: String) {
        val cleanId = extensionId.lowercase().trim()
        val hasDiskStatic = staticRulesetDescriptors.containsKey(cleanId)
        ruleStore.deactivateExtension(extensionId, unloadStaticRules = hasDiskStatic)
        matchedRulesHistory.remove(cleanId)
        clearDecisionCache()
        scheduleRustRebuild()
    }

    fun reactivateExtension(extensionId: String) {
        ruleStore.reactivateExtension(extensionId)
        clearDecisionCache()
        scheduleRustRebuild()
    }

    companion object {
        const val GUARANTEED_MINIMUM_STATIC_RULES = 30_000
        const val MAX_STATIC_RULES_PER_EXTENSION = 30_000
        private const val MIN_FREE_HEAP_BYTES = 32L * 1024L * 1024L
        private const val MIN_FREE_HEAP_FRACTION = 0.20
    }

    private val staticRulesetIndexLock = ReentrantLock()
    private val staticRulesetDescriptors = ConcurrentHashMap<String, Pair<java.io.File, Map<String, DeclarativeNetRequestRuleset>>>()
    private val matchedRulesHistory = ConcurrentHashMap<String, ArrayDeque<DnrMatchResult>>()
    private data class DecisionKey(
        val url: String,
        val resourceType: String,
        val method: String,
        val initiator: String?,
        val isPrivate: Boolean,
        val snapshotGeneration: Long
    )
    private val decisionCache = object : java.util.LinkedHashMap<DecisionKey, DnrMatchResult?>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<DecisionKey, DnrMatchResult?>?): Boolean = size > 2048
    }
    private val decisionCacheLock = Any()

    fun updateDynamicRules(sender: ExtensionSender, options: JSONObject): JSONObject {
        val extId = sender.extensionId
        validateDnrPermission(sender)

        val removeIds = mutableSetOf<Int>()
        val removeArray = options.optJSONArray("removeRuleIds")
        if (removeArray != null) {
            for (i in 0 until removeArray.length()) {
                removeIds.add(removeArray.getInt(i))
            }
        }

        val addList = mutableListOf<DnrRule>()
        val addArray = options.optJSONArray("addRules")
        if (addArray != null) {
            for (i in 0 until addArray.length()) {
                val ruleObj = addArray.getJSONObject(i)
                addList.add(parseRule(ruleObj))
            }
        }

        ruleStore.updateDynamicRules(extId, removeIds, addList)
        clearDecisionCache()
        scheduleRustRebuild()
        return JSONObject().put("status", "success")
    }

    fun getDynamicRules(sender: ExtensionSender): JSONArray {
        validateDnrPermission(sender)
        val rules = ruleStore.getDynamicRules(sender.extensionId)
        val array = JSONArray()
        rules.forEach { array.put(ruleToJson(it)) }
        return array
    }

    fun updateSessionRules(sender: ExtensionSender, options: JSONObject): JSONObject {
        val extId = sender.extensionId
        validateDnrPermission(sender)

        val removeIds = mutableSetOf<Int>()
        val removeArray = options.optJSONArray("removeRuleIds")
        if (removeArray != null) {
            for (i in 0 until removeArray.length()) {
                removeIds.add(removeArray.getInt(i))
            }
        }

        val addList = mutableListOf<DnrRule>()
        val addArray = options.optJSONArray("addRules")
        if (addArray != null) {
            for (i in 0 until addArray.length()) {
                val ruleObj = addArray.getJSONObject(i)
                addList.add(parseRule(ruleObj))
            }
        }

        ruleStore.updateSessionRules(extId, removeIds, addList)
        clearDecisionCache()
        scheduleRustRebuild()
        return JSONObject().put("status", "success")
    }

    fun getSessionRules(sender: ExtensionSender): JSONArray {
        validateDnrPermission(sender)
        val rules = ruleStore.getSessionRules(sender.extensionId)
        val array = JSONArray()
        rules.forEach { array.put(ruleToJson(it)) }
        return array
    }

    fun getMatchedRules(sender: ExtensionSender, options: JSONObject? = null): JSONObject {
        validateDnrPermission(sender)
        val extId = sender.extensionId.lowercase().trim()
        val history = matchedRulesHistory[extId]
        val list = if (history != null) synchronized(history) { history.toList() } else emptyList()
        val rulesArr = JSONArray()
        for (match in list) {
            rulesArr.put(JSONObject().apply {
                put("ruleId", match.matchedRuleId)
                put("timeStamp", match.timeStamp.toDouble())
            })
        }
        return JSONObject().apply {
            put("rulesMatchedInfo", rulesArr)
        }
    }

    fun isRegexSupported(sender: ExtensionSender, regexOptions: JSONObject): JSONObject {
        validateDnrPermission(sender)
        val regex = regexOptions.optString("regex", "")
        val isCaseSensitive = regexOptions.optBoolean("isCaseSensitive", false)
        return try {
            if (regex.length > 500) {
                JSONObject().put("isSupported", false).put("reason", "regex_too_long")
            } else {
                val nestedQuantifier = Regex("(\\([^)]+\\)[*+?])[*+?]")
                if (nestedQuantifier.containsMatchIn(regex) || regex.contains("*+") || regex.contains("++")) {
                    JSONObject().put("isSupported", false).put("reason", "catastrophic_backtracking")
                } else {
                    Regex(regex, if (isCaseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
                    JSONObject().put("isSupported", true)
                }
            }
        } catch (e: Exception) {
            JSONObject().put("isSupported", false).put("reason", "syntax_error")
        }
    }

    fun setExtensionActionOptions(sender: ExtensionSender, options: JSONObject): JSONObject {
        validateDnrPermission(sender)
        return JSONObject().put("status", "success")
    }

    fun getEnabledRulesets(sender: ExtensionSender): JSONArray {
        validateDnrPermission(sender)
        val extId = sender.extensionId
        val ext = registry.getExtension(extId)
        val dynamicEnabled = ruleStore.getEnabledRulesetIds(extId)
        val array = JSONArray()
        if (ruleStore.hasEnabledRulesetOverride(extId)) {
            dynamicEnabled.forEach { array.put(it) }
        } else {
            val rulesets = ext?.declarativeNetRequest?.rulesets ?: emptyList()
            rulesets.filter { it.enabled }.forEach { array.put(it.id) }
        }
        return array
    }

    fun getAvailableStaticRuleCount(sender: ExtensionSender): Int {
        validateDnrPermission(sender)
        val used = ruleStore.getEnabledStaticRuleCount(sender.extensionId)
        return (GUARANTEED_MINIMUM_STATIC_RULES - used).coerceAtLeast(0)
    }

    fun updateEnabledRulesets(sender: ExtensionSender, options: JSONObject): JSONObject {
        validateDnrPermission(sender)
        val extId = sender.extensionId
        val cleanExtId = extId.lowercase().trim()
        val enableIds = mutableSetOf<String>()
        val disableIds = mutableSetOf<String>()

        val enableArr = options.optJSONArray("enableRulesetIds")
        if (enableArr != null) {
            for (i in 0 until enableArr.length()) enableIds.add(enableArr.getString(i))
        }
        val disableArr = options.optJSONArray("disableRulesetIds")
        if (disableArr != null) {
            for (i in 0 until disableArr.length()) disableIds.add(disableArr.getString(i))
        }

        // Lazily load any newly enabled static rulesets that were skipped while disabled.
        if (enableIds.isNotEmpty()) {
            val descriptorEntry = staticRulesetDescriptors[cleanExtId]
            if (descriptorEntry != null) {
                val (extDir, descriptorMap) = descriptorEntry
                var remainingBudget = (MAX_STATIC_RULES_PER_EXTENSION - ruleStore.getEnabledStaticRuleCount(cleanExtId))
                    .coerceAtLeast(0)
                for (id in enableIds) {
                    if (remainingBudget <= 0) break
                    if (ruleStore.isStaticRulesetPopulated(cleanExtId, id)) continue
                    val ruleset = descriptorMap[id] ?: continue
                    val file = ExtensionDirectoryResolver.findFileCaseInsensitive(extDir, ruleset.path)
                    if (file == null || !file.isFile) continue
                    if (isUnderSevereMemoryPressure(file.length())) continue
                    runCatching {
                        val loaded = readRuleArrayStreaming(file, remainingBudget)
                        if (loaded.isNotEmpty()) {
                            ruleStore.populateStaticRuleset(cleanExtId, id, loaded)
                            remainingBudget = (remainingBudget - loaded.size).coerceAtLeast(0)
                        }
                    }
                }
            }
        }

        ruleStore.updateEnabledRulesets(extId, enableIds, disableIds)
        if (disableIds.isNotEmpty() && staticRulesetDescriptors.containsKey(cleanExtId)) {
            ruleStore.unloadDisabledStaticRulesets(cleanExtId, disableIds)
        }
        clearDecisionCache()
        scheduleRustRebuild()
        return JSONObject().put("status", "success")
    }

    fun testMatchOutcome(sender: ExtensionSender, options: JSONObject): JSONObject {
        validateDnrPermission(sender)
        val url = options.optString("url", "")
        val type = options.optString("type", "main_frame")
        val method = options.optString("method", "GET")
        val match = evaluateRequest(url = url, resourceType = type, method = method, isPrivate = sender.isPrivate)
        return JSONObject().apply {
            if (match != null) {
                put("matchedRule", JSONObject().apply {
                    put("ruleId", match.matchedRuleId)
                    put("rulesetId", when (match.source) {
                        DnrRuleSource.DYNAMIC -> "_dynamic"
                        DnrRuleSource.SESSION -> "_session"
                        DnrRuleSource.STATIC -> "_static"
                    })
                })
            }
        }
    }

    fun registerStaticRuleset(extensionId: String, rulesetId: String, enabledByDefault: Boolean, rules: List<DnrRule>) {
        ruleStore.registerStaticRuleset(extensionId, rulesetId, enabledByDefault, rules)
        clearDecisionCache()
        scheduleRustRebuild()
    }

    /**
     * Removes all in-memory and persisted DNR state for an extension.
     * Must be called from disable/uninstall cleanup so a disabled extension
     * cannot leave stale rules or cached decisions behind.
     */
    fun clearExtension(extensionId: String) {
        val cleanId = extensionId.lowercase().trim()
        ruleStore.clearExtension(extensionId)
        staticRulesetDescriptors.remove(cleanId)
        matchedRulesHistory.remove(cleanId)
        clearDecisionCache()
        scheduleRustRebuild()
    }

    private fun clearDecisionCache() {
        synchronized(decisionCacheLock) { decisionCache.clear() }
    }

    fun evaluateRequest(
        url: String,
        resourceType: String,
        requestHeaders: Map<String, String> = emptyMap(),
        isPrivate: Boolean = false,
        initiator: String? = null,
        method: String = "GET"
    ): DnrMatchResult? {
        val snapshots = ruleStore.getAllSnapshots()
        if (snapshots.isEmpty()) return null

        val generation = snapshots.fold(17L) { acc, s -> 31L * acc + s.generationId }
        val key = DecisionKey(url, resourceType, method.uppercase(), initiator, isPrivate, generation)
        synchronized(decisionCacheLock) {
            if (decisionCache.containsKey(key)) return decisionCache[key]
        }

        val rustOffloadHit = rustAccelerator.checkOffloadedBlockCandidate(
            aggregateGeneration = generation,
            url = url,
            resourceType = resourceType,
            initiator = initiator,
            method = method
        )
        val skipOffloadedBlocks = (rustOffloadHit == false)

        val candidateMatches = mutableListOf<MatchedCandidate>()

        val host = try {
            val uri = Uri.parse(url)
            uri.host?.lowercase() ?: ""
        } catch (e: Exception) { "" }

        val initHost = if (initiator != null) {
            try {
                val uri = Uri.parse(initiator)
                uri.host?.lowercase() ?: ""
            } catch (e: Exception) { "" }
        } else null

        for (snapshot in snapshots) {
            val extId = snapshot.extensionId
            if (!registry.isExtensionEnabled(extId)) continue
            if (isPrivate && !permissionAdapter.isAllowedInPrivate(extId)) continue

            // Canonical Permission Check via ExtensionPermissionAdapter ONLY
            val hasFullDnr = permissionAdapter.hasApiPermission(extId, "declarativeNetRequest", isPrivate)
            val hasHostAccessDnr = permissionAdapter.hasApiPermission(extId, "declarativeNetRequestWithHostAccess", isPrivate)
            val hasFeedbackDnr = permissionAdapter.hasApiPermission(extId, "declarativeNetRequestFeedback", isPrivate)

            if (!hasFullDnr && !hasHostAccessDnr && !hasFeedbackDnr) continue

            fun evaluateCandidate(compiled: CompiledDnrRule) {
                if (skipOffloadedBlocks && compiled.isRustOffloadableBlock) return
                if (matchesCompiledRule(compiled, url, host, resourceType, method, initiator, initHost)) {
                    val actionType = compiled.rule.action.type.lowercase()
                    // Chrome MV3 DNR spec:
                    // - "declarativeNetRequest" grants block/allow/allowAllRequests/upgradeScheme
                    //   WITHOUT requiring host_permissions (enabling privacy blockers like uBOL/AdGuard).
                    // - "redirect" and "modifyHeaders", or extensions using only
                    //   "declarativeNetRequestWithHostAccess", require host permissions on URL & initiator.
                    val requiresHostAccess = !hasFullDnr || actionType == "redirect" || actionType == "modifyheaders"
                    if (requiresHostAccess) {
                        if (!permissionAdapter.hasHostPermission(extId, url, isPrivate)) return
                        if (!initiator.isNullOrBlank() && !permissionAdapter.hasHostPermission(extId, initiator, isPrivate)) return
                    }
                    candidateMatches.add(
                        MatchedCandidate(
                            extensionId = extId,
                            rule = compiled.rule,
                            compiled = compiled,
                            source = compiled.source,
                            priority = compiled.rule.priority
                        )
                    )
                }
            }

            // Evaluate global rules directly without allocating temporary maps or string keys per request.
            val globalList = snapshot.globalRules
            for (i in globalList.indices) {
                evaluateCandidate(globalList[i])
            }

            if (host.isNotEmpty() && snapshot.domainIndexedRules.isNotEmpty()) {
                var firstMatchedBucket: List<CompiledDnrRule>? = null
                var seenRules: MutableSet<CompiledDnrRule>? = null
                var currentDomain = host
                while (currentDomain.isNotEmpty()) {
                    val bucket = snapshot.domainIndexedRules[currentDomain]
                    if (bucket != null) {
                        if (firstMatchedBucket == null) {
                            firstMatchedBucket = bucket
                            for (i in bucket.indices) {
                                evaluateCandidate(bucket[i])
                            }
                        } else {
                            if (seenRules == null) {
                                seenRules = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
                                seenRules.addAll(firstMatchedBucket)
                            }
                            for (i in bucket.indices) {
                                val compiled = bucket[i]
                                if (seenRules.add(compiled)) {
                                    evaluateCandidate(compiled)
                                }
                            }
                        }
                    }
                    val dotIdx = currentDomain.indexOf('.')
                    if (dotIdx == -1) break
                    currentDomain = currentDomain.substring(dotIdx + 1)
                }
            }
        }

        if (candidateMatches.isEmpty()) {
            synchronized(decisionCacheLock) { decisionCache[key] = null }
            return null
        }

        // Chromium resolves requests in two distinct stages: within each extension, pick the
        // highest-priority matching rule (ties: allow > allowAllRequests > block > upgrade > redirect).
        // Across extensions, request-modifying actions are ranked block > redirect/upgrade > allow,
        // with the most recently installed extension winning same-rank ties. modifyHeaders are handled
        // separately after this stage. See Chromium RulesetManager rule-matching contract.
        val inExtensionActionPreference = mapOf(
            "allow" to 5,
            "allowallrequests" to 4,
            "block" to 3,
            "upgradescheme" to 2,
            "redirect" to 1
        )
        val perExtension = candidateMatches
            .asSequence()
            .filter { !it.rule.action.type.equals("modifyHeaders", ignoreCase = true) }
            .groupBy { it.extensionId }
            .values
            .mapNotNull { candidates ->
                candidates.maxWithOrNull(
                    compareBy<MatchedCandidate> { it.priority }
                        .thenBy { inExtensionActionPreference[it.rule.action.type.lowercase()] ?: 0 }
                )
            }
            .toList()

        val extensionActionRank = mapOf(
            "block" to 3,
            "upgradescheme" to 2,
            "redirect" to 2,
            "allow" to 1,
            "allowallrequests" to 1
        )

        fun installTimestamp(extensionId: String): Long =
            registry.getRegisteredInfo(extensionId)?.installedTimestamp ?: Long.MIN_VALUE

        val best = perExtension.maxWithOrNull(
            compareBy<MatchedCandidate> { extensionActionRank[it.rule.action.type.lowercase()] ?: 0 }
                .thenBy { installTimestamp(it.extensionId) }
        ) ?: candidateMatches
            .filter { it.rule.action.type.equals("modifyHeaders", ignoreCase = true) }
            .maxWithOrNull(
                compareBy<MatchedCandidate> { it.priority }
                    .thenBy { installTimestamp(it.extensionId) }
            ) ?: return null

        val resolvedRedirectUrl = if (best.rule.action.type.equals("upgradeScheme", ignoreCase = true)) {
            if (url.startsWith("http://", ignoreCase = true)) {
                "https://" + url.substring(7)
            } else url
        } else if (best.rule.action.type.equals("redirect", ignoreCase = true)) {
            resolveRedirectTarget(url, best.extensionId, best.compiled)
        } else {
            best.rule.action.redirectUrl
        }

        val result = DnrMatchResult(
            matchedRuleId = best.rule.id,
            extensionId = best.extensionId,
            actionType = best.rule.action.type,
            source = best.source,
            redirectUrl = resolvedRedirectUrl,
            requestHeaders = best.rule.action.requestHeaders,
            responseHeaders = best.rule.action.responseHeaders
        )

        // Record matched rule history for declarativeNetRequestFeedback
        val extKey = best.extensionId.lowercase().trim()
        val history = matchedRulesHistory.getOrPut(extKey) { ArrayDeque() }
        synchronized(history) {
            while (history.size >= 200) history.removeFirst()
            history.addLast(result)
        }

        synchronized(decisionCacheLock) { decisionCache[key] = result }
        return result
    }

    private fun matchesCompiledRule(
        compiled: CompiledDnrRule,
        url: String,
        host: String,
        resourceType: String,
        method: String,
        initiator: String?,
        initHost: String?
    ): Boolean {
        val cond = compiled.rule.condition

        // Resource types
        val lowerResType = resourceType.lowercase()
        if (compiled.resourceTypeSet.isNotEmpty() && lowerResType !in compiled.resourceTypeSet) return false
        if (compiled.excludedResourceTypeSet.isNotEmpty() && lowerResType in compiled.excludedResourceTypeSet) return false

        // Request methods
        val upperMethod = method.uppercase()
        if (compiled.requestMethodSet.isNotEmpty() && upperMethod !in compiled.requestMethodSet) return false
        if (compiled.excludedRequestMethodSet.isNotEmpty() && upperMethod in compiled.excludedRequestMethodSet) return false

        // Request domains with strict boundary check
        if (compiled.cleanDomains.isNotEmpty()) {
            val match = compiled.cleanDomains.any { d -> host == d || host.endsWith(".$d") }
            if (!match) return false
        }
        if (compiled.cleanExcludedDomains.isNotEmpty()) {
            val exc = compiled.cleanExcludedDomains.any { d -> host == d || host.endsWith(".$d") }
            if (exc) return false
        }

        // Initiator domains with strict boundary check
        if (initHost != null) {
            if (compiled.cleanInitiatorDomains.isNotEmpty()) {
                val match = compiled.cleanInitiatorDomains.any { d -> initHost == d || initHost.endsWith(".$d") }
                if (!match) return false
            }
            if (compiled.cleanExcludedInitiatorDomains.isNotEmpty()) {
                val exc = compiled.cleanExcludedInitiatorDomains.any { d -> initHost == d || initHost.endsWith(".$d") }
                if (exc) return false
            }

            // Domain type (firstParty / thirdParty)
            if (cond.domainType != null && host.isNotEmpty() && initHost.isNotEmpty()) {
                val isFirstParty = host == initHost || host.endsWith(".$initHost") || initHost.endsWith(".$host")
                if (cond.domainType.equals("firstParty", ignoreCase = true) && !isFirstParty) return false
                if (cond.domainType.equals("thirdParty", ignoreCase = true) && isFirstParty) return false
            }
        }

        // URL filter matching
        if (compiled.urlFilterAnchoredExactHost != null) {
            if (!(url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))) {
                return false
            }
            val expectedHost = compiled.urlFilterAnchoredExactHost
            if (host != expectedHost && !host.endsWith(".$expectedHost")) {
                return false
            }
        } else if (compiled.compiledUrlFilterPattern != null) {
            if (!compiled.compiledUrlFilterPattern.matcher(url).find()) {
                return false
            }
        } else if (cond.urlFilter != null) {
            if (!matchesUrlFilterFast(url, cond.urlFilter, cond.isUrlFilterCaseSensitive)) {
                return false
            }
        }

        // Regex filter matching
        if (compiled.compiledRegex != null) {
            if (!compiled.compiledRegex.matcher(url).find()) {
                return false
            }
        }

        return true
    }

    private data class MatchedCandidate(
        val extensionId: String,
        val rule: DnrRule,
        val compiled: CompiledDnrRule,
        val source: DnrRuleSource,
        val priority: Int
    )

    private fun resolveRedirectTarget(
        requestUrl: String,
        extensionId: String,
        compiled: CompiledDnrRule
    ): String? {
        val action = compiled.rule.action
        val redirect = action.redirect
        if (!redirect?.url.isNullOrBlank()) return redirect?.url
        if (!action.redirectUrl.isNullOrBlank()) return action.redirectUrl

        if (!redirect?.extensionPath.isNullOrBlank()) {
            val cleanPath = redirect!!.extensionPath!!.trim().removePrefix("/")
            return "chrome-extension://${extensionId.lowercase().trim()}/$cleanPath"
        }

        if (!redirect?.regexSubstitution.isNullOrBlank()) {
            val pattern = compiled.compiledRegex ?: compiled.rule.condition.regexFilter?.let {
                val flags = if (!compiled.rule.condition.isUrlFilterCaseSensitive) java.util.regex.Pattern.CASE_INSENSITIVE else 0
                runCatching { java.util.regex.Pattern.compile(it, flags) }.getOrNull()
            }
            if (pattern != null) {
                val matcher = pattern.matcher(requestUrl)
                if (matcher.find()) {
                    val template = redirect!!.regexSubstitution!!
                    val sb = StringBuilder()
                    var i = 0
                    while (i < template.length) {
                        val c = template[i]
                        if ((c == '\\' || c == '$') && i + 1 < template.length && template[i + 1].isDigit()) {
                            val groupIdx = template[i + 1].digitToInt()
                            val replacement = if (groupIdx <= matcher.groupCount()) {
                                runCatching { matcher.group(groupIdx) }.getOrNull() ?: ""
                            } else ""
                            sb.append(replacement)
                            i += 2
                        } else if (c == '\\' && i + 1 < template.length && template[i + 1] == '\\') {
                            sb.append('\\')
                            i += 2
                        } else {
                            sb.append(c)
                            i++
                        }
                    }
                    return sb.toString()
                }
            }
        }

        val transform = redirect?.transform
        if (transform != null) {
            return applyUrlTransform(requestUrl, transform)
        }
        return null
    }

    private fun applyUrlTransform(requestUrl: String, tf: DnrUrlTransform): String {
        return try {
            val uri = java.net.URI(requestUrl)
            val scheme = tf.scheme?.removeSuffix(":")?.ifBlank { uri.scheme } ?: uri.scheme ?: "https"
            val host = tf.host ?: uri.host ?: ""
            val port: Int = when {
                tf.port == null -> uri.port
                tf.port.isBlank() -> -1
                else -> tf.port.toIntOrNull() ?: uri.port
            }
            val path = when {
                tf.path == null -> uri.rawPath ?: ""
                tf.path.isEmpty() -> ""
                tf.path.startsWith("/") -> tf.path
                else -> "/${tf.path}"
            }
            val rawQuery: String? = when {
                tf.query != null -> tf.query.removePrefix("?").ifEmpty { null }
                tf.queryTransform != null -> applyQueryTransform(uri.rawQuery, tf.queryTransform)
                else -> uri.rawQuery
            }
            val fragment: String? = when {
                tf.fragment != null -> tf.fragment.removePrefix("#").ifEmpty { null }
                else -> uri.rawFragment
            }
            val sb = StringBuilder()
            sb.append(scheme).append("://")
            val userInfo = when {
                tf.username != null || tf.password != null -> {
                    val u = tf.username ?: ""
                    val p = tf.password
                    if (!p.isNullOrEmpty()) "$u:$p" else u
                }
                else -> uri.rawUserInfo
            }
            if (!userInfo.isNullOrEmpty()) {
                sb.append(userInfo).append("@")
            }
            sb.append(host)
            if (port > 0) {
                sb.append(":").append(port)
            }
            if (path.isNotEmpty()) {
                sb.append(path)
            }
            if (!rawQuery.isNullOrEmpty()) {
                sb.append("?").append(rawQuery)
            }
            if (!fragment.isNullOrEmpty()) {
                sb.append("#").append(fragment)
            }
            sb.toString()
        } catch (_: Exception) {
            requestUrl
        }
    }

    private fun applyQueryTransform(rawQuery: String?, qt: DnrQueryTransform): String? {
        val pairs = mutableListOf<Pair<String, String>>()
        if (!rawQuery.isNullOrEmpty()) {
            rawQuery.split("&").filter { it.isNotEmpty() }.forEach { part ->
                val eq = part.indexOf('=')
                if (eq >= 0) {
                    val k = java.net.URLDecoder.decode(part.substring(0, eq), "UTF-8")
                    val v = java.net.URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                    pairs.add(k to v)
                } else {
                    val k = java.net.URLDecoder.decode(part, "UTF-8")
                    pairs.add(k to "")
                }
            }
        }
        if (qt.removeParams.isNotEmpty()) {
            val removeSet = qt.removeParams.toSet()
            pairs.removeAll { it.first in removeSet }
        }
        for (item in qt.addOrReplaceParams) {
            val existingIdx = pairs.indexOfFirst { it.first == item.key }
            if (existingIdx >= 0) {
                pairs[existingIdx] = item.key to item.value
            } else if (!item.replaceOnly) {
                pairs.add(item.key to item.value)
            }
        }
        if (pairs.isEmpty()) return null
        return pairs.joinToString("&") { (k, v) ->
            "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }
    }

    private fun validateDnrPermission(sender: ExtensionSender) {
        val extId = sender.extensionId
        if (!registry.isExtensionEnabled(extId)) {
            throw SecurityException("Extension is disabled: $extId")
        }
        if (sender.isPrivate && !permissionAdapter.isAllowedInPrivate(extId)) {
            throw SecurityException("SecurityError: Extension not allowed in private mode")
        }
        val hasPerm = permissionAdapter.hasApiPermission(extId, "declarativeNetRequest", sender.isPrivate) ||
                permissionAdapter.hasApiPermission(extId, "declarativeNetRequestWithHostAccess", sender.isPrivate) ||
                permissionAdapter.hasApiPermission(extId, "declarativeNetRequestFeedback", sender.isPrivate)

        if (!hasPerm) {
            throw SecurityException("SecurityError: Missing declarativeNetRequest permission")
        }
    }

    fun loadStaticRulesets(
        extensionId: String,
        rulesets: List<DeclarativeNetRequestRuleset>,
        extensionDir: java.io.File,
        expectedRegistryGeneration: Int? = null
    ) {
        if (rulesets.isEmpty() || !extensionDir.exists()) return
        val cleanExtId = extensionId.lowercase().trim()

        staticRulesetIndexLock.withLock {
            if (!isCurrentRegistryGeneration(extensionId, expectedRegistryGeneration)) {
                android.util.Log.i(
                    "ExtensionDnrAdapter",
                    "DNR_STATIC_INDEX_STALE_SKIP id=$extensionId generation=$expectedRegistryGeneration"
                )
                return@withLock
            }

            staticRulesetDescriptors[cleanExtId] = extensionDir to rulesets.associateBy { it.id }
            val persistedEnabled = ruleStore.loadPersistedEnabledRulesets(cleanExtId)
            val allRulesets = mutableMapOf<String, Pair<Boolean, List<DnrRule>>>()
            var remainingRuleBudget = MAX_STATIC_RULES_PER_EXTENSION

            for (ruleset in rulesets) {
                val shouldBeEnabled = persistedEnabled?.contains(ruleset.id) ?: ruleset.enabled
                if (!shouldBeEnabled) {
                    // Register disabled static rulesets lazily with empty rule list; parse only if enabled later.
                    allRulesets[ruleset.id] = false to emptyList()
                    android.util.Log.i(
                        "ExtensionDnrAdapter",
                        "DNR_STATIC_INDEX_LAZY_SKIP id=$extensionId ruleset=${ruleset.id} reason=disabled_by_default"
                    )
                    continue
                }

                try {
                    val file = ExtensionDirectoryResolver.findFileCaseInsensitive(extensionDir, ruleset.path)
                    if (file == null || !file.exists() || !file.isFile) {
                        allRulesets[ruleset.id] = ruleset.enabled to emptyList()
                        continue
                    }

                    val fileBytes = file.length()
                    android.util.Log.i(
                        "ExtensionDnrAdapter",
                        "DNR_STATIC_INDEX_BEGIN id=$extensionId ruleset=${ruleset.id} bytes=$fileBytes budget=$remainingRuleBudget"
                    )

                    if (remainingRuleBudget <= 0 || isUnderSevereMemoryPressure(fileBytes)) {
                        android.util.Log.w(
                            "ExtensionDnrAdapter",
                            "DNR_STATIC_INDEX_DEFERRED id=$extensionId ruleset=${ruleset.id} bytes=$fileBytes budget=$remainingRuleBudget"
                        )
                        allRulesets[ruleset.id] = ruleset.enabled to emptyList()
                        continue
                    }

                    val rulesList = readRuleArrayStreaming(file, remainingRuleBudget)
                    remainingRuleBudget = (remainingRuleBudget - rulesList.size).coerceAtLeast(0)
                    allRulesets[ruleset.id] = ruleset.enabled to rulesList
                    android.util.Log.i(
                        "ExtensionDnrAdapter",
                        "DNR_STATIC_INDEX_PARSED id=$extensionId ruleset=${ruleset.id} rules=${rulesList.size} remainingBudget=$remainingRuleBudget"
                    )
                } catch (e: Throwable) {
                    android.util.Log.w(
                        "ExtensionDnrAdapter",
                        "Failed to load static ruleset ${ruleset.id} for $extensionId",
                        e
                    )
                    allRulesets[ruleset.id] = ruleset.enabled to emptyList()
                }
            }
            if (allRulesets.isNotEmpty()) {
                if (!isCurrentRegistryGeneration(extensionId, expectedRegistryGeneration)) {
                    android.util.Log.i(
                        "ExtensionDnrAdapter",
                        "DNR_STATIC_INDEX_STALE_DROP id=$extensionId generation=$expectedRegistryGeneration"
                    )
                    return@withLock
                }
                ruleStore.registerStaticRulesets(extensionId, allRulesets)
                clearDecisionCache()
                scheduleRustRebuild()
            }
        }
    }

    private fun isCurrentRegistryGeneration(extensionId: String, expectedGeneration: Int?): Boolean {
        if (expectedGeneration == null) return true
        return registry.getExtensionGeneration(extensionId) == expectedGeneration &&
            registry.getExtension(extensionId) != null
    }

    private fun isUnderSevereMemoryPressure(fileBytes: Long = 0L): Boolean {
        return try {
            val runtime = Runtime.getRuntime()
            val maxMem = runtime.maxMemory().coerceAtLeast(1L)
            val used = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
            val available = (maxMem - used).coerceAtLeast(0L)
            val minFreeRequired = maxOf(MIN_FREE_HEAP_BYTES, (maxMem * MIN_FREE_HEAP_FRACTION).toLong())
            if (available < minFreeRequired) return true
            if (fileBytes >= 16L * 1024L * 1024L && available < fileBytes * 3L) return true
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Zero-regex Chrome DNR urlFilter matcher supporting `||` domain anchor, `|` start/end anchor,
     * `^` separator boundary, and `*` wildcard without allocating Pattern graphs.
     */
    internal fun matchesUrlFilterFast(url: String, rawFilter: String, caseSensitive: Boolean): Boolean {
        if (rawFilter.isEmpty()) return true
        val targetUrl = if (caseSensitive) url else url.lowercase()
        val filter = if (caseSensitive) rawFilter else rawFilter.lowercase()

        // Fast path: plain substring with no DNR metacharacters
        if (filter.indexOf('*') < 0 && filter.indexOf('^') < 0 && filter.indexOf('|') < 0) {
            return targetUrl.contains(filter)
        }

        var patternStart = 0
        var patternEnd = filter.length
        var domainAnchor = false
        var startAnchor = false
        var endAnchor = false

        if (filter.startsWith("||")) {
            domainAnchor = true
            patternStart = 2
        } else if (filter.startsWith("|")) {
            startAnchor = true
            patternStart = 1
        }
        if (patternEnd > patternStart && filter[patternEnd - 1] == '|') {
            endAnchor = true
            patternEnd -= 1
        }

        val core = filter.substring(patternStart, patternEnd)
        if (core.isEmpty()) return true

        if (startAnchor) {
            return matchGlobAt(targetUrl, 0, core, endAnchor)
        }

        if (domainAnchor) {
            val schemeEnd = targetUrl.indexOf("://")
            if (schemeEnd < 0) return false
            val hostStart = schemeEnd + 3
            val pathStart = targetUrl.indexOf('/', hostStart).let { if (it < 0) targetUrl.length else it }
            // Match at hostStart or immediately after any '.' within the host segment
            var pos = hostStart
            while (pos < pathStart) {
                if (matchGlobAt(targetUrl, pos, core, endAnchor)) return true
                val nextDot = targetUrl.indexOf('.', pos)
                if (nextDot < 0 || nextDot + 1 >= pathStart) break
                pos = nextDot + 1
            }
            return false
        }

        // Unanchored filter: scan candidate starting indices
        val firstChar = core[0]
        if (firstChar != '*' && firstChar != '^') {
            var idx = targetUrl.indexOf(firstChar, 0)
            while (idx >= 0) {
                if (matchGlobAt(targetUrl, idx, core, endAnchor)) return true
                idx = targetUrl.indexOf(firstChar, idx + 1)
            }
            return false
        }

        for (i in 0..targetUrl.length) {
            if (matchGlobAt(targetUrl, i, core, endAnchor)) return true
        }
        return false
    }

    private fun isSeparatorChar(c: Char): Boolean {
        return !((c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_' || c == '-' || c == '.' || c == '%')
    }

    private fun matchGlobAt(text: String, startIndex: Int, pattern: String, requireEnd: Boolean): Boolean {
        var ti = startIndex
        var pi = 0
        var starPi = -1
        var starTi = -1
        val tLen = text.length
        val pLen = pattern.length

        while (pi < pLen) {
            val pc = pattern[pi]
            when {
                pc == '*' -> {
                    starPi = pi
                    starTi = ti
                    pi++
                }
                pc == '^' -> {
                    if (ti == tLen) {
                        pi++
                    } else if (ti < tLen && isSeparatorChar(text[ti])) {
                        ti++
                        pi++
                    } else if (starPi != -1 && starTi < tLen) {
                        starTi++
                        ti = starTi
                        pi = starPi + 1
                    } else {
                        return false
                    }
                }
                ti < tLen && text[ti] == pc -> {
                    ti++
                    pi++
                }
                starPi != -1 && starTi < tLen -> {
                    starTi++
                    ti = starTi
                    pi = starPi + 1
                }
                else -> return false
            }
        }
        if (!requireEnd) return true
        if (ti == tLen) return true
        // If there was a trailing '*', let it absorb the rest of text
        if (starPi == pLen - 1) return true
        if (starPi != -1) {
            // Re-try advancing the last star until the end of text matches
            while (starTi < tLen) {
                starTi++
                if (matchGlobAt(text, starTi, pattern.substring(starPi + 1), true)) return true
            }
        }
        return false
    }

    /**
     * Streams a static JSON array one rule object at a time with an explicit rule cap and
     * periodic heap checks so massive adblocker lists never OOM or trigger LMK SIGKILL.
     */
    private fun readRuleArrayStreaming(
        file: java.io.File,
        maxRules: Int = MAX_STATIC_RULES_PER_EXTENSION
    ): List<DnrRule> {
        if (maxRules <= 0) return emptyList()
        val rules = ArrayList<DnrRule>(minOf(maxRules, 1024))
        var parsedCount = 0
        file.inputStream().buffered(64 * 1024).use { input ->
            JsonReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
                if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                    throw IllegalArgumentException("DNR ruleset must be a JSON array: ${file.name}")
                }
                reader.beginArray()
                while (reader.hasNext()) {
                    if (parsedCount >= maxRules) {
                        android.util.Log.w(
                            "ExtensionDnrAdapter",
                            "DNR_STATIC_INDEX_CAPPED file=${file.name} maxRules=$maxRules"
                        )
                        break
                    }
                    if (parsedCount > 0 && parsedCount % 1000 == 0 && isUnderSevereMemoryPressure()) {
                        android.util.Log.w(
                            "ExtensionDnrAdapter",
                            "DNR_STATIC_INDEX_HEAP_STOP file=${file.name} parsed=$parsedCount"
                        )
                        break
                    }
                    try {
                        val value = readJsonValue(reader)
                        val obj = value as? JSONObject ?: continue
                        val parsed = runCatching { parseRule(obj) }.getOrNull() ?: continue
                        rules.add(parsed)
                        parsedCount++
                    } catch (_: Exception) {
                        // Skip a malformed individual static rule; retain the rest of the packed ruleset.
                    }
                }
                // Only call endArray if we consumed to the end
                if (!reader.hasNext()) {
                    runCatching { reader.endArray() }
                }
            }
        }
        return rules
    }

    private fun readJsonValue(reader: JsonReader): Any? {
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                val obj = JSONObject()
                reader.beginObject()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    val value = readJsonValue(reader)
                    obj.put(name, value ?: JSONObject.NULL)
                }
                reader.endObject()
                obj
            }
            JsonToken.BEGIN_ARRAY -> {
                val array = JSONArray()
                reader.beginArray()
                while (reader.hasNext()) {
                    val value = readJsonValue(reader)
                    array.put(value ?: JSONObject.NULL)
                }
                reader.endArray()
                array
            }
            JsonToken.STRING -> reader.nextString()
            JsonToken.NUMBER -> {
                val raw = reader.nextString()
                raw.toLongOrNull() ?: raw.toDoubleOrNull() ?: raw
            }
            JsonToken.BOOLEAN -> reader.nextBoolean()
            JsonToken.NULL -> { reader.nextNull(); null }
            else -> throw IllegalArgumentException("Unexpected JSON token ${reader.peek()}")
        }
    }

    internal fun parseRule(obj: JSONObject): DnrRule {
        val id = obj.getInt("id")
        val priority = obj.optInt("priority", 1)
        val actionObj = obj.getJSONObject("action")
        val actionType = actionObj.getString("type")
        val redirectObj = ruleStore.parseRedirectObj(actionObj.optJSONObject("redirect"))
        val redirectUrl = if (actionObj.has("redirectUrl") && !actionObj.isNull("redirectUrl")) {
            actionObj.getString("redirectUrl")
        } else {
            redirectObj?.url
        }

        val reqHeadersList = mutableListOf<DnrHeader>()
        val reqHeadersArray = actionObj.optJSONArray("requestHeaders")
        if (reqHeadersArray != null) {
            for (i in 0 until reqHeadersArray.length()) {
                val h = reqHeadersArray.getJSONObject(i)
                reqHeadersList.add(
                    DnrHeader(
                        header = h.getString("header"),
                        operation = h.optString("operation", "set"),
                        value = if (h.has("value")) h.getString("value") else null
                    )
                )
            }
        }

        val resHeadersList = mutableListOf<DnrHeader>()
        val resHeadersArray = actionObj.optJSONArray("responseHeaders")
        if (resHeadersArray != null) {
            for (i in 0 until resHeadersArray.length()) {
                val h = resHeadersArray.getJSONObject(i)
                resHeadersList.add(
                    DnrHeader(
                        header = h.getString("header"),
                        operation = h.optString("operation", "set"),
                        value = if (h.has("value")) h.getString("value") else null
                    )
                )
            }
        }

        val action = DnrAction(actionType, redirectUrl, reqHeadersList, resHeadersList, redirectObj)

        val condObj = obj.optJSONObject("condition") ?: JSONObject()
        val urlFilter = if (condObj.has("urlFilter")) condObj.getString("urlFilter") else null
        val regexFilter = if (condObj.has("regexFilter")) condObj.getString("regexFilter") else null
        val caseSensitive = condObj.optBoolean("isUrlFilterCaseSensitive", false)

        val resTypes = parseStringList(condObj.optJSONArray("resourceTypes"))
        val excResTypes = parseStringList(condObj.optJSONArray("excludedResourceTypes"))
        val domains = parseStringList(condObj.optJSONArray("domains"))
        val excDomains = parseStringList(condObj.optJSONArray("excludedDomains"))
        val reqDomains = parseStringList(condObj.optJSONArray("requestDomains"))
        val excReqDomains = parseStringList(condObj.optJSONArray("excludedRequestDomains"))
        val initDomains = parseStringList(condObj.optJSONArray("initiatorDomains"))
        val excInitDomains = parseStringList(condObj.optJSONArray("excludedInitiatorDomains"))
        val reqMethods = parseStringList(condObj.optJSONArray("requestMethods"))
        val excReqMethods = parseStringList(condObj.optJSONArray("excludedRequestMethods"))
        val domainType = if (condObj.has("domainType")) condObj.getString("domainType") else null

        val condition = DnrCondition(
            urlFilter = urlFilter,
            regexFilter = regexFilter,
            isUrlFilterCaseSensitive = caseSensitive,
            resourceTypes = resTypes,
            excludedResourceTypes = excResTypes,
            domains = domains.ifEmpty { reqDomains },
            excludedDomains = excDomains.ifEmpty { excReqDomains },
            requestDomains = reqDomains,
            excludedRequestDomains = excReqDomains,
            initiatorDomains = initDomains,
            excludedInitiatorDomains = excInitDomains,
            requestMethods = reqMethods,
            excludedRequestMethods = excReqMethods,
            domainType = domainType
        )

        return DnrRule(id, priority, action, condition)
    }

    private fun parseStringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until array.length()) {
            list.add(array.getString(i))
        }
        return list
    }

    private fun ruleToJson(rule: DnrRule): JSONObject {
        val actionObj = JSONObject().apply {
            put("type", rule.action.type)
            if (rule.action.redirectUrl != null) put("redirectUrl", rule.action.redirectUrl)
            if (rule.action.redirect != null) put("redirect", ruleStore.serializeRedirectToJson(rule.action.redirect))
            if (rule.action.requestHeaders.isNotEmpty()) {
                val arr = JSONArray()
                rule.action.requestHeaders.forEach { h ->
                    arr.put(JSONObject().apply {
                        put("header", h.header)
                        put("operation", h.operation)
                        if (h.value != null) put("value", h.value)
                    })
                }
                put("requestHeaders", arr)
            }
            if (rule.action.responseHeaders.isNotEmpty()) {
                val arr = JSONArray()
                rule.action.responseHeaders.forEach { h ->
                    arr.put(JSONObject().apply {
                        put("header", h.header)
                        put("operation", h.operation)
                        if (h.value != null) put("value", h.value)
                    })
                }
                put("responseHeaders", arr)
            }
        }
        val condObj = JSONObject().apply {
            if (rule.condition.urlFilter != null) put("urlFilter", rule.condition.urlFilter)
            if (rule.condition.regexFilter != null) put("regexFilter", rule.condition.regexFilter)
            put("isUrlFilterCaseSensitive", rule.condition.isUrlFilterCaseSensitive)
            if (rule.condition.resourceTypes.isNotEmpty()) put("resourceTypes", JSONArray(rule.condition.resourceTypes))
            if (rule.condition.excludedResourceTypes.isNotEmpty()) put("excludedResourceTypes", JSONArray(rule.condition.excludedResourceTypes))
            if (rule.condition.domains.isNotEmpty()) put("domains", JSONArray(rule.condition.domains))
            if (rule.condition.excludedDomains.isNotEmpty()) put("excludedDomains", JSONArray(rule.condition.excludedDomains))
            if (rule.condition.requestDomains.isNotEmpty()) put("requestDomains", JSONArray(rule.condition.requestDomains))
            if (rule.condition.excludedRequestDomains.isNotEmpty()) put("excludedRequestDomains", JSONArray(rule.condition.excludedRequestDomains))
            if (rule.condition.initiatorDomains.isNotEmpty()) put("initiatorDomains", JSONArray(rule.condition.initiatorDomains))
            if (rule.condition.excludedInitiatorDomains.isNotEmpty()) put("excludedInitiatorDomains", JSONArray(rule.condition.excludedInitiatorDomains))
            if (rule.condition.requestMethods.isNotEmpty()) put("requestMethods", JSONArray(rule.condition.requestMethods))
            if (rule.condition.excludedRequestMethods.isNotEmpty()) put("excludedRequestMethods", JSONArray(rule.condition.excludedRequestMethods))
            if (rule.condition.domainType != null) put("domainType", rule.condition.domainType)
        }
        return JSONObject().apply {
            put("id", rule.id)
            put("priority", rule.priority)
            put("action", actionObj)
            put("condition", condObj)
        }
    }
}
