package com.swift.browser.audioengine

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.webkit.WebView
import com.swift.browser.audioengine.engine.AudioFocusState
import com.swift.browser.audioengine.engine.AudioSessionEngine
import com.swift.browser.audioengine.engine.FocusCallbacks
import com.swift.browser.audioengine.engine.FocusPauseReason
import com.swift.browser.audioengine.engine.PlaybackOwner
import com.swift.browser.audioengine.service.AudioPlaybackService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class AudioFocusCoordinatorTest {

    private lateinit var context: Context
    private lateinit var sessionEngine: AudioSessionEngine
    private lateinit var audioManager: AudioManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        sessionEngine = AudioSessionEngine.getInstance(context)
        sessionEngine.resetForTest()
        WebMediaPlaybackController.stopWebMedia()
        audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    @After
    fun tearDown() {
        WebMediaPlaybackController.stopWebMedia()
        sessionEngine.resetForTest()
    }

    @Test
    fun nativeTransientLoss_pausesAndAutoResumesOnGain() {
        var pausedTransientFlags = mutableListOf<Boolean>()
        var resumeCount = 0
        var duckFactors = mutableListOf<Float>()
        var unduckCount = 0

        val result = sessionEngine.requestNativeFocus(
            owner = PlaybackOwner.LOCAL_AUDIO,
            callbacks = FocusCallbacks(
                onPauseForFocusLoss = { isTransient -> pausedTransientFlags.add(isTransient) },
                onResumeOnFocusGain = { resumeCount++ },
                onDuck = { factor -> duckFactors.add(factor) },
                onUnduck = { unduckCount++ }
            )
        )
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, result)
        assertEquals(PlaybackOwner.LOCAL_AUDIO, sessionEngine.activeOwner)

        // Simulate Instagram Reel requesting AUDIOFOCUS_GAIN_TRANSIENT
        sessionEngine.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(listOf(true), pausedTransientFlags)
        assertTrue(sessionEngine.pausedDueToAudioFocus)
        assertFalse(sessionEngine.pausedByUser)
        assertEquals(AudioFocusState.LOST_TRANSIENT, sessionEngine.focusState)
        assertEquals(0, resumeCount)

        // Simulate Instagram Reel paused/muted/closed -> Android delivers AUDIOFOCUS_GAIN
        sessionEngine.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1, resumeCount)
        assertFalse(sessionEngine.pausedDueToAudioFocus)
        assertEquals(AudioFocusState.GRANTED, sessionEngine.focusState)

        // Simulate navigation prompt CAN_DUCK -> regain
        sessionEngine.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertEquals(listOf(0.2f), duckFactors)
        assertEquals(AudioFocusState.DUCKED, sessionEngine.focusState)

        sessionEngine.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1, unduckCount)
        assertEquals(1, resumeCount) // Ducking should NOT re-trigger onResumeOnFocusGain
    }

    @Test
    fun userExplicitPause_blocksAutoResumeWhenFocusGainArrives() {
        var resumeCount = 0
        var transientPauseCount = 0

        val result = sessionEngine.requestNativeFocus(
            owner = PlaybackOwner.LOCAL_AUDIO,
            callbacks = FocusCallbacks(
                onPauseForFocusLoss = { transientPauseCount++ },
                onResumeOnFocusGain = { resumeCount++ }
            )
        )
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, result)

        // User manually pauses playback before switching apps
        sessionEngine.onUserPaused(PlaybackOwner.LOCAL_AUDIO)
        assertTrue(sessionEngine.pausedByUser)
        assertFalse(sessionEngine.pausedDueToAudioFocus)
        assertEquals(FocusPauseReason.USER_PAUSED, sessionEngine.pauseReason)

        // Even if another app triggers transient loss + gain later, MUST NOT auto-resume!
        sessionEngine.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(0, transientPauseCount)
        sessionEngine.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(0, resumeCount)
    }

    @Test
    fun permanentAudioFocusLoss_pausesAbandonsAndDoesNotAutoResume() {
        var permanentFlags = mutableListOf<Boolean>()
        var resumeCount = 0

        val granted = sessionEngine.requestNativeFocus(
            owner = PlaybackOwner.LOCAL_AUDIO,
            callbacks = FocusCallbacks(
                onPauseForFocusLoss = { isTransient -> permanentFlags.add(isTransient) },
                onResumeOnFocusGain = { resumeCount++ }
            )
        )
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, granted)

        sessionEngine.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(listOf(false), permanentFlags)
        assertFalse(sessionEngine.pausedDueToAudioFocus)
        assertEquals(FocusPauseReason.AUDIO_FOCUS_LOSS_PERMANENT, sessionEngine.pauseReason)
        assertEquals(AudioFocusState.LOST_PERMANENT, sessionEngine.focusState)

        // Even if a stray AUDIOFOCUS_GAIN fires later, permanent loss must NOT auto-resume
        sessionEngine.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(0, resumeCount)
    }

    @Test
    fun delayedAudioFocusGain_startsPlaybackOnceFocusIsGranted() {
        val shadowAm = shadowOf(audioManager)
        shadowAm.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_DELAYED)

        var resumeCount = 0
        val result = sessionEngine.requestNativeFocus(
            owner = PlaybackOwner.LOCAL_AUDIO,
            callbacks = FocusCallbacks(
                onPauseForFocusLoss = {},
                onResumeOnFocusGain = { resumeCount++ }
            )
        )
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_DELAYED, result)
        assertTrue(sessionEngine.delayedFocusPending)
        assertEquals(AudioFocusState.DELAYED, sessionEngine.focusState)
        assertEquals(0, resumeCount)

        // Phone call finishes -> OS grants AUDIOFOCUS_GAIN
        sessionEngine.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(1, resumeCount)
        assertFalse(sessionEngine.delayedFocusPending)
        assertEquals(AudioFocusState.GRANTED, sessionEngine.focusState)
    }

    @Test
    fun becomingNoisy_pausesPlaybackAndDisablesAutoResume() {
        var switchPaused = 0
        var resumeCount = 0

        sessionEngine.requestNativeFocus(
            owner = PlaybackOwner.LOCAL_AUDIO,
            callbacks = FocusCallbacks(
                onPauseForFocusLoss = {},
                onPauseForSwitch = { switchPaused++ },
                onResumeOnFocusGain = { resumeCount++ }
            )
        )

        sessionEngine.handleBecomingNoisy()
        assertEquals(1, switchPaused)
        assertTrue(sessionEngine.pausedByUser)
        assertEquals(FocusPauseReason.BECOMING_NOISY, sessionEngine.pauseReason)

        sessionEngine.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(0, resumeCount)
    }

    @Test
    fun internalPlayerArbitration_webMediaStopsNativeAudioAndDoesNotSelfStealFocus() {
        var nativeSwitchPaused = 0
        sessionEngine.requestNativeFocus(
            owner = PlaybackOwner.LOCAL_AUDIO,
            callbacks = FocusCallbacks(
                onPauseForFocusLoss = {},
                onPauseForSwitch = { nativeSwitchPaused++ },
                onResumeOnFocusGain = {}
            )
        )
        assertEquals(PlaybackOwner.LOCAL_AUDIO, sessionEngine.activeOwner)

        // Starting WebView YouTube media pauses LocalAudio AND hands focus ownership cleanly to WEB_MEDIA
        val wv = WebView(context)
        WebMediaPlaybackController.updateMediaState(
            tabId = "tab-yt-1",
            webView = wv,
            title = "YouTube Song",
            playing = true,
            url = "https://m.youtube.com/watch?v=abc",
            posMs = 45_000L,
            durMs = 200_000L
        )
        assertEquals(1, nativeSwitchPaused)
        assertEquals(PlaybackOwner.WEB_MEDIA, sessionEngine.activeOwner)
        assertTrue(WebMediaPlaybackController.shouldKeepBackgroundWebViewAlive(context))

        // Focus-induced pause in background (Instagram takes focus -> USER_PAUSED=false)
        WebMediaPlaybackController.updateMediaState(
            tabId = "tab-yt-1",
            webView = wv,
            title = "YouTube Song",
            playing = false,
            url = "https://m.youtube.com/watch?v=abc",
            posMs = 45_500L,
            durMs = 200_000L,
            pausedByUserHint = false
        )
        assertFalse(WebMediaPlaybackController.isMediaPlaying)
        assertTrue(WebMediaPlaybackController.isPausedByAudioFocus)
        assertFalse(WebMediaPlaybackController.isPausedByUser)
        // WebView stays alive while suspended solely by OS audio focus so Chromium OnResume works
        assertTrue(WebMediaPlaybackController.shouldKeepBackgroundWebViewAlive(context))
        assertEquals(45_500L, WebMediaPlaybackController.currentPositionMs)

        // User-initiated pause DOES NOT keep focus-auto-resume alive
        WebMediaPlaybackController.updateMediaState(
            tabId = "tab-yt-1",
            webView = wv,
            title = "YouTube Song",
            playing = false,
            url = "https://m.youtube.com/watch?v=abc",
            posMs = 46_000L,
            durMs = 200_000L,
            pausedByUserHint = true
        )
        assertTrue(WebMediaPlaybackController.isPausedByUser)
        assertFalse(WebMediaPlaybackController.isPausedByAudioFocus)
        assertFalse(WebMediaPlaybackController.shouldKeepBackgroundWebViewAlive(context))
    }

    @Test
    fun audioPlaybackService_processesWebMediaFocusAndNoisyUpdatesWithoutCrashing() {
        val controller = Robolectric.buildService(AudioPlaybackService::class.java).create()
        val service = controller.get()

        val wv = WebView(context)
        WebMediaPlaybackController.registerWebView("tab-1", wv)

        val playIntent = Intent(context, AudioPlaybackService::class.java).apply {
            action = "com.swift.browser.WEB_MEDIA_UPDATE"
            putExtra("MEDIA_SOURCE", "WEB_MEDIA")
            putExtra("TAB_ID", "tab-1")
            putExtra("TITLE", "Focus Track")
            putExtra("URL", "https://m.youtube.com/watch?v=123")
            putExtra("PLAYING", true)
            putExtra("POSITION_MS", 12_000L)
            putExtra("DURATION_MS", 180_000L)
            putExtra("USER_PAUSED", false)
        }
        service.onStartCommand(playIntent, 0, 1)
        assertTrue(WebMediaPlaybackController.isMediaPlaying)
        assertEquals(PlaybackOwner.WEB_MEDIA, sessionEngine.activeOwner)

        // OS focus pause arrives with PLAYING=false, USER_PAUSED=false
        val focusPauseIntent = Intent(context, AudioPlaybackService::class.java).apply {
            action = "com.swift.browser.WEB_MEDIA_UPDATE"
            putExtra("MEDIA_SOURCE", "WEB_MEDIA")
            putExtra("TAB_ID", "tab-1")
            putExtra("TITLE", "Focus Track")
            putExtra("URL", "https://m.youtube.com/watch?v=123")
            putExtra("PLAYING", false)
            putExtra("POSITION_MS", 13_450L)
            putExtra("DURATION_MS", 180_000L)
            putExtra("USER_PAUSED", false)
        }
        service.onStartCommand(focusPauseIntent, 0, 2)
        assertFalse(WebMediaPlaybackController.isMediaPlaying)
        assertTrue(WebMediaPlaybackController.isPausedByAudioFocus)
        assertFalse(WebMediaPlaybackController.isPausedByUser)
        assertEquals(13_450L, WebMediaPlaybackController.currentPositionMs)

        // Close/Stop cleans up ownership
        val stopIntent = Intent(context, AudioPlaybackService::class.java).apply {
            action = "ACTION_CLOSE"
            putExtra("MEDIA_SOURCE", "WEB_MEDIA")
        }
        service.onStartCommand(stopIntent, 0, 3)
        assertEquals(PlaybackOwner.NONE, sessionEngine.activeOwner)
        controller.destroy()
    }
}
