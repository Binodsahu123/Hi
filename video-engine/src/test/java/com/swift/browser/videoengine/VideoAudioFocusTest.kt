package com.swift.browser.videoengine

import android.content.Context
import android.media.AudioManager
import com.swift.browser.audioengine.engine.AudioFocusState
import com.swift.browser.audioengine.engine.AudioSessionEngine
import com.swift.browser.audioengine.engine.PlaybackOwner
import com.swift.browser.videoengine.core.VideoPlayerEngine
import com.swift.browser.videoengine.model.VideoItem
import org.junit.After
import org.junit.Assert.assertEquals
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
class VideoAudioFocusTest {

    private lateinit var context: Context
    private lateinit var sessionEngine: AudioSessionEngine

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        sessionEngine = AudioSessionEngine.getInstance(context)
        sessionEngine.resetForTest()
    }

    @After
    fun tearDown() {
        VideoPlayerEngine.getInstance(context).stop()
        sessionEngine.resetForTest()
    }

    @Test
    fun videoPlayerEngine_respectsTransientLossGainAndUserPause() {
        val engine = VideoPlayerEngine.getInstance(context)
        val item = VideoItem(
            id = "v1",
            title = "Sample Clip",
            path = "/storage/emulated/0/Movies/sample.mp4",
            size = 1024L,
            sizeFormatted = "1 KB",
            mimeType = "video/mp4",
            folder = "Movies",
            dateAdded = 0L,
            duration = 60_000L,
            durationFormatted = "01:00",
            thumbnailUri = ""
        )

        engine.play(item)
        // Wait briefly for Main dispatcher coroutine in Robolectric
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals(PlaybackOwner.LOCAL_VIDEO, sessionEngine.activeOwner)
        assertTrue(engine.isPlaying.value)

        // Another app requests transient focus -> Video pauses cleanly
        sessionEngine.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(engine.isPlaying.value)
        assertTrue(sessionEngine.pausedDueToAudioFocus)
        assertEquals(AudioFocusState.LOST_TRANSIENT, sessionEngine.focusState)

        // Focus returns -> Video resumes automatically
        sessionEngine.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(engine.isPlaying.value)
        assertFalse(sessionEngine.pausedDueToAudioFocus)

        // User explicitly pauses -> Focus gain later must NOT auto-resume
        engine.pause()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(engine.isPlaying.value)
        assertTrue(sessionEngine.pausedByUser)

        sessionEngine.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        sessionEngine.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(engine.isPlaying.value)
    }
}
