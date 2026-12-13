package com.swift.browser.notificationengine

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class AndroidNotificationBridgeMediaTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
    }

    @Test
    fun pausedReportBeforeAnyPlayback_neverStartsServiceOrBroadcasts() {
        val bridge = AndroidNotificationBridge(
            context = app,
            tabId = "tab-google",
            isIncognito = false
        )

        bridge.onMediaStateChangedWithReason(
            playing = false,
            title = "Untitled | Google",
            url = "https://www.google.com",
            positionMs = 0L,
            durationMs = 0L,
            artworkUrl = "",
            pausedByUser = false
        )

        assertNull(shadowOf(app).nextStartedService)
        assertTrue(shadowOf(app).broadcastIntents.isEmpty())
    }

    @Test
    fun playingStartsService_pauseOnlyBroadcasts_andMediaEndedResetsSession() {
        val bridge = AndroidNotificationBridge(
            context = app,
            tabId = "tab-yt",
            isIncognito = false
        )

        // 1. Real playback starts AudioPlaybackService
        bridge.onMediaStateChangedWithReason(
            playing = true,
            title = "Real Song",
            url = "https://m.youtube.com/watch?v=abc",
            positionMs = 1000L,
            durationMs = 180000L,
            artworkUrl = "",
            pausedByUser = false
        )

        val startedService = shadowOf(app).nextStartedService
        assertNotNull(startedService)
        assertEquals(
            "com.swift.browser.audioengine.service.AudioPlaybackService",
            startedService?.component?.className
        )
        assertEquals(true, startedService?.getBooleanExtra("PLAYING", false))

        // 2. Subsequent pause sends broadcast ONLY — does NOT call startService/startForegroundService
        bridge.onMediaStateChangedWithReason(
            playing = false,
            title = "Real Song",
            url = "https://m.youtube.com/watch?v=abc",
            positionMs = 5000L,
            durationMs = 180000L,
            artworkUrl = "",
            pausedByUser = true
        )
        assertNull(shadowOf(app).nextStartedService)
        val pauseBroadcast = shadowOf(app).broadcastIntents.lastOrNull {
            it.action == "com.swift.browser.WEB_MEDIA_UPDATE"
        }
        assertNotNull(pauseBroadcast)
        assertEquals(false, pauseBroadcast?.getBooleanExtra("PLAYING", true))

        // 3. onMediaEnded dispatches WEB_MEDIA_ENDED and resets session
        bridge.onMediaEnded()
        val endedBroadcast = shadowOf(app).broadcastIntents.lastOrNull {
            it.action == "com.swift.browser.WEB_MEDIA_ENDED"
        }
        assertNotNull(endedBroadcast)
        assertEquals("tab-yt", endedBroadcast?.getStringExtra("TAB_ID"))

        // 4. Further idle pause report after ended is ignored again
        val countBefore = shadowOf(app).broadcastIntents.size
        bridge.onMediaStateChangedWithReason(
            playing = false,
            title = "Real Song",
            url = "https://m.youtube.com/watch?v=abc",
            positionMs = 0L,
            durationMs = 0L,
            artworkUrl = "",
            pausedByUser = false
        )
        assertEquals(countBefore, shadowOf(app).broadcastIntents.size)
        assertNull(shadowOf(app).nextStartedService)
    }
}
