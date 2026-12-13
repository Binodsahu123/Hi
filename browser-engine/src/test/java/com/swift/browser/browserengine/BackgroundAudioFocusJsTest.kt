package com.swift.browser.browserengine

import android.content.Context
import android.webkit.WebView
import com.swift.browser.audioengine.WebMediaPlaybackController
import com.swift.browser.audioengine.engine.AudioSessionEngine
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class BackgroundAudioFocusJsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        AudioSessionEngine.getInstance(context).resetForTest()
        WebMediaPlaybackController.stopWebMedia()
    }

    @After
    fun tearDown() {
        WebMediaPlaybackController.stopWebMedia()
        AudioSessionEngine.getInstance(context).resetForTest()
    }

    @Test
    fun compatibilityScript_doesNotForcePlayWhenBackgroundAudioFocusPausesMedia() {
        val capturedJs = mutableListOf<String>()
        val recordingWebView = object : WebView(context) {
            override fun evaluateJavascript(script: String, resultCallback: android.webkit.ValueCallback<String>?) {
                capturedJs.add(script)
            }
        }

        SwiftCompatibilityEngine.injectCompatibilityLayer(
            view = recordingWebView,
            url = "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
            context = context,
            isDesktopMode = false
        )

        val compatScript = capturedJs.firstOrNull { it.contains("monitorMediaElements") } ?: ""
        assertTrue("Expected media compatibility script to be injected", compatScript.isNotEmpty())

        // Must never fight Chromium AudioFocus suspension with background targetMedia.play() or setInterval auto-play
        assertFalse(
            "pause listener must not force targetMedia.play() in background",
            compatScript.contains("targetMedia.play()")
        )
        assertFalse(
            "monitorMediaElements interval must not force media.play() when backgrounded",
            compatScript.contains("window.__swiftBgActive && window.__swiftWasPlaying && !window.__swiftUserPaused && !media.ended")
        )
        // Must preserve __swiftFocusPaused and report pause reason via onMediaStateChangedWithReason
        assertTrue(compatScript.contains("window.__swiftFocusPaused"))
        assertTrue(compatScript.contains("onMediaStateChangedWithReason"))
        assertTrue(compatScript.contains("var userTouchedPage = !window.__swiftBgActive"))
    }

    @Test
    fun youtubeBgPlayScriptlet_respectsBgActiveAndFocusPause() {
        val bundleStream = java.io.File(
            "../adblock-rust-engine/src/main/assets/adblock/scriptlets_bundle.js"
        )
        val text = bundleStream.readText()
        val marker = "REG[\"brave-video-bg-play-update.js\"]"
        val start = text.indexOf(marker)
        assertTrue("brave-video-bg-play-update.js must exist in bundle", start >= 0)
        val snippet = text.substring(start, minOf(text.length, start + 4500))
        assertTrue(
            "brave-video-bg-play-update must guard against __swiftUserPaused, __swiftFocusPaused, and __swiftBgActive",
            snippet.contains("if (window.__swiftUserPaused || window.__swiftFocusPaused || window.__swiftBgActive) return;")
        )
    }

    @Test
    fun browserWebView_keepsWindowVisibleWhenFocusSuspendedAndNotUserPaused() {
        val wv = BrowserWebView(context, tabId = "tab-bg-test")
        WebMediaPlaybackController.updateMediaState(
            tabId = "tab-bg-test",
            webView = wv,
            title = "YouTube Track",
            playing = true,
            url = "https://m.youtube.com/watch?v=123"
        )
        assertTrue(WebMediaPlaybackController.shouldKeepBackgroundWebViewAlive(context))

        // Focus-suspended -> still kept alive so Chromium can resume on AUDIOFOCUS_GAIN
        WebMediaPlaybackController.updateMediaState(
            tabId = "tab-bg-test",
            webView = wv,
            title = "YouTube Track",
            playing = false,
            url = "https://m.youtube.com/watch?v=123",
            pausedByUserHint = false
        )
        assertTrue(WebMediaPlaybackController.shouldKeepBackgroundWebViewAlive(context))

        // User paused -> WebView can freeze normally in background
        WebMediaPlaybackController.updateMediaState(
            tabId = "tab-bg-test",
            webView = wv,
            title = "YouTube Track",
            playing = false,
            url = "https://m.youtube.com/watch?v=123",
            pausedByUserHint = true
        )
        assertFalse(WebMediaPlaybackController.shouldKeepBackgroundWebViewAlive(context))
    }
}
