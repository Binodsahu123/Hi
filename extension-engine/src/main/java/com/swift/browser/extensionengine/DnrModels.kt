package com.swift.browser.extensionengine

import java.util.regex.Pattern

/**
 * Single canonical Declarative Net Request (DNR) Data Models & Snapshots.
 */

enum class DnrRuleSource {
    SESSION,
    DYNAMIC,
    STATIC
}

data class DnrHeader(
    val header: String,
    val operation: String, // "set", "append", "remove"
    val value: String? = null
) {
    fun isValid(): Boolean {
        if (header.isBlank()) return false
        // Prevent HTTP header injection / response smuggling
        if (header.contains("\r") || header.contains("\n") || header.contains("\u0000")) return false
        if (value != null && (value.contains("\r") || value.contains("\n") || value.contains("\u0000"))) return false
        val op = operation.lowercase()
        return op == "set" || op == "append" || op == "remove"
    }
}

data class DnrQueryKeyValue(
    val key: String,
    val value: String,
    val replaceOnly: Boolean = false
)

data class DnrQueryTransform(
    val removeParams: List<String> = emptyList(),
    val addOrReplaceParams: List<DnrQueryKeyValue> = emptyList()
)

data class DnrUrlTransform(
    val scheme: String? = null,
    val host: String? = null,
    val port: String? = null,
    val path: String? = null,
    val query: String? = null,
    val queryTransform: DnrQueryTransform? = null,
    val fragment: String? = null,
    val username: String? = null,
    val password: String? = null
)

data class DnrRedirect(
    val url: String? = null,
    val extensionPath: String? = null,
    val transform: DnrUrlTransform? = null,
    val regexSubstitution: String? = null
) {
    fun hasTarget(): Boolean {
        return !url.isNullOrBlank() ||
            !extensionPath.isNullOrBlank() ||
            transform != null ||
            !regexSubstitution.isNullOrBlank()
    }
}

data class DnrAction(
    val type: String, // "block", "allow", "redirect", "modifyHeaders", "upgradeScheme", "allowAllRequests"
    val redirectUrl: String? = null,
    val requestHeaders: List<DnrHeader> = emptyList(),
    val responseHeaders: List<DnrHeader> = emptyList(),
    val redirect: DnrRedirect? = null
) {
    fun isValid(): Boolean {
        val t = type.lowercase()
        val validTypes = listOf("block", "allow", "redirect", "modifyheaders", "upgradescheme", "allowallrequests")
        if (!validTypes.contains(t)) return false
        if (t == "redirect" && redirectUrl.isNull_orBlank() && (redirect == null || !redirect.hasTarget())) return false
        if (requestHeaders.any { !it.isValid() }) return false
        if (responseHeaders.any { !it.isValid() }) return false
        return true
    }
}

private fun String?.isNull_orBlank(): Boolean = this.isNullOrEmpty() || this.isBlank()

data class DnrCondition(
    val urlFilter: String? = null,
    val regexFilter: String? = null,
    val isUrlFilterCaseSensitive: Boolean = false,
    val resourceTypes: List<String> = emptyList(),
    val excludedResourceTypes: List<String> = emptyList(),
    val domains: List<String> = emptyList(),
    val excludedDomains: List<String> = emptyList(),
    val requestDomains: List<String> = emptyList(),
    val excludedRequestDomains: List<String> = emptyList(),
    val initiatorDomains: List<String> = emptyList(),
    val excludedInitiatorDomains: List<String> = emptyList(),
    val requestMethods: List<String> = emptyList(),
    val excludedRequestMethods: List<String> = emptyList(),
    val domainType: String? = null // "firstParty", "thirdParty"
)

data class DnrRule(
    val id: Int,
    val priority: Int = 1,
    val action: DnrAction,
    val condition: DnrCondition
) {
    fun isValid(): Boolean {
        if (id <= 0) return false
        if (!action.isValid()) return false
        
        // Regex safety check
        condition.regexFilter?.let { regex ->
            if (regex.length > 500) return false
            // Check for dangerous nested quantifiers that cause exponential backtracking
            if (regex.contains("*+") || regex.contains("++") || regex.contains("?+") || regex.contains("*{") || regex.contains("+{")) {
                return false
            }
            try {
                Pattern.compile(regex)
            } catch (e: Exception) {
                return false
            }
        }
        return true
    }
}

data class ExtensionRulesBundle(
    val sessionRules: List<DnrRule> = emptyList(),
    val dynamicRules: List<DnrRule> = emptyList(),
    val staticRulesets: Map<String, Pair<Boolean, List<DnrRule>>> = emptyMap()
) {
    fun ruleCount(): Int {
        var count = sessionRules.size + dynamicRules.size
        staticRulesets.values.forEach { (enabled, rules) ->
            if (enabled) count += rules.size
        }
        return count
    }

    inline fun forEachRuleWithSource(action: (DnrRule, DnrRuleSource) -> Unit) {
        sessionRules.forEach { action(it, DnrRuleSource.SESSION) }
        dynamicRules.forEach { action(it, DnrRuleSource.DYNAMIC) }
        staticRulesets.values.forEach { (enabled, rules) ->
            if (enabled) rules.forEach { action(it, DnrRuleSource.STATIC) }
        }
    }
}

/**
 * Immutable Compiled Rule representation for atomic, thread-safe evaluation.
 */
data class CompiledDnrRule(
    val rule: DnrRule,
    val source: DnrRuleSource,
    val extensionId: String,
    val compiledRegex: Pattern? = null,
    val compiledUrlFilterPattern: Pattern? = null,
    val urlFilterIndexDomain: String? = null,
    val urlFilterAnchoredExactHost: String? = null,
    val cleanDomains: Set<String> = emptySet(),
    val cleanExcludedDomains: Set<String> = emptySet(),
    val cleanInitiatorDomains: Set<String> = emptySet(),
    val cleanExcludedInitiatorDomains: Set<String> = emptySet(),
    val resourceTypeSet: Set<String> = emptySet(),
    val excludedResourceTypeSet: Set<String> = emptySet(),
    val requestMethodSet: Set<String> = emptySet(),
    val excludedRequestMethodSet: Set<String> = emptySet(),
    val isRustOffloadableBlock: Boolean = false
)

/**
 * Thread-safe Immutable Rule Snapshot evaluated against incoming requests.
 */
data class DnrRuleSnapshot(
    val extensionId: String,
    val compiledRules: List<CompiledDnrRule>,
    val generationId: Long = System.currentTimeMillis()
) {
    val globalRules: List<CompiledDnrRule>
    val domainIndexedRules: Map<String, List<CompiledDnrRule>>

    init {
        val global = mutableListOf<CompiledDnrRule>()
        val domainMap = mutableMapOf<String, MutableList<CompiledDnrRule>>()

        for (rule in compiledRules) {
            if (rule.cleanDomains.isNotEmpty()) {
                for (domain in rule.cleanDomains) {
                    domainMap.getOrPut(domain) { mutableListOf() }.add(rule)
                }
            } else if (rule.urlFilterIndexDomain != null) {
                domainMap.getOrPut(rule.urlFilterIndexDomain) { mutableListOf() }.add(rule)
            } else {
                global.add(rule)
            }
        }
        globalRules = global
        domainIndexedRules = domainMap
    }
}

data class DnrMatchResult(
    val matchedRuleId: Int,
    val extensionId: String,
    val actionType: String,
    val source: DnrRuleSource = DnrRuleSource.STATIC,
    val redirectUrl: String? = null,
    val requestHeaders: List<DnrHeader> = emptyList(),
    val responseHeaders: List<DnrHeader> = emptyList(),
    val timeStamp: Long = System.currentTimeMillis()
)
