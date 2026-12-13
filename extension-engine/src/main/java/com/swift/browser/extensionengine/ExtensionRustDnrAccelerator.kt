package com.swift.browser.extensionengine

import com.swift.browser.adblockrustengine.nativebridge.BraveAdBlockNativeBridge
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Offloads eligible Chrome Declarative Net Request (DNR) `block` rules to Brave's
 * native Rust `adblock-rust` engine (`BraveAdBlockNativeBridge`) while preserving
 * 100% Chrome DNR semantics and host-JVM unit-test compatibility.
 *
 * When the Rust engine confirms NO offloaded block rule matches a request (`null` result),
 * `ExtensionDnrAdapter` skips evaluating tens of thousands of offloaded static `block` rules
 * in Kotlin and evaluates only non-offloaded rules (`allow`, `redirect`, `modifyHeaders`,
 * `regexFilter`, `domains`, `requestMethods`, etc.). Whenever Rust reports a potential block,
 * Kotlin runs exact priority/allow/host-permission/matchedRulesHistory resolution.
 */
class ExtensionRustDnrAccelerator(
    private val isNativeBridgeLoaded: () -> Boolean = { BraveAdBlockNativeBridge.isLoaded },
    private val createEngine: (Array<String>) -> Long = { lists ->
        BraveAdBlockNativeBridge.nativeCreateEngineFromLists(lists, null, true)
    },
    private val checkRequest: (Long, String, String, String, String) -> Array<String>? = { handle, url, sourceUrl, reqType, method ->
        BraveAdBlockNativeBridge.nativeCheckNetworkRequest(handle, url, sourceUrl, reqType, method)
    },
    private val destroyEngine: (Long) -> Unit = { handle ->
        BraveAdBlockNativeBridge.nativeDestroyEngine(handle)
    },
    private val onEngineReady: (() -> Unit)? = null
) {
    private data class EngineState(
        val generationKey: Long,
        val handle: Long,
        val coveredExtensions: Set<String>
    )

    private val scope = CoroutineScope(
        Dispatchers.Default + SupervisorJob() + CoroutineExceptionHandler { _, t ->
            android.util.Log.e("ExtensionRustDnr", "Uncaught coroutine exception in DNR accelerator", t)
        }
    )
    private val rebuildLock = Any()
    private val pendingGeneration = AtomicLong(0L)

    @Volatile
    private var activeState: EngineState? = null
    private var activeRebuildJob: Job? = null

    fun rebuildAsync(snapshots: List<DnrRuleSnapshot>, aggregateGeneration: Long) {
        if (!isNativeBridgeLoaded()) {
            teardown()
            return
        }
        val offloadedLines = ArrayList<String>(1024)
        val covered = HashSet<String>()
        for (snapshot in snapshots) {
            var hasAny = false
            for (compiled in snapshot.compiledRules) {
                if (!compiled.isRustOffloadableBlock) continue
                val line = toAbpBlockFilterOrNull(compiled.rule) ?: continue
                offloadedLines.add(line)
                hasAny = true
            }
            if (hasAny) {
                covered.add(snapshot.extensionId)
            }
        }

        if (offloadedLines.isEmpty()) {
            teardown()
            return
        }

        val requestSeq = pendingGeneration.incrementAndGet()
        synchronized(rebuildLock) {
            activeRebuildJob?.cancel()
            activeRebuildJob = scope.launch {
                val handle = runCatching {
                    var payloadText: String? = offloadedLines.joinToString("\n")
                    offloadedLines.clear()
                    val arg = payloadText ?: ""
                    payloadText = null
                    createEngine(arrayOf(arg))
                }.onFailure { err ->
                    android.util.Log.e("ExtensionRustDnr", "Failed building native adblock-rust DNR engine", err)
                }.getOrDefault(0L)
                if (handle == 0L) return@launch
                if (pendingGeneration.get() != requestSeq) {
                    runCatching { destroyEngine(handle) }
                    return@launch
                }
                val previous = synchronized(rebuildLock) {
                    if (pendingGeneration.get() != requestSeq) {
                        null
                    } else {
                        val old = activeState
                        activeState = EngineState(
                            generationKey = aggregateGeneration,
                            handle = handle,
                            coveredExtensions = covered
                        )
                        old
                    }
                }
                if (pendingGeneration.get() != requestSeq) {
                    runCatching { destroyEngine(handle) }
                    return@launch
                }
                if (previous != null && previous.handle != 0L && previous.handle != handle) {
                    runCatching { destroyEngine(previous.handle) }
                }
                onEngineReady?.invoke()
            }
        }
    }

    fun teardown() {
        pendingGeneration.incrementAndGet()
        val old = synchronized(rebuildLock) {
            activeRebuildJob?.cancel()
            activeRebuildJob = null
            val prev = activeState
            activeState = null
            prev
        }
        if (old != null && old.handle != 0L) {
            runCatching { destroyEngine(old.handle) }
        }
    }

    /**
     * Returns:
     * - `false` when the Rust engine for [aggregateGeneration] is active and confirms NO
     *   offloaded block rule matches this request.
     * - `true` when an offloaded block rule matched and Kotlin should resolve full priority/allow.
     * - `null` when the Rust engine is unavailable, disabled, or out of sync with [aggregateGeneration].
     */
    fun checkOffloadedBlockCandidate(
        aggregateGeneration: Long,
        url: String,
        resourceType: String,
        initiator: String?,
        method: String
    ): Boolean? {
        if (!isNativeBridgeLoaded()) return null
        val state = activeState ?: return null
        if (state.generationKey != aggregateGeneration || state.handle == 0L) return null

        val rustReqType = mapDnrResourceTypeToAdblock(resourceType)
        val result = runCatching {
            checkRequest(
                state.handle,
                url,
                initiator.orEmpty(),
                rustReqType,
                method.lowercase()
            )
        }.getOrNull() ?: return false

        return result.isNotEmpty() && result[0] == "1"
    }

    fun isReadyForGeneration(aggregateGeneration: Long): Boolean {
        val state = activeState ?: return false
        return state.generationKey == aggregateGeneration && state.handle != 0L
    }

    companion object {
        private val CHROME_TO_ABP_RESOURCE_TYPES = mapOf(
            "main_frame" to "document",
            "sub_frame" to "subdocument",
            "stylesheet" to "stylesheet",
            "script" to "script",
            "image" to "image",
            "font" to "font",
            "object" to "object",
            "xmlhttprequest" to "xmlhttprequest",
            "ping" to "ping",
            "media" to "media",
            "websocket" to "websocket",
            "other" to "other"
        )

        fun mapDnrResourceTypeToAdblock(resourceType: String): String {
            return CHROME_TO_ABP_RESOURCE_TYPES[resourceType.lowercase()] ?: "other"
        }

        /**
         * Converts a subset of Chrome DNR `block` rules that have exact 1:1 ABP semantics into
         * an `adblock-rust` filter line, or returns `null` so the rule stays in Kotlin evaluation.
         */
        fun toAbpBlockFilterOrNull(rule: DnrRule): String? {
            if (!rule.action.type.equals("block", ignoreCase = true)) return null
            val cond = rule.condition

            // Keep regex, requestDomains/domains, and HTTP-method rules in exact Kotlin matcher.
            if (cond.regexFilter != null) return null
            if (cond.requestMethods.isNotEmpty() || cond.excludedRequestMethods.isNotEmpty()) return null
            if (cond.domains.isNotEmpty() || cond.excludedDomains.isNotEmpty()) return null
            if (cond.requestDomains.isNotEmpty() || cond.excludedRequestDomains.isNotEmpty()) return null

            val rawPattern = cond.urlFilter?.takeIf { it.isNotEmpty() } ?: "*"
            // Reject characters/delimiters that could alter ABP filter parsing (regex, options, cosmetic).
            if (rawPattern.contains('$') || rawPattern.contains('#') ||
                rawPattern.contains('\n') || rawPattern.contains('\r')
            ) {
                return null
            }
            if (rawPattern.startsWith("/") && rawPattern.endsWith("/")) {
                // Prevent ABP from treating `/foo/` as a regex filter instead of literal substring.
                return null
            }
            // In ABP, rules starting with @@ are exception rules; keep literal "@@" urlFilters in Kotlin.
            if (rawPattern.startsWith("@@") || rawPattern.startsWith("!")) return null

            val options = ArrayList<String>(4)
            if (cond.isUrlFilterCaseSensitive) {
                options.add("match-case")
            }

            when {
                cond.domainType.equals("thirdParty", ignoreCase = true) -> options.add("third-party")
                cond.domainType.equals("firstParty", ignoreCase = true) -> options.add("~third-party")
                cond.domainType != null -> return null
            }

            for (rt in cond.resourceTypes) {
                val mapped = CHROME_TO_ABP_RESOURCE_TYPES[rt.lowercase()] ?: return null
                options.add(mapped)
            }
            for (rt in cond.excludedResourceTypes) {
                val mapped = CHROME_TO_ABP_RESOURCE_TYPES[rt.lowercase()] ?: return null
                options.add("~$mapped")
            }

            if (cond.initiatorDomains.isNotEmpty() || cond.excludedInitiatorDomains.isNotEmpty()) {
                val domainEntries = ArrayList<String>(
                    cond.initiatorDomains.size + cond.excludedInitiatorDomains.size
                )
                for (d in cond.initiatorDomains) {
                    val clean = d.lowercase().trim().removePrefix(".")
                    if (clean.isEmpty() || clean.contains(',') || clean.contains('|') || clean.contains('$')) {
                        return null
                    }
                    domainEntries.add(clean)
                }
                for (d in cond.excludedInitiatorDomains) {
                    val clean = d.lowercase().trim().removePrefix(".")
                    if (clean.isEmpty() || clean.contains(',') || clean.contains('|') || clean.contains('$')) {
                        return null
                    }
                    domainEntries.add("~$clean")
                }
                options.add("domain=${domainEntries.joinToString("|")}")
            }

            return if (options.isEmpty()) {
                rawPattern
            } else {
                "$rawPattern$${options.joinToString(",")}"
            }
        }
    }
}
