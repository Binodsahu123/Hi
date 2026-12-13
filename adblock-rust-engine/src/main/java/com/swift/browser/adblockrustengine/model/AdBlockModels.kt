package com.swift.browser.adblockrustengine.model

data class AdBlockMatchDecision(
    val shouldBlock: Boolean,
    val isImportant: Boolean = false,
    val redirectDataUri: String? = null,
    val rewrittenUrl: String? = null,
    val matchedFilter: String? = null,
    val exceptionFilter: String? = null
)

data class CosmeticResources(
    val hideSelectors: List<String> = emptyList(),
    val injectedScript: String = "",
    val genericHide: Boolean = false,
    val proceduralActionsJson: String = "",
    val exceptionsJoined: String = "",
    val cspDirectives: String = "",
    val scriptletCallsJson: String = ""
)

data class FilterListSpec(
    val id: String,
    val name: String,
    val description: String,
    val url: String,
    val defaultEnabled: Boolean = true,
    val isTrusted: Boolean = true
)

data class BlockedRequestLog(
    val timestampMs: Long = System.currentTimeMillis(),
    val host: String,
    val pageUrl: String,
    val requestUrl: String,
    val resourceType: String,
    val action: String, // "BLOCKED", "REDIRECTED", "YOUTUBE_AD_DEFUSED", "POPUP_BLOCKED", "URL_CLEANED", "DEBOUNCE"
    val rule: String? = null
)

data class AdBlockUiState(
    val isInitialized: Boolean = false,
    val isNativeLoaded: Boolean = false,
    val nativeVersion: String = "Loading...",
    val isGlobalEnabled: Boolean = true,
    val isCosmeticFilteringEnabled: Boolean = true,
    val isScriptletsEnabled: Boolean = true,
    val isYouTubeShieldEnabled: Boolean = true,
    val isAggressiveMode: Boolean = true,
    val isFingerprintShieldEnabled: Boolean = true,
    val isUrlSanitizerEnabled: Boolean = true,
    val isBlockThirdPartyCookies: Boolean = true,
    val isUpdatingLists: Boolean = false,
    val updateStatusMessage: String? = null,
    val lastUpdatedTimestamp: Long = 0L,
    val totalLifetimeBlocked: Long = 0L,
    val sessionBlocked: Long = 0L,
    val whitelistedHosts: Set<String> = emptySet(),
    val customRulesText: String = "",
    val enabledListIds: Set<String> = emptySet(),
    val recentBlockedLogs: List<BlockedRequestLog> = emptyList()
)
