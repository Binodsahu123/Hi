package com.swift.browser.audioengine

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.webkit.WebView
import com.swift.browser.audioengine.engine.AudioSessionEngine
import com.swift.browser.audioengine.engine.PlaybackOwner
import com.swift.browser.audioengine.service.AudioPlaybackService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class AudioPlaybackLifecycleRegressionTest {

    private lateinit var app: Application
    private lateinit var notificationManager: NotificationManager

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        notificationManager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        AudioSessionEngine.getInstance(app).resetForTest()
        WebMediaPlaybackController.stopWebMedia()
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
    }

    @After
    fun tearDown() {
        WebMediaPlaybackController.stopWebMedia()
        AudioSessionEngine.getInstance(app).resetForTest()
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
    }

    @Test
    fun idlePauseStartCommand_doesNotEnterForegroundAndStopsSelf() {
        val controller = Robolectric.buildService(AudioPlaybackService::class.java).create()
        val service = controller.get()
        val shadowService = shadowOf(service)

        val idleIntent = Intent(app, AudioPlaybackService::class.java).apply {
            action = "com.swift.browser.WEB_MEDIA_UPDATE"
            putExtra("MEDIA_SOURCE", "WEB_MEDIA")
            putExtra("TAB_ID", "tab-google")
            putExtra("TITLE", "Untitled | Google")
            putExtra("URL", "https://www.google.com")
            putExtra("PLAYING", false)
        }

        val startMode = service.onStartCommand(idleIntent, 0, 1)
        assertEquals(Service.START_NOT_STICKY, startMode)
        assertNull(shadowService.lastForegroundNotification)
        assertTrue(shadowService.isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun activePlaybackThenPause_demotesFromForegroundWithSwipeableNotification() {
        val controller = Robolectric.buildService(AudioPlaybackService::class.java).create()
        val service = controller.get()
        val shadowService = shadowOf(service)

        val wv = WebView(app)
        WebMediaPlaybackController.registerWebView("tab-music", wv)

        val playIntent = Intent(app, AudioPlaybackService::class.java).apply {
            action = "com.swift.browser.WEB_MEDIA_UPDATE"
            putExtra("MEDIA_SOURCE", "WEB_MEDIA")
            putExtra("TAB_ID", "tab-music")
            putExtra("TITLE", "My Song")
            putExtra("URL", "https://music.example.com/song")
            putExtra("PLAYING", true)
        }
        val playMode = service.onStartCommand(playIntent, 0, 1)
        assertEquals(Service.START_NOT_STICKY, playMode)
        assertEquals(7753, shadowService.lastForegroundNotificationId)
        assertNotNull(shadowService.lastForegroundNotification)
        assertFalse(shadowService.isForegroundStopped)

        val pauseIntent = Intent(app, AudioPlaybackService::class.java).apply {
            action = "com.swift.browser.WEB_MEDIA_UPDATE"
            putExtra("MEDIA_SOURCE", "WEB_MEDIA")
            putExtra("TAB_ID", "tab-music")
            putExtra("TITLE", "My Song")
            putExtra("URL", "https://music.example.com/song")
            putExtra("PLAYING", false)
            putExtra("USER_PAUSED", true)
        }
        service.onStartCommand(pauseIntent, 0, 2)

        // Demoted from foreground (clears Android Active Apps), swipe-dismissible paused card shown
        assertTrue(shadowService.isForegroundStopped)
        val pausedNotification = shadowOf(notificationManager).getNotification(7753)
        assertNotNull(pausedNotification)
        assertNotNull(pausedNotification.deleteIntent)
        assertEquals(0, pausedNotification.flags and Notification.FLAG_ONGOING_EVENT)
        controller.destroy()
    }

    @Test
    fun webMediaEndedBroadcast_stopsServiceAndClearsState() {
        val controller = Robolectric.buildService(AudioPlaybackService::class.java).create()
        val service = controller.get()
        val shadowService = shadowOf(service)

        val wv = WebView(app)
        WebMediaPlaybackController.registerWebView("tab-ended", wv)

        val playIntent = Intent(app, AudioPlaybackService::class.java).apply {
            action = "com.swift.browser.WEB_MEDIA_UPDATE"
            putExtra("MEDIA_SOURCE", "WEB_MEDIA")
            putExtra("TAB_ID", "tab-ended")
            putExtra("TITLE", "Ending Track")
            putExtra("URL", "https://music.example.com/track")
            putExtra("PLAYING", true)
        }
        service.onStartCommand(playIntent, 0, 1)
        assertTrue(WebMediaPlaybackController.hasActiveWebMedia())

        app.sendBroadcast(Intent("com.swift.browser.WEB_MEDIA_ENDED").apply {
            setPackage(app.packageName)
            putExtra("TAB_ID", "tab-ended")
        })
        ShadowLooper.runUiThreadTasks()

        assertTrue(shadowService.isStoppedBySelf)
        assertFalse(WebMediaPlaybackController.hasActiveWebMedia())
        assertEquals(PlaybackOwner.NONE, AudioSessionEngine.getInstance(app).activeOwner)
        assertNull(shadowOf(notificationManager).getNotification(7753))
        controller.destroy()
    }

    @Test
    fun unregisterActiveTab_clearsStateAndBroadcastsWebMediaEnded() {
        val wv = WebView(app)
        WebMediaPlaybackController.registerWebView("tab-close", wv)
        WebMediaPlaybackController.updateMediaState(
            tabId = "tab-close",
            webView = wv,
            title = "Closing Song",
            playing = true,
            url = "https://music.example.com/closing"
        )
        assertTrue(WebMediaPlaybackController.hasActiveWebMedia())

        WebMediaPlaybackController.unregisterWebView("tab-close")

        assertFalse(WebMediaPlaybackController.hasActiveWebMedia())
        assertNull(WebMediaPlaybackController.activeTabId)
        val broadcasts = shadowOf(app).broadcastIntents
        val endedBroadcast = broadcasts.lastOrNull { it.action == "com.swift.browser.WEB_MEDIA_ENDED" }
        assertNotNull(endedBroadcast)
        assertEquals("tab-close", endedBroadcast?.getStringExtra("TAB_ID"))
    }

    @Test
    fun onTaskRemoved_preservesActivelyPlayingMusic_andStopsPausedService() {
        // Case 1: Actively playing -> background music MUST survive swipe-from-recents
        val playingController = Robolectric.buildService(AudioPlaybackService::class.java).create()
        val playingService = playingController.get()
        val wv = WebView(app)
        WebMediaPlaybackController.registerWebView("tab-bg", wv)

        playingService.onStartCommand(Intent(app, AudioPlaybackService::class.java).apply {
            action = "com.swift.browser.WEB_MEDIA_UPDATE"
            putExtra("MEDIA_SOURCE", "WEB_MEDIA")
            putExtra("TAB_ID", "tab-bg")
            putExtra("TITLE", "Background Music")
            putExtra("URL", "https://music.example.com/bg")
            putExtra("PLAYING", true)
        }, 0, 1)

        playingService.onTaskRemoved(Intent())
        assertFalse(shadowOf(playingService).isStoppedBySelf)

        // Case 2: Paused -> swipe-from-recents MUST cleanly stop service & clear notification
        playingService.onStartCommand(Intent(app, AudioPlaybackService::class.java).apply {
            action = "com.swift.browser.WEB_MEDIA_UPDATE"
            putExtra("MEDIA_SOURCE", "WEB_MEDIA")
            putExtra("TAB_ID", "tab-bg")
            putExtra("TITLE", "Background Music")
            putExtra("URL", "https://music.example.com/bg")
            putExtra("PLAYING", false)
            putExtra("USER_PAUSED", true)
        }, 0, 2)

        playingService.onTaskRemoved(Intent())
        assertTrue(shadowOf(playingService).isStoppedBySelf)
        assertNull(shadowOf(notificationManager).getNotification(7753))
        playingController.destroy()
    }
}
