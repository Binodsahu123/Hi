package com.swift.browser.adblockrustengine

import android.content.Context
import android.net.Uri
import android.util.Log
import com.swift.browser.adblockrustengine.model.AdBlockMatchDecision
import com.swift.browser.adblockrustengine.model.AdBlockUiState
import com.swift.browser.adblockrustengine.model.BlockedRequestLog
import com.swift.browser.adblockrustengine.model.CosmeticResources
import com.swift.browser.adblockrustengine.nativebridge.BraveAdBlockNativeBridge
import com.swift.browser.databasecore.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Canonical Brave `adblock-rust` Engine Manager for SwiftBrowser.
 *
 * Manages:
 * - Instant serialized `.dat` loading (`default_engine.dat` + `popup_engine.dat`) + custom snapshots
 * - Full Brave Catalog + official Brave/uBlock scriptlets (including `brave-yt-sabr-fix`)
 * - Sub-millisecond network request evaluation (`checkNetworkRequest`)
 * - Dedicated `$popup` / `$popunder` / 3p redirect blocker (`shouldBlockPopup`, `shouldBlockMainFrameNavigation`)
 * - Document-start cosmetic CSS selectors, `+js(...)` scriptlets, and procedural actions
 */
class BraveAdBlockEngine private constructor(private val appContext: Context) {

    companion object {
        private const val TAG = "BraveAdBlockEngine"
        private const val PREF_ENABLED = "adblock_rust_enabled"
        private const val PREF_COSMETIC = "adblock_rust_cosmetic"
        private const val PREF_SCRIPTLETS = "adblock_rust_scriptlets"
        private const val PREF_YOUTUBE = "adblock_rust_youtube"
        private const val PREF_AGGRESSIVE = "adblock_rust_aggressive"
        private const val PREF_FINGERPRINT = "adblock_rust_fingerprint"
        private const val PREF_URL_SANITIZER = "adblock_rust_url_sanitizer"
        private const val PREF_BLOCK_3P_COOKIES = "adblock_rust_block_3p_cookies"
        private const val PREF_LIFETIME_COUNT = "adblock_rust_lifetime_count"
        private const val PREF_WHITELIST = "adblock_rust_whitelist"
        private const val PREF_ENABLED_LISTS = "adblock_rust_enabled_lists"
        private const val PREF_CATALOG_VER = "adblock_rust_catalog_ver"
        private const val PREF_CUSTOM_RULES = "adblock_rust_custom_rules"
        private const val PREF_LAST_UPDATED = "adblock_rust_last_updated"

        private const val ASSET_DAT = "adblock/default_engine.dat"
        private const val ASSET_POPUP_DAT = "adblock/popup_engine.dat"
        private const val ASSET_RESOURCES = "adblock/resources.json"
        private const val ASSET_SCRIPTLETS_BUNDLE = "adblock/scriptlets_bundle.js"
        private const val CUSTOM_DAT_FILE = "custom_engine.dat"
        private const val CUSTOM_POPUP_DAT_FILE = "custom_popup_engine.dat"
        private const val CUSTOM_RESOURCES_FILE = "resources.json"
        private const val LIST_CACHE_DIR = "adblock_lists"
        private const val MAX_RECENT_LOGS = 200

        @Volatile
        private var instance: BraveAdBlockEngine? = null

        fun getInstance(context: Context): BraveAdBlockEngine {
            return instance ?: synchronized(this) {
                instance ?: BraveAdBlockEngine(context.applicationContext).also { instance = it }
            }
        }
    }

    private val prefs = PreferenceManager.getInstance(appContext)
    private val urlPrivacyCleaner = BraveUrlPrivacyCleaner(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var nativeHandle: Long = 0L

    private val initLock = Any()

    @Volatile
    private var initializationStarted = false

    private val lifetimeCounter = AtomicLong(prefs.getString(PREF_LIFETIME_COUNT, "0").toLongOrNull() ?: 0L)
    private val sessionCounter = AtomicLong(0L)
    private val tabBlockedCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val tabBlockedUrls = ConcurrentHashMap<String, MutableList<BlockedRequestLog>>()
    private val recentLogs = ArrayDeque<BlockedRequestLog>(MAX_RECENT_LOGS + 1)
    private val lastActivePageUrl = AtomicReference<String?>(null)

    @Volatile
    private var cachedScriptletsBundle: String? = null

    fun getScriptletsBundle(): String {
        cachedScriptletsBundle?.let { return it }
        val loaded = runCatching {
            appContext.assets.open(ASSET_SCRIPTLETS_BUNDLE).bufferedReader().use { it.readText() }
        }.getOrDefault("")
        cachedScriptletsBundle = loaded
        return loaded
    }

    private val _uiState = MutableStateFlow(loadInitialUiState())
    val uiState: StateFlow<AdBlockUiState> = _uiState.asStateFlow()

    private val _tabBlockCountVersion = MutableStateFlow(0L)
    val tabBlockCountVersion: StateFlow<Long> = _tabBlockCountVersion.asStateFlow()

    private fun loadInitialUiState(): AdBlockUiState {
        val rawWhitelist = prefs.getString(PREF_WHITELIST, "")
        val whitelist = rawWhitelist.split('|').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

        val savedCatalogVer = prefs.getString(PREF_CATALOG_VER, "0").toIntOrNull() ?: 0
        val rawLists = prefs.getString(PREF_ENABLED_LISTS, "")
        val allDefaults = FilterListRegistry.DEFAULT_LISTS.filter { it.defaultEnabled }.map { it.id }.toSet()
        val enabledLists = if (rawLists.isBlank() || savedCatalogVer < FilterListRegistry.CATALOG_VERSION) {
            prefs.setString(PREF_CATALOG_VER, FilterListRegistry.CATALOG_VERSION.toString())
            prefs.setString(PREF_ENABLED_LISTS, allDefaults.joinToString("|"))
            allDefaults
        } else {
            rawLists.split('|').filter { it.isNotBlank() }.toSet()
        }

        return AdBlockUiState(
            isInitialized = false,
            isNativeLoaded = BraveAdBlockNativeBridge.isLoaded,
            nativeVersion = BraveAdBlockNativeBridge.safeGetVersion(),
            isGlobalEnabled = prefs.getBoolean(PREF_ENABLED, true),
            isCosmeticFilteringEnabled = prefs.getBoolean(PREF_COSMETIC, true),
            isScriptletsEnabled = prefs.getBoolean(PREF_SCRIPTLETS, true),
            isYouTubeShieldEnabled = prefs.getBoolean(PREF_YOUTUBE, true),
            isAggressiveMode = prefs.getBoolean(PREF_AGGRESSIVE, true),
            isFingerprintShieldEnabled = prefs.getBoolean(PREF_FINGERPRINT, true),
            isUrlSanitizerEnabled = prefs.getBoolean(PREF_URL_SANITIZER, true),
            isBlockThirdPartyCookies = prefs.getBoolean(PREF_BLOCK_3P_COOKIES, true),
            lastUpdatedTimestamp = prefs.getString(PREF_LAST_UPDATED, "0").toLongOrNull() ?: 0L,
            totalLifetimeBlocked = lifetimeCounter.get(),
            sessionBlocked = 0L,
            whitelistedHosts = whitelist,
            customRulesText = prefs.getString(PREF_CUSTOM_RULES, ""),
            enabledListIds = enabledLists
        )
    }

    fun setLastActivePageUrl(url: String?) {
        if (!url.isNullOrBlank() && (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))) {
            lastActivePageUrl.set(url)
        }
    }

    fun getLastActivePageUrl(): String? = lastActivePageUrl.get()

    fun initializeAsync() {
        if (initializationStarted || nativeHandle != 0L) return
        synchronized(initLock) {
            if (initializationStarted || nativeHandle != 0L) return
            initializationStarted = true
        }
        scope.launch {
            initializeBlocking()
        }
    }

    fun initializeBlocking(): Boolean {
        if (nativeHandle != 0L) return true
        synchronized(initLock) {
            if (nativeHandle != 0L) return true
            if (!BraveAdBlockNativeBridge.isLoaded) {
                Log.w(TAG, "Cannot initialize engine; native bridge failed: ${BraveAdBlockNativeBridge.loadError}")
                _uiState.value = _uiState.value.copy(
                    isInitialized = true,
                    isNativeLoaded = false,
                    nativeVersion = BraveAdBlockNativeBridge.safeGetVersion()
                )
                return false
            }

            val startMs = System.currentTimeMillis()
            val workDir = File(appContext.filesDir, "adblock").apply { mkdirs() }
            runCatching { urlPrivacyCleaner.ensureLoaded() }
            val customDat = File(workDir, CUSTOM_DAT_FILE)
            val customPopupDat = File(workDir, CUSTOM_POPUP_DAT_FILE)
            val diskResources = File(workDir, CUSTOM_RESOURCES_FILE)

            val resourcesJson = runCatching {
                if (diskResources.exists() && diskResources.length() > 0) {
                    diskResources.readText()
                } else {
                    appContext.assets.open(ASSET_RESOURCES).bufferedReader().use { it.readText() }
                }
            }.getOrNull()

            var handle = 0L
            var usedCustomDat = false
            if (customDat.exists() && customDat.length() > 1024L) {
                val bytes = runCatching { customDat.readBytes() }.getOrNull()
                if (bytes != null) {
                    handle = BraveAdBlockNativeBridge.nativeCreateEngineFromDat(bytes, resourcesJson)
                    if (handle != 0L) {
                        usedCustomDat = true
                        Log.i(TAG, "Loaded user/updated custom_engine.dat in ${System.currentTimeMillis() - startMs}ms")
                    }
                }
            }

            if (handle == 0L) {
                val assetBytes = runCatching {
                    appContext.assets.open(ASSET_DAT).use { it.readBytes() }
                }.getOrNull()
                if (assetBytes != null && assetBytes.isNotEmpty()) {
                    handle = BraveAdBlockNativeBridge.nativeCreateEngineFromDat(assetBytes, resourcesJson)
                    Log.i(TAG, "Loaded bundled default_engine.dat (${assetBytes.size / 1024} KB) in ${System.currentTimeMillis() - startMs}ms")
                }
            }

            if (handle == 0L) {
                val custom = _uiState.value.customRulesText
                handle = BraveAdBlockNativeBridge.nativeCreateEngineFromLists(
                    arrayOf(custom.ifBlank { "||doubleclick.net^\n||googlesyndication.com^" }),
                    resourcesJson,
                    true
                )
            }

            if (handle != 0L) {
                val popupBytes = runCatching {
                    if (usedCustomDat && customPopupDat.exists() && customPopupDat.length() > 64L) {
                        customPopupDat.readBytes()
                    } else {
                        appContext.assets.open(ASSET_POPUP_DAT).use { it.readBytes() }
                    }
                }.getOrNull()
                if (popupBytes != null && popupBytes.isNotEmpty()) {
                    val popupOk = BraveAdBlockNativeBridge.nativeLoadPopupDat(handle, popupBytes)
                    Log.i(TAG, "Loaded popup_engine.dat (${popupBytes.size / 1024} KB): ok=$popupOk")
                }
            }

            nativeHandle = handle
            _uiState.value = _uiState.value.copy(
                isInitialized = true,
                isNativeLoaded = true,
                nativeVersion = BraveAdBlockNativeBridge.safeGetVersion()
            )
            return handle != 0L
        }
    }

    fun isShieldActiveForPage(pageUrl: String?): Boolean {
        val state = _uiState.value
        if (!state.isGlobalEnabled) return false
        val host = extractHost(pageUrl) ?: return true
        return !isHostWhitelisted(host, state.whitelistedHosts)
    }

    fun shouldBlockThirdPartyCookiesForPage(pageUrl: String?): Boolean {
        return _uiState.value.isBlockThirdPartyCookies && isShieldActiveForPage(pageUrl)
    }

    private fun isHostWhitelisted(host: String, whitelist: Set<String>): Boolean {
        if (whitelist.isEmpty()) return false
        val lower = host.lowercase()
        if (lower in whitelist) return true
        for (entry in whitelist) {
            if (lower == entry || lower.endsWith(".$entry")) return true
        }
        return false
    }

    private fun ensureHandle(): Long {
        val existing = nativeHandle
        if (existing != 0L) return existing
        if (BraveAdBlockNativeBridge.isLoaded) {
            initializeBlocking()
        }
        return nativeHandle
    }

    fun checkNetworkRequest(
        requestUrl: String,
        sourceDocumentUrl: String?,
        resourceType: String,
        method: String = "get",
        tabId: String? = null
    ): AdBlockMatchDecision? {
        if (requestUrl.isBlank()) return null
        if (!requestUrl.startsWith("http://", ignoreCase = true) && !requestUrl.startsWith("https://", ignoreCase = true)) {
            return null
        }

        val state = _uiState.value
        if (!state.isGlobalEnabled) return null

        val sourceUrl = sourceDocumentUrl?.takeIf { it.startsWith("http") } ?: requestUrl
        val pageHost = extractHost(sourceUrl)
        if (pageHost != null && isHostWhitelisted(pageHost, state.whitelistedHosts)) {
            return null
        }

        // Standard web browsing checks all subresources; main_frame is evaluated via popup/redirect detector
        if ((resourceType == "main_frame" || resourceType == "document") && !state.isAggressiveMode) {
            return null
        }

        val h = ensureHandle()
        if (h == 0L) return null

        val arr = BraveAdBlockNativeBridge.nativeCheckNetworkRequest(
            handle = h,
            url = requestUrl,
            sourceUrl = sourceUrl,
            requestType = resourceType,
            method = method.lowercase()
        ) ?: return null

        val shouldBlock = arr.getOrNull(0) == "1"
        val isImportant = arr.getOrNull(1) == "1"
        val redirectUri = arr.getOrNull(2)?.takeIf { it.isNotEmpty() }
        val rewrittenUrl = arr.getOrNull(3)?.takeIf { it.isNotEmpty() }
        val matchedFilter = arr.getOrNull(4)?.takeIf { it.isNotEmpty() }
        val exceptionFilter = arr.getOrNull(5)?.takeIf { it.isNotEmpty() }

        if (shouldBlock || redirectUri != null) {
            recordBlockedEvent(
                host = pageHost ?: extractHost(requestUrl) ?: "unknown",
                pageUrl = sourceUrl,
                requestUrl = requestUrl,
                resourceType = resourceType,
                action = if (redirectUri != null && !shouldBlock) "REDIRECTED" else "BLOCKED",
                rule = matchedFilter,
                tabId = tabId
            )
        }

        return AdBlockMatchDecision(
            shouldBlock = shouldBlock,
            isImportant = isImportant,
            redirectDataUri = redirectUri,
            rewrittenUrl = rewrittenUrl,
            matchedFilter = matchedFilter,
            exceptionFilter = exceptionFilter
        )
    }

    /**
     * Checks whether a popup (`window.open` / `target="_blank"`) or third-party ad click-hijack
     * redirect matches Brave's `$popup`/`$popunder` engine or explicit `$document`/3p ad-domain rules.
     */
    fun shouldBlockPopupOrRedirect(
        targetUrl: String?,
        sourceDocumentUrl: String?,
        isPopupWindow: Boolean,
        tabId: String? = null
    ): Boolean {
        if (targetUrl.isNullOrBlank()) return false
        if (!targetUrl.startsWith("http://", ignoreCase = true) && !targetUrl.startsWith("https://", ignoreCase = true)) {
            return false
        }
        val state = _uiState.value
        if (!state.isGlobalEnabled) return false
        val sourceUrl = sourceDocumentUrl?.takeIf { it.startsWith("http") } ?: targetUrl
        if (!isShieldActiveForPage(sourceUrl)) return false

        val targetHost = extractHost(targetUrl) ?: return false
        val sourceHost = extractHost(sourceUrl)
        val sameBaseDomain = sourceHost != null && areSameRegistrableDomain(targetHost, sourceHost)

        val h = ensureHandle()
        if (h == 0L) return false

        val matchedPopupOrDocRule = BraveAdBlockNativeBridge.nativeCheckPopupRequest(h, targetUrl, sourceUrl, isPopupWindow)
        if (!matchedPopupOrDocRule.isNullOrBlank()) {
            // Allow same-domain navigation unless explicitly matched by a specific subdomain ad/popup rule
            if (!sameBaseDomain || matchedPopupOrDocRule.contains(targetHost) || isPopupWindow) {
                recordBlockedEvent(
                    host = sourceHost ?: targetHost,
                    pageUrl = sourceUrl,
                    requestUrl = targetUrl,
                    resourceType = if (isPopupWindow) "popup" else "document_redirect",
                    action = "POPUP_BLOCKED",
                    rule = matchedPopupOrDocRule,
                    tabId = tabId
                )
                return true
            }
        }

        // In Aggressive Mode, also block cross-domain ad/tracker click-hijack redirects matching sub_frame ad filters
        if (state.isAggressiveMode && !isPopupWindow && sourceHost != null && !sameBaseDomain) {
            val subArr = BraveAdBlockNativeBridge.nativeCheckNetworkRequest(
                handle = h,
                url = targetUrl,
                sourceUrl = sourceUrl,
                requestType = "sub_frame",
                method = "get"
            )
            if (subArr?.getOrNull(0) == "1") {
                recordBlockedEvent(
                    host = sourceHost,
                    pageUrl = sourceUrl,
                    requestUrl = targetUrl,
                    resourceType = "document_redirect",
                    action = "REDIRECT_BLOCKED",
                    rule = subArr.getOrNull(4)?.takeIf { it.isNotEmpty() } ?: "aggressive_3p_ad_redirect",
                    tabId = tabId
                )
                return true
            }
        }

        return false
    }

    private fun areSameRegistrableDomain(a: String, b: String): Boolean {
        if (a == b) return true
        val rootA = a.split('.').takeLast(2).joinToString(".")
        val rootB = b.split('.').takeLast(2).joinToString(".")
        return rootA.isNotEmpty() && rootA == rootB
    }

    sealed class MainFrameNavEvaluation {
        object Allow : MainFrameNavEvaluation()
        object Block : MainFrameNavEvaluation()
        data class Redirect(val cleanUrl: String) : MainFrameNavEvaluation()
    }

    /**
     * Full Brave navigation pipeline:
     * 1. Blocks `$popup`, `$document`, and third-party ad click-hijack redirects.
     * 2. Unwraps bounce trackers (`debounce.json`) and strips tracking parameters (`clean-urls.json` + `$removeparam`).
     */
    fun evaluateMainFrameNavigation(
        targetUrl: String,
        sourceDocumentUrl: String?,
        tabId: String? = null,
        isPopupWindow: Boolean = false
    ): MainFrameNavEvaluation {
        if (targetUrl.isBlank()) return MainFrameNavEvaluation.Allow
        if (!targetUrl.startsWith("http://", ignoreCase = true) && !targetUrl.startsWith("https://", ignoreCase = true)) {
            return MainFrameNavEvaluation.Allow
        }
        val state = _uiState.value
        if (!state.isGlobalEnabled) return MainFrameNavEvaluation.Allow

        val effectiveSource = sourceDocumentUrl?.takeIf { it.startsWith("http", true) } ?: targetUrl
        if (!isShieldActiveForPage(effectiveSource) || !isShieldActiveForPage(targetUrl)) {
            return MainFrameNavEvaluation.Allow
        }

        if (shouldBlockPopupOrRedirect(targetUrl, effectiveSource, isPopupWindow = isPopupWindow, tabId = tabId)) {
            return MainFrameNavEvaluation.Block
        }

        if (state.isUrlSanitizerEnabled) {
            var rewritten = targetUrl
            var cleanKind: String? = null

            urlPrivacyCleaner.processUrl(rewritten)?.let { outcome ->
                rewritten = outcome.cleanedUrl
                cleanKind = outcome.kind
            }

            val h = ensureHandle()
            if (h != 0L) {
                val arr = BraveAdBlockNativeBridge.nativeCheckNetworkRequest(
                    handle = h,
                    url = rewritten,
                    sourceUrl = effectiveSource,
                    requestType = "document",
                    method = "get"
                )
                if (arr != null) {
                    val remParam = arr.getOrNull(3)?.takeIf { it.isNotBlank() && it != rewritten }
                    if (remParam != null) {
                        rewritten = remParam
                        if (cleanKind == null) cleanKind = "URL_CLEANED"
                    }
                }
            }

            if (cleanKind != null && rewritten != targetUrl) {
                recordBlockedEvent(
                    host = extractHost(targetUrl) ?: "url",
                    pageUrl = effectiveSource,
                    requestUrl = targetUrl,
                    resourceType = "navigation",
                    action = cleanKind!!,
                    rule = rewritten,
                    tabId = tabId
                )
                return MainFrameNavEvaluation.Redirect(rewritten)
            }
        }

        return MainFrameNavEvaluation.Allow
    }

    fun getCspDirectives(pageUrl: String): String {
        val state = _uiState.value
        if (!state.isGlobalEnabled || !isShieldActiveForPage(pageUrl)) return ""
        val h = ensureHandle()
        if (h == 0L) return ""
        return BraveAdBlockNativeBridge.nativeGetCspDirectives(h, pageUrl, pageUrl, "document").orEmpty()
    }

    fun getCosmeticResources(pageUrl: String): CosmeticResources {
        val state = _uiState.value
        if (!state.isGlobalEnabled || (!state.isCosmeticFilteringEnabled && !state.isScriptletsEnabled)) {
            return CosmeticResources()
        }
        if (!isShieldActiveForPage(pageUrl)) return CosmeticResources()
        val h = ensureHandle()
        if (h == 0L) return CosmeticResources()

        val arr = BraveAdBlockNativeBridge.nativeGetUrlCosmeticResources(h, pageUrl) ?: return CosmeticResources()
        val hideSelectors = arr.getOrNull(0)
            ?.lineSequence()
            ?.filter { it.isNotBlank() }
            ?.toList()
            ?: emptyList()
        val injectedScript = arr.getOrNull(1).orEmpty()
        val genericHide = arr.getOrNull(2) == "1"
        val proceduralJson = arr.getOrNull(3).orEmpty()
        val exceptionsJoined = arr.getOrNull(4).orEmpty()
        val scriptletCallsJson = arr.getOrNull(5).orEmpty()
        val csp = BraveAdBlockNativeBridge.nativeGetCspDirectives(h, pageUrl, pageUrl, "document").orEmpty()

        return CosmeticResources(
            hideSelectors = hideSelectors,
            injectedScript = injectedScript,
            genericHide = genericHide,
            proceduralActionsJson = proceduralJson,
            exceptionsJoined = exceptionsJoined,
            cspDirectives = csp,
            scriptletCallsJson = scriptletCallsJson
        )
    }

    fun queryHiddenClassIdSelectors(
        classes: Array<String>,
        ids: Array<String>,
        exceptionsJoined: String,
        pageUrl: String?
    ): String? {
        if (!_uiState.value.isGlobalEnabled || !_uiState.value.isCosmeticFilteringEnabled) return null
        if (!isShieldActiveForPage(pageUrl)) return null
        val h = ensureHandle()
        if (h == 0L) return null
        return BraveAdBlockNativeBridge.nativeHiddenClassIdSelectors(h, classes, ids, exceptionsJoined)
    }

    fun recordScriptletAdBlocked(pageUrl: String, detail: String, tabId: String? = null) {
        val host = extractHost(pageUrl) ?: "youtube.com"
        recordBlockedEvent(
            host = host,
            pageUrl = pageUrl,
            requestUrl = pageUrl,
            resourceType = "scriptlet",
            action = "YOUTUBE_AD_DEFUSED",
            rule = detail,
            tabId = tabId
        )
    }

    fun recordExternalAdBlocked(pageUrl: String, targetUrl: String, kind: String, rule: String?, tabId: String? = null) {
        val host = extractHost(pageUrl) ?: extractHost(targetUrl) ?: "adblock"
        recordBlockedEvent(
            host = host,
            pageUrl = pageUrl,
            requestUrl = targetUrl,
            resourceType = kind,
            action = "POPUP_BLOCKED",
            rule = rule,
            tabId = tabId
        )
    }

    private fun recordBlockedEvent(
        host: String,
        pageUrl: String,
        requestUrl: String,
        resourceType: String,
        action: String,
        rule: String?,
        tabId: String?
    ) {
        val total = lifetimeCounter.incrementAndGet()
        val session = sessionCounter.incrementAndGet()
        if (total % 10L == 0L) {
            prefs.setString(PREF_LIFETIME_COUNT, total.toString())
        }

        if (!tabId.isNullOrBlank()) {
            tabBlockedCounts.computeIfAbsent(tabId) { AtomicInteger(0) }.incrementAndGet()
            val tabList = tabBlockedUrls.computeIfAbsent(tabId) { mutableListOf() }
            synchronized(tabList) {
                tabList.add(0, BlockedRequestLog(System.currentTimeMillis(), host, pageUrl, requestUrl, resourceType, action, rule))
                if (tabList.size > 60) tabList.removeAt(tabList.lastIndex)
            }
            _tabBlockCountVersion.value = _tabBlockCountVersion.value + 1L
        }

        val entry = BlockedRequestLog(
            timestampMs = System.currentTimeMillis(),
            host = host,
            pageUrl = pageUrl,
            requestUrl = requestUrl,
            resourceType = resourceType,
            action = action,
            rule = rule
        )
        synchronized(recentLogs) {
            recentLogs.addFirst(entry)
            while (recentLogs.size > MAX_RECENT_LOGS) {
                recentLogs.removeLast()
            }
            _uiState.value = _uiState.value.copy(
                totalLifetimeBlocked = total,
                sessionBlocked = session,
                recentBlockedLogs = recentLogs.toList()
            )
        }
    }

    fun getBlockedCountForTab(tabId: String?): Int {
        if (tabId.isNullOrBlank()) return 0
        return tabBlockedCounts[tabId]?.get() ?: 0
    }

    fun getBlockedLogsForTab(tabId: String?): List<BlockedRequestLog> {
        if (tabId.isNullOrBlank()) return emptyList()
        val list = tabBlockedUrls[tabId] ?: return emptyList()
        return synchronized(list) { list.toList() }
    }

    fun resetTabStats(tabId: String?) {
        if (tabId.isNullOrBlank()) return
        tabBlockedCounts[tabId]?.set(0)
        tabBlockedUrls[tabId]?.let { synchronized(it) { it.clear() } }
        _tabBlockCountVersion.value = _tabBlockCountVersion.value + 1L
    }

    fun setGlobalEnabled(enabled: Boolean) {
        prefs.setBoolean(PREF_ENABLED, enabled)
        _uiState.value = _uiState.value.copy(isGlobalEnabled = enabled)
    }

    fun setCosmeticFilteringEnabled(enabled: Boolean) {
        prefs.setBoolean(PREF_COSMETIC, enabled)
        _uiState.value = _uiState.value.copy(isCosmeticFilteringEnabled = enabled)
    }

    fun setScriptletsEnabled(enabled: Boolean) {
        prefs.setBoolean(PREF_SCRIPTLETS, enabled)
        _uiState.value = _uiState.value.copy(isScriptletsEnabled = enabled)
    }

    fun setYouTubeShieldEnabled(enabled: Boolean) {
        prefs.setBoolean(PREF_YOUTUBE, enabled)
        _uiState.value = _uiState.value.copy(isYouTubeShieldEnabled = enabled)
    }

    fun setAggressiveMode(enabled: Boolean) {
        prefs.setBoolean(PREF_AGGRESSIVE, enabled)
        _uiState.value = _uiState.value.copy(isAggressiveMode = enabled)
    }

    fun setFingerprintShieldEnabled(enabled: Boolean) {
        prefs.setBoolean(PREF_FINGERPRINT, enabled)
        _uiState.value = _uiState.value.copy(isFingerprintShieldEnabled = enabled)
    }

    fun setUrlSanitizerEnabled(enabled: Boolean) {
        prefs.setBoolean(PREF_URL_SANITIZER, enabled)
        _uiState.value = _uiState.value.copy(isUrlSanitizerEnabled = enabled)
    }

    fun setBlockThirdPartyCookiesEnabled(enabled: Boolean) {
        prefs.setBoolean(PREF_BLOCK_3P_COOKIES, enabled)
        _uiState.value = _uiState.value.copy(isBlockThirdPartyCookies = enabled)
    }

    fun setSiteShieldEnabled(urlOrHost: String, enabled: Boolean) {
        val host = (extractHost(urlOrHost) ?: urlOrHost).lowercase().trim()
        if (host.isEmpty()) return
        val next = _uiState.value.whitelistedHosts.toMutableSet()
        if (enabled) {
            next.remove(host)
        } else {
            next.add(host)
        }
        prefs.setString(PREF_WHITELIST, next.joinToString("|"))
        _uiState.value = _uiState.value.copy(whitelistedHosts = next)
    }

    fun toggleFilterList(listId: String, enabled: Boolean) {
        val next = _uiState.value.enabledListIds.toMutableSet()
        if (enabled) next.add(listId) else next.remove(listId)
        prefs.setString(PREF_ENABLED_LISTS, next.joinToString("|"))
        _uiState.value = _uiState.value.copy(enabledListIds = next)
    }

    fun updateCustomRulesAndReload(customRules: String) {
        prefs.setString(PREF_CUSTOM_RULES, customRules)
        _uiState.value = _uiState.value.copy(customRulesText = customRules)
        scope.launch {
            rebuildEngineFromDiskCacheOrAssets(customRules)
        }
    }

    private fun buildCombinedCustomRules(userRules: String): String {
        return buildString {
            append(FilterListRegistry.SUPPLEMENTAL_YOUTUBE_RULES)
            if (userRules.isNotBlank()) {
                append('\n')
                append(userRules)
            }
        }
    }

    private fun rebuildEngineFromDiskCacheOrAssets(customRules: String) {
        if (!BraveAdBlockNativeBridge.isLoaded) return
        if (nativeHandle == 0L) initializeBlocking()
        val h = nativeHandle
        if (h == 0L) return

        val workDir = File(appContext.filesDir, "adblock").apply { mkdirs() }
        val cacheDir = File(appContext.filesDir, LIST_CACHE_DIR)
        val diskResources = File(workDir, CUSTOM_RESOURCES_FILE)
        val resourcesJson = runCatching {
            if (diskResources.exists() && diskResources.length() > 0) diskResources.readText()
            else appContext.assets.open(ASSET_RESOURCES).bufferedReader().use { it.readText() }
        }.getOrNull()

        val enabledIds = _uiState.value.enabledListIds
        val cachedLists = FilterListRegistry.DEFAULT_LISTS
            .filter { it.id in enabledIds }
            .mapNotNull { spec ->
                val f = File(cacheDir, "${spec.id}.txt")
                if (f.exists() && f.length() > 0) runCatching { f.readText() }.getOrNull() else null
            }

        if (cachedLists.isNotEmpty()) {
            val ok = BraveAdBlockNativeBridge.nativeHotSwapFromLists(
                handle = h,
                lists = cachedLists.toTypedArray(),
                customRules = buildCombinedCustomRules(customRules),
                resourcesJson = resourcesJson,
                optimize = true
            )
            if (ok) {
                BraveAdBlockNativeBridge.nativeSerializeEngine(h)?.let { bytes ->
                    runCatching { File(workDir, CUSTOM_DAT_FILE).writeBytes(bytes) }
                }
                BraveAdBlockNativeBridge.nativeSerializePopupEngine(h)?.let { pbytes ->
                    runCatching { File(workDir, CUSTOM_POPUP_DAT_FILE).writeBytes(pbytes) }
                }
            }
        } else if (customRules.isNotBlank()) {
            updateFilterListsNow()
        }
    }

    fun updateFilterListsNow() {
        if (_uiState.value.isUpdatingLists) return
        scope.launch {
            if (nativeHandle == 0L) initializeBlocking()
            val h = nativeHandle
            if (h == 0L) {
                _uiState.value = _uiState.value.copy(
                    isUpdatingLists = false,
                    updateStatusMessage = "Native Rust engine unavailable"
                )
                return@launch
            }

            _uiState.value = _uiState.value.copy(
                isUpdatingLists = true,
                updateStatusMessage = "Downloading full Brave, uBlock & AdGuard catalogs..."
            )

            try {
                val enabledIds = _uiState.value.enabledListIds
                val activeSpecs = FilterListRegistry.DEFAULT_LISTS.filter { it.id in enabledIds }
                val listCacheDir = File(appContext.filesDir, LIST_CACHE_DIR).apply { mkdirs() }
                val workDir = File(appContext.filesDir, "adblock").apply { mkdirs() }

                val downloadedLists = mutableListOf<String>()
                var successCount = 0

                for (spec in activeSpecs) {
                    _uiState.value = _uiState.value.copy(
                        updateStatusMessage = "Fetching ${spec.name} (${successCount + 1}/${activeSpecs.size})..."
                    )
                    val content = fetchUrlText(spec.url)
                    val cacheFile = File(listCacheDir, "${spec.id}.txt")
                    if (!content.isNullOrBlank()) {
                        runCatching { cacheFile.writeText(content) }
                        downloadedLists.add(content)
                        successCount++
                    } else if (cacheFile.exists() && cacheFile.length() > 0) {
                        downloadedLists.add(cacheFile.readText())
                    }
                }

                if (downloadedLists.isEmpty()) {
                    _uiState.value = _uiState.value.copy(
                        isUpdatingLists = false,
                        updateStatusMessage = "Update failed: check internet connection"
                    )
                    return@launch
                }

                _uiState.value = _uiState.value.copy(
                    updateStatusMessage = "Compiling $successCount lists inside Brave Rust engine..."
                )

                val diskResources = File(workDir, CUSTOM_RESOURCES_FILE)
                val resourcesJson = runCatching {
                    if (diskResources.exists() && diskResources.length() > 0) diskResources.readText()
                    else appContext.assets.open(ASSET_RESOURCES).bufferedReader().use { it.readText() }
                }.getOrNull()

                val ok = BraveAdBlockNativeBridge.nativeHotSwapFromLists(
                    handle = h,
                    lists = downloadedLists.toTypedArray(),
                    customRules = buildCombinedCustomRules(_uiState.value.customRulesText),
                    resourcesJson = resourcesJson,
                    optimize = true
                )

                if (ok) {
                    BraveAdBlockNativeBridge.nativeSerializeEngine(h)?.let { serialized ->
                        if (serialized.isNotEmpty()) {
                            File(workDir, CUSTOM_DAT_FILE).writeBytes(serialized)
                        }
                    }
                    BraveAdBlockNativeBridge.nativeSerializePopupEngine(h)?.let { pSerialized ->
                        if (pSerialized.isNotEmpty()) {
                            File(workDir, CUSTOM_POPUP_DAT_FILE).writeBytes(pSerialized)
                        }
                    }
                    val now = System.currentTimeMillis()
                    prefs.setString(PREF_LAST_UPDATED, now.toString())
                    _uiState.value = _uiState.value.copy(
                        isUpdatingLists = false,
                        lastUpdatedTimestamp = now,
                        updateStatusMessage = "Updated $successCount Brave/uBlock/AdGuard filters cleanly!"
                    )
                } else {
                    _uiState.value = _uiState.value.copy(
                        isUpdatingLists = false,
                        updateStatusMessage = "Rust compilation failed during hot-swap"
                    )
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Error updating filter lists", t)
                _uiState.value = _uiState.value.copy(
                    isUpdatingLists = false,
                    updateStatusMessage = "Update error: ${t.message}"
                )
            }
        }
    }

    private fun fetchUrlText(url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "SwiftBrowser-BraveAdBlockRust/1.0")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed fetching filter list $url: ${e.message}")
            null
        }
    }

    fun extractHost(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return runCatching {
            val uri = Uri.parse(url)
            uri.host?.lowercase()
        }.getOrNull()
    }
}
