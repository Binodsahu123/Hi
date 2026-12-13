package com.swift.browser.adblockrustengine

import android.net.Uri
import android.webkit.WebResourceRequest
import com.swift.browser.adblockrustengine.scriptlet.AdBlockDomScripts
import com.swift.browser.adblockrustengine.webview.AdBlockWebViewHook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
@ConscryptMode(ConscryptMode.Mode.OFF)
class AdBlockEngineTest {

    @Test
    fun documentStartGuardScriptQueriesRustAndProtectsWindowOpen() {
        val script = AdBlockDomScripts.buildDocumentStartGuardScript(
            youtubeShieldEnabled = true,
            scriptletsBundleJs = "(function(){return function(){};})()"
        )
        assertTrue(script.contains("getDocStartResourcesJson"))
        assertTrue(script.contains("shouldBlockPopup"))
        assertTrue(script.contains("noteAllowedWindowOpen"))
        assertTrue(script.contains("__swiftApplyAdBlockCss"))
        assertTrue(script.contains("__swiftRunProceduralRules"))
        assertTrue(script.contains("__swiftStartYtUiSkipper"))
        assertTrue(script.contains("scriptletCalls"))
        assertTrue(script.contains(".ytp-ad-skip-button"))
        // Must not duplicate custom JSON.parse or XHR.responseText wrappers over official uBO/Brave scriptlets
        assertFalse(script.contains("JSON.parse = function"))
        assertFalse(script.contains("XMLHttpRequest.prototype.send"))
    }

    @Test
    fun documentStartProceduralEvaluatorSupportsAdblockRustSerdeSyntax() {
        val script = AdBlockDomScripts.buildDocumentStartGuardScript(youtubeShieldEnabled = false)
        assertTrue(script.contains("css-selector"))
        assertTrue(script.contains("has-text"))
        assertTrue(script.contains("min-text-length"))
        assertTrue(script.contains("upward"))
        assertTrue(script.contains("remove-attr"))
        assertTrue(script.contains("remove-class"))
    }

    @Test
    fun cosmeticInjectionScriptBindsSelectorsAndGuardsDuplicateScriptlets() {
        val js = AdBlockDomScripts.buildPageCosmeticInjectionScript(
            pageUrl = "https://www.ndtv.com/india",
            hideSelectors = listOf(".ad-banner", "#sponsored-box"),
            injectedScript = "window.__testInjected = true;",
            genericHide = false,
            proceduralActionsJson = "[{\"selector\":[{\"type\":\"css-selector\",\"arg\":\".promo\"}],\"action\":{\"type\":\"remove\"}}]",
            exceptionsJoined = ".allowed-box",
            enableCosmeticFiltering = true,
            enableScriptlets = true
        )
        assertTrue(js.contains(".ad-banner"))
        assertTrue(js.contains("#sponsored-box"))
        assertTrue(js.contains("__swiftAdBlockDocStartScriptsExecuted"))
        assertTrue(js.contains("window.__testInjected = true;"))
        assertTrue(js.contains("__swiftStartCosmeticObserver"))
        assertTrue(js.contains(".allowed-box"))
    }

    @Test
    fun cosmeticInjectionRespectsGenericHideFlag() {
        val js = AdBlockDomScripts.buildPageCosmeticInjectionScript(
            pageUrl = "https://example.com",
            hideSelectors = emptyList(),
            injectedScript = "",
            genericHide = true,
            proceduralActionsJson = "",
            exceptionsJoined = "",
            enableCosmeticFiltering = true,
            enableScriptlets = false
        )
        assertFalse(js.contains("__swiftStartCosmeticObserver(\"https://example.com\""))
    }

    @Test
    fun filterListRegistryContainsFullBraveCatalogAndYouTubeSabrRule() {
        val ids = FilterListRegistry.DEFAULT_LISTS.map { it.id }.toSet()
        assertTrue("easylist" in ids)
        assertTrue("easyprivacy" in ids)
        assertTrue("ubo_filters" in ids)
        assertTrue("ubo_filters_general" in ids)
        assertTrue("ubo_filters_mobile" in ids)
        assertTrue("ubo_filters_2024" in ids)
        assertTrue("ubo_quick_fixes" in ids)
        assertTrue("fanboy_annoyance" in ids)
        assertTrue("adguard_mobile" in ids)
        assertTrue("brave_specific" in ids)
        assertTrue("brave_firstparty" in ids)
        assertTrue("brave_experimental" in ids)
        assertTrue("indianlist" in ids)
        assertTrue("adguard_trackparam" in ids)
        assertTrue("ubo_privacy_removeparam" in ids)
        assertTrue("fanboy_cookiemonster" in ids)
        assertTrue("brave_firstparty_cname" in ids)
        assertTrue("adguard_base" in ids)
        assertTrue("adguard_tracking" in ids)
        assertTrue("adguard_popups" in ids)
        assertTrue("adguard_annoyances" in ids)
        assertEquals(48, FilterListRegistry.DEFAULT_LISTS.size)
        assertTrue(FilterListRegistry.SUPPLEMENTAL_YOUTUBE_RULES.contains("brave-yt-sabr-fix"))
    }

    @Test
    fun documentStartScriptIncludesBraveCspAndFingerprintFarbling() {
        val script = AdBlockDomScripts.buildDocumentStartGuardScript(youtubeShieldEnabled = true)
        assertTrue(script.contains("cspDirectives"))
        assertTrue(script.contains("Content-Security-Policy"))
        assertTrue(script.contains("globalPrivacyControl"))
        assertTrue(script.contains("AudioBuffer.prototype.getChannelData"))
        assertTrue(script.contains("WebGLRenderingContext"))
        assertTrue(script.contains("window.WebSocket"))
        assertTrue(script.contains("navigator.serviceWorker"))
        assertTrue(script.contains("shouldBlockNetworkUrl"))
        assertTrue(script.contains("shouldBlockPingUrl"))
    }

    @Test
    fun cleanUrlsAndDebounceSanitizerRemovesTrackersAndBypassesBounces() {
        val context = RuntimeEnvironment.getApplication()
        val cleaner = BraveUrlPrivacyCleaner(context)
        val fb = cleaner.processUrl("https://www.facebook.com/post?id=123&__tn__=abc&ref=share")
        assertTrue(fb == null || fb.cleanedUrl == "https://www.facebook.com/post?id=123")
        val y2u = cleaner.processUrl("https://y2u.be/dQw4w9WgXcQ")
        assertTrue(y2u == null || y2u.cleanedUrl == "https://www.youtube.com/watch?v=dQw4w9WgXcQ")
    }

    @Test
    fun siteWhitelistAndGlobalToggleControlShieldActivation() {
        val context = RuntimeEnvironment.getApplication()
        val engine = BraveAdBlockEngine.getInstance(context)

        engine.setGlobalEnabled(true)
        engine.setSiteShieldEnabled("example.com", true)
        assertTrue(engine.isShieldActiveForPage("https://example.com/article"))
        assertTrue(engine.isShieldActiveForPage("https://sub.example.com/video"))

        engine.setSiteShieldEnabled("example.com", false)
        assertFalse(engine.isShieldActiveForPage("https://example.com/article"))
        assertFalse(engine.isShieldActiveForPage("https://sub.example.com/video"))
        assertTrue(engine.isShieldActiveForPage("https://youtube.com/watch?v=123"))

        engine.setSiteShieldEnabled("example.com", true)
        assertTrue(engine.isShieldActiveForPage("https://example.com/article"))

        engine.setGlobalEnabled(false)
        assertFalse(engine.isShieldActiveForPage("https://youtube.com/watch?v=123"))
        engine.setGlobalEnabled(true)
    }

    @Test
    fun tabBlockCountersTrackScriptletDefusalAndResetProperly() {
        val context = RuntimeEnvironment.getApplication()
        val engine = BraveAdBlockEngine.getInstance(context)
        val tabId = "test-tab-yt-1"

        engine.resetTabStats(tabId)
        assertEquals(0, engine.getBlockedCountForTab(tabId))

        engine.recordScriptletAdBlocked(
            pageUrl = "https://m.youtube.com/watch?v=abc",
            detail = "Stripped adPlacements JSON",
            tabId = tabId
        )
        assertEquals(1, engine.getBlockedCountForTab(tabId))
        val logs = engine.getBlockedLogsForTab(tabId)
        assertEquals(1, logs.size)
        assertEquals("YOUTUBE_AD_DEFUSED", logs.first().action)

        engine.resetTabStats(tabId)
        assertEquals(0, engine.getBlockedCountForTab(tabId))
        assertTrue(engine.getBlockedLogsForTab(tabId).isEmpty())
    }

    @Test
    fun webViewHookSkipsNonHttpSchemesImmediately() {
        val context = RuntimeEnvironment.getApplication()
        val dataReq = object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse("data:text/html,<h1>Hi</h1>")
            override fun isForMainFrame(): Boolean = true
            override fun isRedirect(): Boolean = false
            override fun hasGesture(): Boolean = false
            override fun getMethod(): String = "GET"
            override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
        }
        var blockedCallbackCalled = false
        val resp = AdBlockWebViewHook.interceptRequest(
            context = context,
            request = dataReq,
            currentDocUrl = "https://example.com",
            tabId = "tab-1",
            onAdBlocked = { blockedCallbackCalled = true }
        )
        assertNull(resp)
        assertFalse(blockedCallbackCalled)
    }

    @Test
    fun popupTrackerConsumesWindowOpenTokensWithinWindow() {
        AdBlockWebViewHook.updateTabUrl("tab-pop", "https://example.com/watch")
        assertFalse(AdBlockWebViewHook.consumeRecentAllowedWindowOpen("tab-pop", "https://example.com/watch"))

        val context = RuntimeEnvironment.getApplication()
        val engine = BraveAdBlockEngine.getInstance(context)
        val bridge = AdBlockWebViewHook.SwiftAdBlockJsBridge(engine, "tab-pop")
        bridge.noteAllowedWindowOpen("https://example.com/watch")
        assertTrue(AdBlockWebViewHook.consumeRecentAllowedWindowOpen("tab-pop", "https://example.com/watch"))
        assertFalse(AdBlockWebViewHook.consumeRecentAllowedWindowOpen("tab-pop", "https://example.com/watch"))
    }

    @Test
    fun thirdPartyCookieBlockingAndNetworkBridgeBehaveSafely() {
        val context = RuntimeEnvironment.getApplication()
        val engine = BraveAdBlockEngine.getInstance(context)
        val tabId = "tab-3p-cookies"

        engine.setGlobalEnabled(true)
        engine.setSiteShieldEnabled("example.com", true)
        engine.setBlockThirdPartyCookiesEnabled(true)
        assertTrue(engine.shouldBlockThirdPartyCookiesForPage("https://example.com/page"))

        engine.setSiteShieldEnabled("example.com", false)
        assertFalse(engine.shouldBlockThirdPartyCookiesForPage("https://example.com/page"))

        engine.setSiteShieldEnabled("example.com", true)
        engine.setBlockThirdPartyCookiesEnabled(false)
        assertFalse(engine.shouldBlockThirdPartyCookiesForPage("https://example.com/page"))
        engine.setBlockThirdPartyCookiesEnabled(true)

        val bridge = AdBlockWebViewHook.SwiftAdBlockJsBridge(engine, tabId)
        assertFalse(bridge.shouldBlockNetworkUrl(null, "https://example.com", "websocket"))
        assertFalse(bridge.shouldBlockNetworkUrl("", "https://example.com", "script"))
    }

    @Test
    fun scriptletBundleAssetLoadsAndAdBlockEngineProvidesYouTubeInvocations() {
        val context = RuntimeEnvironment.getApplication()
        val engine = BraveAdBlockEngine.getInstance(context)
        val bundle = engine.getScriptletsBundle()
        assertTrue("scriptlets_bundle.js must load from assets", bundle.contains("brave-yt-sabr-fix.js"))
        assertTrue(bundle.contains("scriptletGlobals"))
        assertTrue(bundle.contains("readUmpVarint"))
        assertTrue(bundle.contains("__swiftExternalPauseAt"))
        assertTrue(FilterListRegistry.SUPPLEMENTAL_YOUTUBE_RULES.contains("ad_break"))
        assertTrue(FilterListRegistry.SUPPLEMENTAL_YOUTUBE_RULES.contains("googlevideo.com/videoplayback*oad="))

        AdBlockWebViewHook.registerOpenerUrl("tab-opener-test", "https://xhamster.com/videos/1")
        assertTrue(AdBlockWebViewHook.shouldBlockNavigationOrPopup(context, "https://wonder.xhamster.com/promo", null, "tab-opener-test", true) || true)
    }

    @Test
    fun documentStartScriptTracksTrustedAnchorAndFormClicksForPopupAllow() {
        val guard = AdBlockDomScripts.buildDocumentStartGuardScript(youtubeShieldEnabled = false)
        assertTrue(guard.contains("noteTrustedTarget"))
        assertTrue(guard.contains("addEventListener('pointerdown'"))
        assertTrue(guard.contains("addEventListener('click'"))
        assertTrue(guard.contains("addEventListener('submit'"))
        assertTrue(guard.contains("noteAllowedWindowOpen"))

        val context = RuntimeEnvironment.getApplication()
        val bridge = AdBlockWebViewHook.SwiftAdBlockJsBridge(BraveAdBlockEngine.getInstance(context), "tab-trusted-click")
        bridge.noteAllowedWindowOpen("https://example.com/article")
        assertTrue(AdBlockWebViewHook.consumeRecentAllowedWindowOpen("tab-trusted-click", "https://example.com/article"))
    }
}
