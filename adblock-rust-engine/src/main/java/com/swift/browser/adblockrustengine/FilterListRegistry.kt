package com.swift.browser.adblockrustengine

import com.swift.browser.adblockrustengine.model.FilterListSpec

/**
 * Full official Brave Browser catalog lists (EasyList, EasyPrivacy, uAssets filters 2020-2026 +
 * general + mobile + quick-fixes + unbreak + badware + resource-abuse + annoyances + Fanboy +
 * AdGuard Mobile + Brave-specific/social/sugarcoat/android/firstparty/experimental).
 */
object FilterListRegistry {
    const val CATALOG_VERSION = 6

    val SUPPLEMENTAL_YOUTUBE_RULES = """
        tv.youtube.com,www.youtube.com,m.youtube.com,youtube-nocookie.com##+js(brave-yt-sabr-fix)
        tv.youtube.com,www.youtube.com,m.youtube.com##+js(brave-fix)
        ||googlevideo.com/videoplayback*oad=${'$'}xhr,media,ping,other
        m.youtube.com,www.youtube.com##+js(set-constant, ytInitialPlayerResponse.adBreakHeartbeatParams, undefined)
        m.youtube.com##+js(json-prune, playerResponse.adPlacements playerResponse.playerAds playerResponse.adSlots playerResponse.adBreakHeartbeatParams adPlacements playerAds adSlots adBreakHeartbeatParams)
        m.youtube.com##+js(json-prune-fetch-response, adPlacements adSlots playerAds adBreakHeartbeatParams playerResponse.adPlacements playerResponse.playerAds playerResponse.adSlots playerResponse.adBreakHeartbeatParams [].playerResponse.adPlacements [].playerResponse.adSlots [].playerResponse.playerAds, , propsToMatch, /\/youtubei\/v1\/(?:player|next|browse|get_watch|ad_break|reel_watch_sequence)/)
        m.youtube.com##+js(json-prune-xhr-response, adPlacements adSlots playerAds adBreakHeartbeatParams playerResponse.adPlacements playerResponse.playerAds playerResponse.adSlots [].playerResponse.adPlacements [].playerResponse.adSlots, , propsToMatch, /\/youtubei\/v1\/(?:player|next|browse|get_watch|ad_break|reel_watch_sequence)/)
        m.youtube.com##+js(trusted-replace-xhr-response, /"adPlacements.*?("adSlots"|"adBreakHeartbeatParams")/gms, ${'$'}1, /\/player(?:\?.+)?$|get_watch|ad_break/)
        m.youtube.com##+js(trusted-rpfr, /"(adPlacements|adSlots|playerAds|adBreakHeartbeatParams)"/g, '"__pruned_${'$'}1"', /player|get_watch|ad_break/)
    """.trimIndent()

    val DEFAULT_LISTS: List<FilterListSpec> = listOf(
        FilterListSpec(
            id = "easylist",
            name = "EasyList",
            description = "Primary international ad-blocking & popup filter list.",
            url = "https://easylist.to/easylist/easylist.txt"
        ),
        FilterListSpec(
            id = "easyprivacy",
            name = "EasyPrivacy",
            description = "Blocks telemetry, tracking pixels, and cross-site analytics.",
            url = "https://easylist.to/easylist/easyprivacy.txt"
        ),
        FilterListSpec(
            id = "ubo_filters",
            name = "uBlock Origin Filters",
            description = "Core uBO filters & scriptlet rules.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters.txt"
        ),
        FilterListSpec(
            id = "ubo_filters_general",
            name = "uBlock Filters — General",
            description = "Generic 3p ad-network, popunder & streaming scriptlet rules.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters-general.txt"
        ),
        FilterListSpec(
            id = "ubo_filters_mobile",
            name = "uBlock Filters — Mobile",
            description = "Mobile YouTube & mobile web ad-blocking rules.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters-mobile.txt"
        ),
        FilterListSpec(
            id = "ubo_quick_fixes",
            name = "uBlock Quick Fixes (YouTube & Streaming)",
            description = "Rapid-response rules targeting YouTube, Twitch & anti-adblock.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/quick-fixes.txt"
        ),
        FilterListSpec(
            id = "ubo_privacy",
            name = "uBlock Privacy",
            description = "Tracker & URL parameter stripping rules.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/privacy.txt"
        ),
        FilterListSpec(
            id = "ubo_unbreak",
            name = "uBlock Unbreak",
            description = "Site-compatibility exception rules.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/unbreak.txt"
        ),
        FilterListSpec(
            id = "ubo_badware",
            name = "uBlock Badware Risks",
            description = "Blocks malicious & fraudulent ad domains.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/badware.txt"
        ),
        FilterListSpec(
            id = "ubo_resource_abuse",
            name = "uBlock Resource Abuse",
            description = "Blocks cryptominers and background CPU abusers.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/resource-abuse.txt"
        ),
        FilterListSpec(
            id = "ubo_link_shorteners",
            name = "uBlock Link Shorteners",
            description = "Defuses ad-interstitial link shortener traps.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/ubo-link-shorteners.txt"
        ),
        FilterListSpec(
            id = "ubo_filters_2026",
            name = "uBlock Archive (2026)",
            description = "2026 archived uBlock Origin filter rules.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters-2026.txt"
        ),
        FilterListSpec(
            id = "ubo_filters_2025",
            name = "uBlock Archive (2025)",
            description = "2025 archived uBlock Origin filter rules.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters-2025.txt"
        ),
        FilterListSpec(
            id = "ubo_filters_2024",
            name = "uBlock Archive (2024)",
            description = "2024 rules including video streaming & adult popup/VAST fixes.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters-2024.txt"
        ),
        FilterListSpec(
            id = "ubo_filters_2023",
            name = "uBlock Archive (2023)",
            description = "2023 archived uBlock Origin filter rules.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters-2023.txt"
        ),
        FilterListSpec(
            id = "ubo_filters_2022",
            name = "uBlock Archive (2022)",
            description = "2022 archived uBlock Origin filter rules.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters-2022.txt"
        ),
        FilterListSpec(
            id = "ubo_filters_2021",
            name = "uBlock Archive (2021)",
            description = "2021 archived uBlock Origin filter rules.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters-2021.txt"
        ),
        FilterListSpec(
            id = "ubo_filters_2020",
            name = "uBlock Archive (2020)",
            description = "2020 archived uBlock Origin filter rules.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters-2020.txt"
        ),
        FilterListSpec(
            id = "fanboy_annoyance",
            name = "Fanboy's Annoyance List (uBO)",
            description = "Blocks banners, overlays, popups & promo modals.",
            url = "https://secure.fanboy.co.nz/fanboy-annoyance_ubo.txt"
        ),
        FilterListSpec(
            id = "ubo_annoyances_others",
            name = "uBlock Annoyances — Others",
            description = "Anti-overlay and distraction removal rules.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/annoyances-others.txt"
        ),
        FilterListSpec(
            id = "ubo_annoyances_cookies",
            name = "uBlock Annoyances — Cookies",
            description = "Blocks intrusive cookie consent overlays.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/annoyances-cookies.txt"
        ),
        FilterListSpec(
            id = "adguard_mobile",
            name = "AdGuard Mobile Ads (uBO format)",
            description = "Specialized mobile web, adult streaming & redirect/overlay ad rules.",
            url = "https://filters.adtidy.org/extension/ublock/filters/11.txt"
        ),
        FilterListSpec(
            id = "adguard_base",
            name = "AdGuard Base Ads (uBO format)",
            description = "Global AdGuard flagship list blocking ads, VAST video ads & anti-adblock across all sites.",
            url = "https://filters.adtidy.org/extension/ublock/filters/2.txt"
        ),
        FilterListSpec(
            id = "adguard_tracking",
            name = "AdGuard Tracking Extended (469k Rules)",
            description = "Optional mega-list of 469k+ tracking & analytics hosts (download on demand).",
            url = "https://filters.adtidy.org/extension/ublock/filters/3.txt",
            defaultEnabled = false
        ),
        FilterListSpec(
            id = "adguard_popups",
            name = "AdGuard Popups Filter",
            description = "Blocks intrusive popups, popunders & click-hijacks on all websites.",
            url = "https://filters.adtidy.org/extension/ublock/filters/19.txt"
        ),
        FilterListSpec(
            id = "adguard_annoyances",
            name = "AdGuard Annoyances Filter",
            description = "Removes floating widgets, cookie banners & app-install prompts across the web.",
            url = "https://filters.adtidy.org/extension/ublock/filters/14.txt"
        ),
        FilterListSpec(
            id = "brave_specific",
            name = "Brave Specific Rules",
            description = "Brave-maintained web & YouTube compatibility rules.",
            url = "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/brave-specific.txt"
        ),
        FilterListSpec(
            id = "brave_android",
            name = "Brave Android Specific",
            description = "Android mobile compatibility fixes.",
            url = "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/brave-android-specific.txt"
        ),
        FilterListSpec(
            id = "brave_firstparty",
            name = "Brave First-Party Ads",
            description = "First-party tracking and promoted ad containers.",
            url = "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/brave-firstparty.txt"
        ),
        FilterListSpec(
            id = "brave_sugarcoat",
            name = "Brave Sugarcoat",
            description = "Replaces bundled ad SDKs cleanly without breaking pages.",
            url = "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/brave-sugarcoat.txt"
        ),
        FilterListSpec(
            id = "brave_social",
            name = "Brave Social & Trackers",
            description = "Blocks social widget trackers.",
            url = "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/brave-social.txt"
        ),
        FilterListSpec(
            id = "brave_experimental",
            name = "Brave Experimental (YouTube BG & Fixes)",
            description = "Latest Brave YouTube and streaming anti-adblock rules.",
            url = "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/experimental.txt"
        ),
        FilterListSpec(
            id = "brave_unbreak",
            name = "Brave Root Unbreak",
            description = "Brave compatibility exception list.",
            url = "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-unbreak.txt"
        ),
        FilterListSpec(
            id = "brave_lists_unbreak",
            name = "Brave Regional/Lists Unbreak",
            description = "Additional Brave unbreak exceptions.",
            url = "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/brave-unbreak.txt"
        ),
        FilterListSpec(
            id = "urlhaus",
            name = "URLhaus Malware Blocklist",
            description = "Blocks known malware distribution URLs.",
            url = "https://malware-filter.gitlab.io/malware-filter/urlhaus-filter-agh-online.txt"
        ),
        FilterListSpec(
            id = "peter_lowe",
            name = "Peter Lowe's Ad & Tracker List",
            description = "Compact curated list of ad and tracking hostnames.",
            url = "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&showintro=0&mimetype=plaintext"
        ),
        FilterListSpec(
            id = "indianlist",
            name = "IndianList (Hindi & Indian Regional Ads)",
            description = "Blocks regional Indian & Hindi website/streaming ad servers.",
            url = "https://easylist-downloads.adblockplus.org/indianlist.txt"
        ),
        FilterListSpec(
            id = "adguard_trackparam",
            name = "AdGuard Tracking Parameter Stripping",
            description = "Removes tracking URL query params via Brave \$removeparam rules.",
            url = "https://raw.githubusercontent.com/AdguardTeam/FiltersRegistry/master/filters/filter_17_TrackParam/filter.txt"
        ),
        FilterListSpec(
            id = "ubo_privacy_removeparam",
            name = "uBlock Privacy Removeparam",
            description = "Strips utm, gclid, fbclid, and click-tracking query params.",
            url = "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/privacy-removeparam.txt"
        ),
        FilterListSpec(
            id = "fanboy_cookiemonster",
            name = "Fanboy's Cookie Consent Blocker",
            description = "Hides annoying GDPR / cookie banner popups.",
            url = "https://secure.fanboy.co.nz/fanboy-cookiemonster_ubo.txt"
        ),
        FilterListSpec(
            id = "brave_cookie_specific",
            name = "Brave Cookie Specific Rules",
            description = "Brave site fixes for broken cookie consent overlays.",
            url = "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/brave-cookie-specific.txt"
        ),
        FilterListSpec(
            id = "fanboy_newsletter",
            name = "Fanboy Newsletter Blocker",
            description = "Blocks email signup / newsletter overlay popups.",
            url = "https://secure.fanboy.co.nz/fanboy-newsletter.txt"
        ),
        FilterListSpec(
            id = "fanboy_mobile_notifications",
            name = "Mobile App Promo Blocker",
            description = "Removes 'Open in App' prompts on mobile websites.",
            url = "https://secure.fanboy.co.nz/fanboy-mobile-notifications.txt"
        ),
        FilterListSpec(
            id = "fanboy_ai_suggestions",
            name = "Fanboy AI Suggestions Blocker",
            description = "Hides intrusive AI prompt widgets across web portals.",
            url = "https://raw.githubusercontent.com/easylist/easylist/refs/heads/master/fanboy-addon/fanboy_ai_suggestions.txt"
        ),
        FilterListSpec(
            id = "fanboy_social",
            name = "Fanboy Social Media Blocker",
            description = "Blocks embedded social share buttons and tracking widgets.",
            url = "https://easylist-downloads.adblockplus.org/fanboy-social.txt"
        ),
        FilterListSpec(
            id = "admiral_trackers",
            name = "Admiral Anti-AdBlock Tracker List",
            description = "Blocks Admiral recovery & anti-adblock telemetry hosts.",
            url = "https://raw.githubusercontent.com/easylist/easylist/refs/heads/master/easyprivacy/easyprivacy_trackingservers_admiral.txt"
        ),
        FilterListSpec(
            id = "brave_firstparty_regional",
            name = "Brave First-Party Regional Rules",
            description = "Regional first-party tracker protections maintained by Brave.",
            url = "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/brave-firstparty-regional.txt"
        ),
        FilterListSpec(
            id = "brave_firstparty_cname",
            name = "Brave First-Party CNAME Trackers",
            description = "Blocks 16,900+ CNAME-cloaked first-party analytics & tracking hosts.",
            url = "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/brave-firstparty-cname.txt"
        )
    )
}
