package com.swift.browser.audioengine.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.swift.browser.audioengine.AudioPlayerEngine
import com.swift.browser.audioengine.WebMediaPlaybackController
import com.swift.browser.audioengine.engine.AudioSessionEngine
import com.swift.browser.audioengine.engine.PlaybackOwner
import com.swift.browser.audioengine.model.AudioState
import com.swift.browser.audioengine.model.PlaybackSource
import com.swift.browser.notificationengine.media.MediaNotificationEngine
import com.swift.browser.notificationengine.media.MediaNotificationReceiver
import com.swift.browser.notificationengine.media.MediaNotificationBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL

class AudioPlaybackService : Service() {

    private var mediaSession: MediaSessionCompat? = null
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private val serviceJob = Job()
    private val serviceScope = CoroutineScope(Dispatchers.Main + serviceJob)
    private lateinit var notificationEngine: MediaNotificationEngine
    private var isWebMediaMode = false
    private var lastLoadedArtworkUrl: String? = null
    private var cachedArtworkBitmap: Bitmap? = null
    @Volatile
    private var hasEnteredForeground = false
    private var idlePauseStopJob: Job? = null

    private val webMediaUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "com.swift.browser.WEB_MEDIA_UPDATE" -> {
                    val playing = intent.getBooleanExtra("PLAYING", false)
                    if (!playing && !hasEnteredForeground) {
                        return
                    }
                    handleWebMediaIntent(intent, updateForeground = true)
                }
                "com.swift.browser.WEB_MEDIA_ENDED" -> {
                    val endedTabId = intent.getStringExtra("TAB_ID")
                    val activeTabId = WebMediaPlaybackController.activeTabId
                    if (endedTabId.isNullOrBlank() || activeTabId == null || activeTabId == endedTabId) {
                        stopWebMediaService()
                    }
                }
            }
        }
    }

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                val sessionEngine = AudioSessionEngine.getInstance(applicationContext)
                val ownerBefore = sessionEngine.activeOwner
                sessionEngine.handleBecomingNoisy()
                if (ownerBefore == PlaybackOwner.WEB_MEDIA || isWebMediaMode) {
                    updateWebMetadataAndState(WebMediaPlaybackController.currentTitle, false, WebMediaPlaybackController.isPrivateSession)
                    showForegroundNotification(WebMediaPlaybackController.currentTitle, false, WebMediaPlaybackController.isPrivateSession)
                }
            }
        }
    }

    private fun resolveIsWebMediaMode(intent: Intent? = null): Boolean {
        val explicitSource = intent?.getStringExtra("MEDIA_SOURCE")
        if (explicitSource == "WEB_MEDIA") return true
        if (explicitSource == "LOCAL_AUDIO" || explicitSource == "ONLINE_MUSIC") return false
        return when (AudioSessionEngine.getInstance(applicationContext).activeOwner) {
            PlaybackOwner.WEB_MEDIA -> true
            PlaybackOwner.LOCAL_AUDIO, PlaybackOwner.LOCAL_VIDEO, PlaybackOwner.ONLINE_MUSIC -> false
            PlaybackOwner.NONE -> isWebMediaMode || WebMediaPlaybackController.hasActiveWebMedia(applicationContext)
        }
    }

    @Synchronized
    private fun updateWakeLock(isPlaying: Boolean) {
        try {
            if (isPlaying) {
                if (wakeLock == null) {
                    val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                    wakeLock = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "SwiftBrowser:AudioPlaybackWakeLock")
                }
                if (wakeLock?.isHeld == false) {
                    wakeLock?.acquire(10 * 60 * 1000L)
                }
            } else {
                if (wakeLock?.isHeld == true) {
                    wakeLock?.release()
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onCreate() {
        super.onCreate()
        notificationEngine = MediaNotificationEngine(this)
        ContextCompat.registerReceiver(
            this,
            webMediaUpdateReceiver,
            IntentFilter().apply {
                addAction("com.swift.browser.WEB_MEDIA_UPDATE")
                addAction("com.swift.browser.WEB_MEDIA_ENDED")
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        ContextCompat.registerReceiver(
            this,
            becomingNoisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_EXPORTED
        )

        MediaNotificationReceiver.onMediaAction = { action ->
            if (resolveIsWebMediaMode()) {
                isWebMediaMode = true
                handleWebMediaAction(action)
            } else {
                handleLocalOrOnlineAction(action)
            }
        }

        mediaSession = MediaSessionCompat(this, "AudioEnginePlaybackService").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    if (resolveIsWebMediaMode()) {
                        isWebMediaMode = true
                        WebMediaPlaybackController.playWebMedia()
                        updateWebMetadataAndState(WebMediaPlaybackController.currentTitle, true, WebMediaPlaybackController.isPrivateSession)
                        showForegroundNotification(WebMediaPlaybackController.currentTitle, true, WebMediaPlaybackController.isPrivateSession)
                    } else {
                        AudioPlayerEngine.getInstance(applicationContext).resume()
                    }
                }

                override fun onPause() {
                    if (resolveIsWebMediaMode()) {
                        isWebMediaMode = true
                        WebMediaPlaybackController.pauseWebMedia()
                        updateWebMetadataAndState(WebMediaPlaybackController.currentTitle, false, WebMediaPlaybackController.isPrivateSession)
                        showForegroundNotification(WebMediaPlaybackController.currentTitle, false, WebMediaPlaybackController.isPrivateSession)
                    } else {
                        AudioPlayerEngine.getInstance(applicationContext).pause()
                    }
                }

                override fun onSkipToNext() {
                    if (resolveIsWebMediaMode()) {
                        isWebMediaMode = true
                        WebMediaPlaybackController.seekWebMediaByDelta(10_000L) { newPos ->
                            updateWebPlaybackState(WebMediaPlaybackController.isMediaPlaying, newPos)
                        }
                    } else {
                        AudioPlayerEngine.getInstance(applicationContext).next()
                    }
                }

                override fun onSkipToPrevious() {
                    if (resolveIsWebMediaMode()) {
                        isWebMediaMode = true
                        WebMediaPlaybackController.seekWebMediaByDelta(-10_000L) { newPos ->
                            updateWebPlaybackState(WebMediaPlaybackController.isMediaPlaying, newPos)
                        }
                    } else {
                        AudioPlayerEngine.getInstance(applicationContext).previous()
                    }
                }

                override fun onSeekTo(pos: Long) {
                    if (resolveIsWebMediaMode()) {
                        isWebMediaMode = true
                        WebMediaPlaybackController.seekWebMedia(pos)
                        updateWebPlaybackState(WebMediaPlaybackController.isMediaPlaying, pos)
                    } else {
                        AudioPlayerEngine.getInstance(applicationContext).seekTo(pos.toInt())
                    }
                }

                override fun onStop() {
                    if (resolveIsWebMediaMode()) {
                        stopWebMediaService()
                    } else {
                        stopLocalMediaService(AudioPlayerEngine.getInstance(applicationContext))
                    }
                }
            })
            isActive = false
        }

        val engine = AudioPlayerEngine.getInstance(applicationContext)
        serviceScope.launch {
            engine.isPlaying.collect { isPlaying ->
                if (!resolveIsWebMediaMode()) {
                    if (!isPlaying && !hasEnteredForeground) {
                        return@collect
                    }
                    if (!isPlaying && engine.playbackState.value == AudioState.STOPPED && hasEnteredForeground) {
                        stopLocalMediaService(engine)
                        return@collect
                    }
                    mediaSession?.isActive = isPlaying || hasEnteredForeground
                    updatePlaybackState(isPlaying)
                    val track = engine.currentTrack.value
                    val title = track?.title ?: engine.onlineTitle.value.ifEmpty { "Audio Playback" }
                    showForegroundNotification(title, isPlaying, isPrivate = false)
                }
            }
        }

        serviceScope.launch {
            engine.isOnlinePlaying.collect { isOnlinePlaying ->
                if (!resolveIsWebMediaMode() && engine.playbackSource.value == PlaybackSource.ONLINE) {
                    if (!isOnlinePlaying && !hasEnteredForeground) {
                        return@collect
                    }
                    mediaSession?.isActive = isOnlinePlaying || hasEnteredForeground
                    updatePlaybackState(isOnlinePlaying)
                    val title = engine.onlineTitle.value.ifEmpty { "Online Music" }
                    showForegroundNotification(title, isOnlinePlaying, isPrivate = false)
                }
            }
        }

        serviceScope.launch {
            engine.onlineTitle.collect { onlineTitle ->
                if (!resolveIsWebMediaMode() && engine.playbackSource.value == PlaybackSource.ONLINE) {
                    if (!hasEnteredForeground && !engine.isOnlinePlaying.value) {
                        return@collect
                    }
                    val metadataBuilder = MediaMetadataCompat.Builder()
                        .putString(MediaMetadataCompat.METADATA_KEY_TITLE, onlineTitle)
                        .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, "Online Music")
                    mediaSession?.setMetadata(metadataBuilder.build())
                    showForegroundNotification(onlineTitle, engine.isOnlinePlaying.value, isPrivate = false)
                }
            }
        }

        serviceScope.launch {
            engine.currentTrack.collect { track ->
                if (!resolveIsWebMediaMode() && engine.playbackSource.value != PlaybackSource.ONLINE) {
                    if (!hasEnteredForeground && !engine.isPlaying.value) {
                        return@collect
                    }
                    track?.let {
                        val metadataBuilder = MediaMetadataCompat.Builder()
                            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, it.title)
                            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, it.artist ?: "Unknown Artist")
                            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, it.durationMs)
                        mediaSession?.setMetadata(metadataBuilder.build())
                        showForegroundNotification(it.title, engine.isPlaying.value, isPrivate = false)
                    }
                }
            }
        }
    }

    private fun handleWebMediaAction(action: String) {
        when (action) {
            "ACTION_PLAY_PAUSE" -> {
                if (WebMediaPlaybackController.isMediaPlaying) {
                    WebMediaPlaybackController.pauseWebMedia()
                    updateWebMetadataAndState(WebMediaPlaybackController.currentTitle, false, WebMediaPlaybackController.isPrivateSession)
                    showForegroundNotification(WebMediaPlaybackController.currentTitle, false, WebMediaPlaybackController.isPrivateSession)
                } else {
                    WebMediaPlaybackController.playWebMedia()
                    updateWebMetadataAndState(WebMediaPlaybackController.currentTitle, true, WebMediaPlaybackController.isPrivateSession)
                    showForegroundNotification(WebMediaPlaybackController.currentTitle, true, WebMediaPlaybackController.isPrivateSession)
                }
            }
            "ACTION_PLAY" -> {
                WebMediaPlaybackController.playWebMedia()
                updateWebMetadataAndState(WebMediaPlaybackController.currentTitle, true, WebMediaPlaybackController.isPrivateSession)
                showForegroundNotification(WebMediaPlaybackController.currentTitle, true, WebMediaPlaybackController.isPrivateSession)
            }
            "ACTION_PAUSE" -> {
                WebMediaPlaybackController.pauseWebMedia()
                updateWebMetadataAndState(WebMediaPlaybackController.currentTitle, false, WebMediaPlaybackController.isPrivateSession)
                showForegroundNotification(WebMediaPlaybackController.currentTitle, false, WebMediaPlaybackController.isPrivateSession)
            }
            "ACTION_NEXT" -> {
                WebMediaPlaybackController.seekWebMediaByDelta(10_000L) { newPos ->
                    updateWebPlaybackState(WebMediaPlaybackController.isMediaPlaying, newPos)
                }
            }
            "ACTION_PREVIOUS" -> {
                WebMediaPlaybackController.seekWebMediaByDelta(-10_000L) { newPos ->
                    updateWebPlaybackState(WebMediaPlaybackController.isMediaPlaying, newPos)
                }
            }
            "ACTION_CLOSE", "ACTION_STOP" -> {
                stopWebMediaService()
            }
        }
    }

    private fun cancelServiceNotificationAndForeground() {
        idlePauseStopJob?.cancel()
        idlePauseStopJob = null
        hasEnteredForeground = false
        updateWakeLock(false)
        mediaSession?.isActive = false
        MediaNotificationBridge.clearNotification(this)
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIFICATION_ID_MEDIA_PLAYBACK)
        } catch (_: Exception) {}
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
    }

    private fun stopWebMediaService() {
        WebMediaPlaybackController.stopWebMedia()
        isWebMediaMode = false
        cancelServiceNotificationAndForeground()
        stopSelf()
    }

    private fun handleLocalOrOnlineAction(action: String) {
        val engine = AudioPlayerEngine.getInstance(applicationContext)
        when (action) {
            "ACTION_PLAY_PAUSE" -> engine.togglePlayPause()
            "ACTION_PLAY" -> engine.resume()
            "ACTION_PAUSE" -> engine.pause()
            "ACTION_NEXT" -> engine.next()
            "ACTION_PREVIOUS" -> engine.previous()
            "ACTION_STOP", "ACTION_CLOSE" -> stopLocalMediaService(engine)
        }
    }

    private fun stopLocalMediaService(engine: AudioPlayerEngine) {
        engine.stop()
        cancelServiceNotificationAndForeground()
        stopSelf()
    }

    private fun handleWebMediaIntent(intent: Intent, updateForeground: Boolean) {
        isWebMediaMode = true
        mediaSession?.isActive = true

        val title = intent.getStringExtra("TITLE") ?: WebMediaPlaybackController.currentTitle
        val playing = intent.getBooleanExtra("PLAYING", WebMediaPlaybackController.isMediaPlaying)
        val url = intent.getStringExtra("URL") ?: WebMediaPlaybackController.currentUrl
        val tabId = intent.getStringExtra("TAB_ID") ?: (WebMediaPlaybackController.activeTabId ?: "")
        val isPrivate = intent.getBooleanExtra("IS_PRIVATE", WebMediaPlaybackController.isPrivateSession)
        val posMs = intent.getLongExtra("POSITION_MS", -1L)
        val durMs = intent.getLongExtra("DURATION_MS", -1L)
        val artUrl = intent.getStringExtra("ARTWORK_URL") ?: ""
        val pausedByUserHint = if (intent.hasExtra("USER_PAUSED")) {
            intent.getBooleanExtra("USER_PAUSED", false)
        } else null

        if (isPrivate || (url.isNotBlank() && url != WebMediaPlaybackController.currentUrl)) {
            if (artUrl != lastLoadedArtworkUrl) {
                cachedArtworkBitmap = null
                lastLoadedArtworkUrl = null
            }
        }

        WebMediaPlaybackController.updateMediaState(
            tabId = tabId,
            webView = null,
            title = title,
            playing = playing,
            url = url,
            posMs = posMs,
            durMs = durMs,
            artworkUrl = artUrl,
            isPrivate = isPrivate,
            pausedByUserHint = pausedByUserHint
        )

        val resolvedArt = WebMediaPlaybackController.currentArtworkUrl
        if (!isPrivate && resolvedArt.isNotBlank() && resolvedArt != lastLoadedArtworkUrl) {
            lastLoadedArtworkUrl = resolvedArt
            serviceScope.launch(Dispatchers.IO) {
                val bmp = fetchScaledArtwork(resolvedArt)
                if (bmp != null && lastLoadedArtworkUrl == resolvedArt) {
                    launch(Dispatchers.Main) {
                        if (!isWebMediaMode || (!hasEnteredForeground && !WebMediaPlaybackController.isMediaPlaying)) {
                            return@launch
                        }
                        cachedArtworkBitmap = bmp
                        updateWebMetadataAndState(
                            WebMediaPlaybackController.currentTitle,
                            WebMediaPlaybackController.isMediaPlaying,
                            WebMediaPlaybackController.isPrivateSession
                        )
                        showForegroundNotification(
                            WebMediaPlaybackController.currentTitle,
                            WebMediaPlaybackController.isMediaPlaying,
                            WebMediaPlaybackController.isPrivateSession
                        )
                    }
                }
            }
        }

        updateWebMetadataAndState(WebMediaPlaybackController.currentTitle, playing, isPrivate)
        if (updateForeground) {
            showForegroundNotification(WebMediaPlaybackController.currentTitle, playing, isPrivate)
        }
    }

    private fun fetchScaledArtwork(urlStr: String): Bitmap? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
                instanceFollowRedirects = true
            }
            conn.inputStream.use { input ->
                val raw = BitmapFactory.decodeStream(input) ?: return null
                val maxDim = 512
                if (raw.width > maxDim || raw.height > maxDim) {
                    val ratio = minOf(maxDim.toFloat() / raw.width, maxDim.toFloat() / raw.height)
                    Bitmap.createScaledBitmap(raw, (raw.width * ratio).toInt().coerceAtLeast(1), (raw.height * ratio).toInt().coerceAtLeast(1), true)
                } else {
                    raw
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun updateWebMetadataAndState(title: String, isPlaying: Boolean, isPrivate: Boolean) {
        val displayTitle = if (isPrivate) "Private Media" else title.ifBlank { "Web Media" }
        val metadataBuilder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, displayTitle)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, "Swift Browser")
        val durMs = WebMediaPlaybackController.durationMs
        if (durMs > 0L) {
            metadataBuilder.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durMs)
        }
        val art = if (isPrivate) null else cachedArtworkBitmap
        if (art != null) {
            metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
            metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, art)
        }
        mediaSession?.setMetadata(metadataBuilder.build())
        updateWebPlaybackState(isPlaying, WebMediaPlaybackController.currentPositionMs)
    }

    private fun updateWebPlaybackState(isPlaying: Boolean, positionMs: Long = WebMediaPlaybackController.currentPositionMs) {
        val state = if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        val speed = if (isPlaying) 1.0f else 0.0f
        val playbackState = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackStateCompat.ACTION_SEEK_TO or
                        PlaybackStateCompat.ACTION_STOP
            )
            .setState(state, positionMs.coerceAtLeast(0L), speed)
            .build()
        mediaSession?.setPlaybackState(playbackState)
    }

    private fun updatePlaybackState(isPlaying: Boolean) {
        val state = if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        val speed = if (isPlaying) 1.0f else 0.0f
        val engine = AudioPlayerEngine.getInstance(applicationContext)
        val playbackState = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackStateCompat.ACTION_SEEK_TO or
                        PlaybackStateCompat.ACTION_STOP
            )
            .setState(state, engine.currentPositionMs.value, speed)
            .build()
        mediaSession?.setPlaybackState(playbackState)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            cancelServiceNotificationAndForeground()
            stopSelf()
            return START_NOT_STICKY
        }

        val action = intent.action
        val isWebMedia = resolveIsWebMediaMode(intent)

        if (isWebMedia && (intent.getStringExtra("MEDIA_SOURCE") == "WEB_MEDIA" ||
                action in setOf("ACTION_PLAY_PAUSE", "ACTION_NEXT", "ACTION_PREVIOUS", "ACTION_CLOSE", "ACTION_PLAY", "ACTION_PAUSE", "ACTION_STOP"))) {
            isWebMediaMode = true
            if (action != null && action != "com.swift.browser.WEB_MEDIA_UPDATE") {
                handleWebMediaAction(action)
                if (action == "ACTION_CLOSE" || action == "ACTION_STOP" || !intent.hasExtra("PLAYING")) {
                    return START_NOT_STICKY
                }
            }
            if (intent.hasExtra("PLAYING")) {
                val playing = intent.getBooleanExtra("PLAYING", false)
                if (!playing && !hasEnteredForeground) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                handleWebMediaIntent(intent, updateForeground = true)
            } else {
                val currentlyPlaying = WebMediaPlaybackController.isMediaPlaying
                if (!currentlyPlaying && !hasEnteredForeground) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                updateWebMetadataAndState(WebMediaPlaybackController.currentTitle, currentlyPlaying, WebMediaPlaybackController.isPrivateSession)
                showForegroundNotification(WebMediaPlaybackController.currentTitle, currentlyPlaying, WebMediaPlaybackController.isPrivateSession)
            }
            return START_NOT_STICKY
        }

        isWebMediaMode = false
        val engine = AudioPlayerEngine.getInstance(applicationContext)
        when (action) {
            "ACTION_PLAY_PAUSE" -> engine.togglePlayPause()
            "ACTION_PLAY" -> engine.resume()
            "ACTION_PAUSE" -> engine.pause()
            "ACTION_NEXT" -> engine.next()
            "ACTION_PREVIOUS" -> engine.previous()
            "ACTION_STOP", "ACTION_CLOSE" -> {
                stopLocalMediaService(engine)
                return START_NOT_STICKY
            }
        }

        val isOnline = engine.playbackSource.value == PlaybackSource.ONLINE ||
                intent.getStringExtra("MEDIA_SOURCE") == "ONLINE_MUSIC"
        val track = if (isOnline) null else engine.currentTrack.value
        val title = if (isOnline) {
            intent.getStringExtra("TITLE") ?: engine.onlineTitle.value.ifEmpty { "Online Music" }
        } else {
            track?.title ?: intent.getStringExtra("TITLE") ?: "Audio Playback"
        }
        val explicitOnlineLaunch = action == null && intent.getStringExtra("MEDIA_SOURCE") == "ONLINE_MUSIC"
        val playing = if (isOnline) (engine.isOnlinePlaying.value || explicitOnlineLaunch) else engine.isPlaying.value
        if (!playing && !hasEnteredForeground) {
            stopSelf()
            return START_NOT_STICKY
        }
        showForegroundNotification(title, playing, isPrivate = false)
        return START_NOT_STICKY
    }

    private fun serviceActionPendingIntent(
        action: String,
        requestCode: Int,
        startInForeground: Boolean
    ): PendingIntent {
        val intent = Intent(this, AudioPlaybackService::class.java).apply { this.action = action }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && startInForeground) {
            PendingIntent.getForegroundService(this, requestCode, intent, flags)
        } else {
            PendingIntent.getService(this, requestCode, intent, flags)
        }
    }

    private fun scheduleIdlePauseCleanup() {
        idlePauseStopJob?.cancel()
        idlePauseStopJob = serviceScope.launch {
            delay(PAUSED_AUTO_STOP_TIMEOUT_MS)
            val engine = AudioPlayerEngine.getInstance(applicationContext)
            val stillPlaying = engine.isPlaying.value ||
                    engine.isOnlinePlaying.value ||
                    (isWebMediaMode && WebMediaPlaybackController.isMediaPlaying)
            if (!stillPlaying) {
                if (isWebMediaMode) {
                    stopWebMediaService()
                } else {
                    stopLocalMediaService(engine)
                }
            }
        }
    }

    private fun showForegroundNotification(title: String, isPlaying: Boolean, isPrivate: Boolean = false) {
        // Ensure no duplicate legacy notification (ID 7751) remains visible
        MediaNotificationBridge.clearNotification(this)
        updateWakeLock(isPlaying)

        if (!isPlaying && !hasEnteredForeground) {
            stopSelf()
            return
        }

        com.swift.browser.notificationengine.NotificationChannelManager.createNotificationChannels(this)
        val channelId = "swift_browser_media"

        val displayTitle = if (isPrivate) "Private Media" else title.ifBlank { "Web Media" }
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = launchIntent?.let {
            PendingIntent.getActivity(this, 700, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        val prevPending = serviceActionPendingIntent("ACTION_PREVIOUS", 701, startInForeground = false)
        val playPausePending = serviceActionPendingIntent("ACTION_PLAY_PAUSE", 702, startInForeground = !isPlaying)
        val nextPending = serviceActionPendingIntent("ACTION_NEXT", 703, startInForeground = false)
        val closePending = serviceActionPendingIntent("ACTION_CLOSE", 704, startInForeground = false)

        val builder = NotificationCompat.Builder(this, channelId)
            .setContentTitle(displayTitle)
            .setContentText("Swift Browser")
            .setSmallIcon(if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(if (isPrivate) NotificationCompat.VISIBILITY_PRIVATE else NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, "Rewind 10s", prevPending)
            .addAction(
                if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (isPlaying) "Pause" else "Play",
                playPausePending
            )
            .addAction(android.R.drawable.ic_media_next, "Forward 10s", nextPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Close", closePending)
            .setDeleteIntent(closePending)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .setOngoing(isPlaying)
        if (contentPending != null) {
            builder.setContentIntent(contentPending)
        }
        if (!isPrivate && cachedArtworkBitmap != null) {
            builder.setLargeIcon(cachedArtworkBitmap)
        }

        val notification = builder.build()

        if (isPlaying) {
            idlePauseStopJob?.cancel()
            idlePauseStopJob = null
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID_MEDIA_PLAYBACK,
                        notification,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                } else {
                    startForeground(NOTIFICATION_ID_MEDIA_PLAYBACK, notification)
                }
                hasEnteredForeground = true
            } catch (e: Exception) {
                e.printStackTrace()
            }
        } else {
            // Demote from foreground so Android's "Active apps" clears immediately when paused,
            // while keeping a swipe-dismissible paused media card briefly for quick resume.
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(false)
                }
            } catch (_: Exception) {}
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.notify(NOTIFICATION_ID_MEDIA_PLAYBACK, notification)
            } catch (_: SecurityException) {
            } catch (e: Exception) {
                e.printStackTrace()
            }
            scheduleIdlePauseCleanup()
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val engine = AudioPlayerEngine.getInstance(applicationContext)
        val activelyPlaying = engine.isPlaying.value ||
                engine.isOnlinePlaying.value ||
                (isWebMediaMode && WebMediaPlaybackController.isMediaPlaying)
        if (!activelyPlaying) {
            if (isWebMediaMode) {
                stopWebMediaService()
            } else {
                stopLocalMediaService(engine)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        idlePauseStopJob?.cancel()
        idlePauseStopJob = null
        hasEnteredForeground = false
        try {
            unregisterReceiver(webMediaUpdateReceiver)
        } catch (_: Exception) {}
        try {
            unregisterReceiver(becomingNoisyReceiver)
        } catch (_: Exception) {}
        updateWakeLock(false)
        serviceJob.cancel()
        mediaSession?.release()
        notificationEngine.clearNotification()
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIFICATION_ID_MEDIA_PLAYBACK)
        } catch (_: Exception) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val NOTIFICATION_ID_MEDIA_PLAYBACK = 7753
        private const val PAUSED_AUTO_STOP_TIMEOUT_MS = 90_000L
    }
}
