package com.swift.browser.audioengine.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.VisibleForTesting
import java.util.concurrent.ConcurrentHashMap

enum class PlaybackOwner {
    NONE,
    LOCAL_AUDIO,
    LOCAL_VIDEO,
    WEB_MEDIA,
    ONLINE_MUSIC
}

enum class FocusPauseReason {
    NONE,
    USER_PAUSED,
    AUDIO_FOCUS_LOSS_TRANSIENT,
    AUDIO_FOCUS_LOSS_PERMANENT,
    INTERNAL_SWITCH,
    BECOMING_NOISY
}

enum class AudioFocusState {
    NONE,
    GRANTED,
    DELAYED,
    DUCKED,
    LOST_TRANSIENT,
    LOST_PERMANENT
}

data class FocusCallbacks(
    val onPauseForFocusLoss: (isTransient: Boolean) -> Unit,
    val onPauseForSwitch: () -> Unit = { onPauseForFocusLoss(false) },
    val onResumeOnFocusGain: () -> Unit,
    val onDuck: (volumeFactor: Float) -> Unit = {},
    val onUnduck: () -> Unit = {}
)

/**
 * Single app-wide Audio Focus & Playback Arbitration Coordinator for Swift Browser.
 *
 * Manages native Android AudioFocusRequest (API 26+) and legacy AudioManager focus (API 24-25),
 * coordinates ownership across Local Audio, Local Video, Browser Web Media, and Online Music WebView
 * so internal players never clash with each other or Chromium's internal AudioFocusDelegateAndroid,
 * and ensures playback only auto-resumes when paused strictly by transient OS audio focus loss.
 */
class AudioSessionEngine(context: Context) {

    companion object {
        private const val TAG = "AudioSessionEngine"
        private const val DUCK_VOLUME_FACTOR = 0.2f

        @Volatile
        private var instance: AudioSessionEngine? = null

        fun getInstance(context: Context): AudioSessionEngine {
            val appCtx = context.applicationContext ?: context
            return instance?.also { it.refreshContextIfNeeded(appCtx) } ?: synchronized(this) {
                instance?.also { it.refreshContextIfNeeded(appCtx) }
                    ?: AudioSessionEngine(appCtx).also { instance = it }
            }
        }
    }

    @Volatile
    private var appContext: Context = context.applicationContext ?: context
    @Volatile
    private var audioManager: AudioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private fun refreshContextIfNeeded(newAppContext: Context) {
        if (appContext !== newAppContext) {
            synchronized(lock) {
                if (appContext !== newAppContext) {
                    appContext = newAppContext
                    audioManager = newAppContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                }
            }
        }
    }

    private var audioFocusRequest: AudioFocusRequest? = null
    private val ownerCallbacks = ConcurrentHashMap<PlaybackOwner, FocusCallbacks>()

    @Volatile
    var activeOwner: PlaybackOwner = PlaybackOwner.NONE
        private set

    @Volatile
    var focusState: AudioFocusState = AudioFocusState.NONE
        private set

    @Volatile
    var pauseReason: FocusPauseReason = FocusPauseReason.NONE
        private set

    @Volatile
    var pausedByUser: Boolean = false
        private set

    @Volatile
    var pausedDueToAudioFocus: Boolean = false
        private set

    @Volatile
    var delayedFocusPending: Boolean = false
        private set

    @Volatile
    var isDucked: Boolean = false
        private set

    @Volatile
    var isExternalAudioPlaying: Boolean = false
        private set

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        handleAudioFocusChange(focusChange)
    }

    init {
        registerExternalPlaybackObserver()
    }

    private fun registerExternalPlaybackObserver() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val myUid = Process.myUid()
                audioManager.registerAudioPlaybackCallback(
                    object : AudioManager.AudioPlaybackCallback() {
                        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                            val externalStarted = configs?.any { cfg ->
                                try {
                                    val stateMethod = cfg.javaClass.getMethod("getPlayerState")
                                    val uidMethod = cfg.javaClass.getMethod("getClientUid")
                                    val state = stateMethod.invoke(cfg) as? Int
                                    val uid = uidMethod.invoke(cfg) as? Int
                                    // AudioPlaybackConfiguration.PLAYER_STATE_STARTED == 2
                                    state == 2 && uid != null && uid != myUid
                                } catch (_: Throwable) {
                                    false
                                }
                            } ?: false
                            isExternalAudioPlaying = externalStarted
                        }
                    },
                    mainHandler
                )
            } catch (t: Throwable) {
                Log.w(TAG, "AudioPlaybackCallback registration unavailable: ${t.message}")
            }
        }
    }

    fun registerOwner(owner: PlaybackOwner, callbacks: FocusCallbacks) {
        if (owner != PlaybackOwner.NONE) {
            ownerCallbacks[owner] = callbacks
        }
    }

    /**
     * Requests OS audio focus for native media players (LocalAudioEngine / LocalVideoEngine).
     * Pauses any competing internal player first and abandons conflicting focus when switching.
     */
    fun requestNativeFocus(owner: PlaybackOwner, callbacks: FocusCallbacks): Int {
        require(owner == PlaybackOwner.LOCAL_AUDIO || owner == PlaybackOwner.LOCAL_VIDEO) {
            "requestNativeFocus is intended for native players; WebView owners use onWebMediaStarted"
        }

        val previousOwnerToPause: PlaybackOwner?
        synchronized(lock) {
            ownerCallbacks[owner] = callbacks
            previousOwnerToPause = if (activeOwner != PlaybackOwner.NONE && activeOwner != owner) activeOwner else null
            activeOwner = owner
            pausedByUser = false
            pausedDueToAudioFocus = false
            delayedFocusPending = false
            isDucked = false
            pauseReason = FocusPauseReason.NONE
        }

        previousOwnerToPause?.let { prev ->
            runOnMainIfNeeded { ownerCallbacks[prev]?.onPauseForSwitch?.invoke() }
        }

        val result = executeSystemFocusRequest()
        synchronized(lock) {
            when (result) {
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                    focusState = AudioFocusState.GRANTED
                    delayedFocusPending = false
                }
                AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                    focusState = AudioFocusState.DELAYED
                    delayedFocusPending = true
                }
                else -> {
                    focusState = AudioFocusState.NONE
                    delayedFocusPending = false
                }
            }
        }
        Log.i(TAG, "requestNativeFocus(owner=$owner) -> result=$result, state=$focusState")
        return result
    }

    /**
     * Backwards-compatible helper preserved for existing callers; delegates to LOCAL_AUDIO focus flow.
     */
    fun requestAudioFocus(onLoss: () -> Unit, onDuck: () -> Unit, onGain: () -> Unit): Boolean {
        val result = requestNativeFocus(
            owner = PlaybackOwner.LOCAL_AUDIO,
            callbacks = FocusCallbacks(
                onPauseForFocusLoss = { _ -> onLoss() },
                onPauseForSwitch = onLoss,
                onResumeOnFocusGain = onGain,
                onDuck = { _ -> onDuck() },
                onUnduck = {}
            )
        )
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    /**
     * Coordinates switching into WebView-backed playback (BrowserWebView or OnlineMusicWebView).
     * Pauses any native or rival web player and releases native AudioFocusRequest so
     * Chromium's internal AudioFocusDelegateAndroid owns focus without self-stealing.
     */
    fun onWebMediaStarted(owner: PlaybackOwner, callbacks: FocusCallbacks? = null) {
        require(owner == PlaybackOwner.WEB_MEDIA || owner == PlaybackOwner.ONLINE_MUSIC)
        val previousOwnerToPause: PlaybackOwner?
        synchronized(lock) {
            if (callbacks != null) {
                ownerCallbacks[owner] = callbacks
            }
            previousOwnerToPause = if (activeOwner != PlaybackOwner.NONE && activeOwner != owner) activeOwner else null
            activeOwner = owner
            pausedByUser = false
            pausedDueToAudioFocus = false
            delayedFocusPending = false
            isDucked = false
            pauseReason = FocusPauseReason.NONE
            focusState = AudioFocusState.GRANTED
        }

        // Release any native app AudioFocusRequest BEFORE/AS WebView plays so AudioSessionEngine
        // does not contend with Chromium's internal AudioFocusDelegateAndroid listener.
        abandonSystemFocusOnly()

        previousOwnerToPause?.let { prev ->
            runOnMainIfNeeded { ownerCallbacks[prev]?.onPauseForSwitch?.invoke() }
        }
        Log.d(TAG, "onWebMediaStarted(owner=$owner, pausedPrev=$previousOwnerToPause)")
    }

    fun onWebMediaPaused(owner: PlaybackOwner, byUser: Boolean) {
        synchronized(lock) {
            if (activeOwner == owner || activeOwner == PlaybackOwner.NONE) {
                if (byUser) {
                    pausedByUser = true
                    pausedDueToAudioFocus = false
                    delayedFocusPending = false
                    pauseReason = FocusPauseReason.USER_PAUSED
                    focusState = AudioFocusState.NONE
                } else {
                    pausedByUser = false
                    pausedDueToAudioFocus = true
                    pauseReason = FocusPauseReason.AUDIO_FOCUS_LOSS_TRANSIENT
                    focusState = AudioFocusState.LOST_TRANSIENT
                }
            }
        }
        Log.d(TAG, "onWebMediaPaused(owner=$owner, byUser=$byUser, reason=$pauseReason)")
    }

    fun onUserPaused(owner: PlaybackOwner) {
        synchronized(lock) {
            if (activeOwner == owner || activeOwner == PlaybackOwner.NONE) {
                pausedByUser = true
                pausedDueToAudioFocus = false
                delayedFocusPending = false
                isDucked = false
                pauseReason = FocusPauseReason.USER_PAUSED
                focusState = AudioFocusState.NONE
            }
        }
        if (owner == PlaybackOwner.LOCAL_AUDIO || owner == PlaybackOwner.LOCAL_VIDEO) {
            abandonSystemFocusOnly()
        }
        Log.i(TAG, "onUserPaused(owner=$owner) -> auto-resume disabled")
    }

    fun onOwnerStopped(owner: PlaybackOwner) {
        synchronized(lock) {
            if (activeOwner == owner) {
                activeOwner = PlaybackOwner.NONE
                pausedByUser = false
                pausedDueToAudioFocus = false
                delayedFocusPending = false
                isDucked = false
                pauseReason = FocusPauseReason.NONE
                focusState = AudioFocusState.NONE
            }
        }
        if (owner == PlaybackOwner.LOCAL_AUDIO || owner == PlaybackOwner.LOCAL_VIDEO) {
            abandonSystemFocusOnly()
        }
        Log.d(TAG, "onOwnerStopped(owner=$owner)")
    }

    fun handleBecomingNoisy() {
        val owner: PlaybackOwner
        val cb: FocusCallbacks?
        synchronized(lock) {
            owner = activeOwner
            cb = ownerCallbacks[owner]
            if (owner == PlaybackOwner.NONE) return
            pausedByUser = true
            pausedDueToAudioFocus = false
            delayedFocusPending = false
            isDucked = false
            pauseReason = FocusPauseReason.BECOMING_NOISY
            focusState = AudioFocusState.NONE
        }
        if (owner == PlaybackOwner.LOCAL_AUDIO || owner == PlaybackOwner.LOCAL_VIDEO) {
            abandonSystemFocusOnly()
        }
        runOnMainIfNeeded {
            cb?.onPauseForSwitch?.invoke()
        }
        Log.i(TAG, "ACTION_AUDIO_BECOMING_NOISY -> paused owner=$owner cleanly")
    }

    @VisibleForTesting
    fun handleAudioFocusChange(focusChange: Int) {
        val owner: PlaybackOwner
        val cb: FocusCallbacks?
        synchronized(lock) {
            owner = activeOwner
            cb = ownerCallbacks[owner]
        }

        // Only native owners hold an active AudioSessionEngine request; ignore stale callbacks if WebView/NONE owns focus.
        val isNativeOwner = owner == PlaybackOwner.LOCAL_AUDIO || owner == PlaybackOwner.LOCAL_VIDEO
        if (!isNativeOwner || cb == null) {
            Log.d(TAG, "Ignoring system focusChange=$focusChange for non-native owner=$owner")
            return
        }

        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                val shouldUnduck: Boolean
                val shouldResume: Boolean
                synchronized(lock) {
                    shouldUnduck = isDucked
                    isDucked = false
                    shouldResume = !pausedByUser && (pausedDueToAudioFocus || delayedFocusPending)
                    pausedDueToAudioFocus = false
                    delayedFocusPending = false
                    if (shouldResume) {
                        pauseReason = FocusPauseReason.NONE
                    }
                    focusState = AudioFocusState.GRANTED
                }
                Log.i(TAG, "AUDIOFOCUS_GAIN(owner=$owner): unduck=$shouldUnduck, autoResume=$shouldResume, pausedByUser=$pausedByUser")
                runOnMainIfNeeded {
                    if (shouldUnduck) {
                        cb.onUnduck()
                    }
                    if (shouldResume) {
                        cb.onResumeOnFocusGain()
                    }
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                val alreadyUserPaused: Boolean
                val wasDucked: Boolean
                synchronized(lock) {
                    alreadyUserPaused = pausedByUser
                    wasDucked = isDucked
                    isDucked = false
                    focusState = AudioFocusState.LOST_TRANSIENT
                    if (!alreadyUserPaused) {
                        pausedDueToAudioFocus = true
                        pauseReason = FocusPauseReason.AUDIO_FOCUS_LOSS_TRANSIENT
                    }
                }
                Log.i(TAG, "AUDIOFOCUS_LOSS_TRANSIENT(owner=$owner): userPaused=$alreadyUserPaused (keeping focus request)")
                if (!alreadyUserPaused) {
                    runOnMainIfNeeded {
                        if (wasDucked) cb.onUnduck()
                        cb.onPauseForFocusLoss(true)
                    }
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                val userPausedNow: Boolean
                synchronized(lock) {
                    userPausedNow = pausedByUser
                    if (!userPausedNow) {
                        isDucked = true
                        focusState = AudioFocusState.DUCKED
                    }
                }
                if (!userPausedNow) {
                    Log.d(TAG, "AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK(owner=$owner): ducking to $DUCK_VOLUME_FACTOR")
                    runOnMainIfNeeded { cb.onDuck(DUCK_VOLUME_FACTOR) }
                }
            }

            AudioManager.AUDIOFOCUS_LOSS -> {
                val wasDucked: Boolean
                synchronized(lock) {
                    wasDucked = isDucked
                    isDucked = false
                    pausedDueToAudioFocus = false
                    delayedFocusPending = false
                    focusState = AudioFocusState.LOST_PERMANENT
                    if (!pausedByUser) {
                        pauseReason = FocusPauseReason.AUDIO_FOCUS_LOSS_PERMANENT
                    }
                }
                Log.i(TAG, "AUDIOFOCUS_LOSS(owner=$owner): permanent loss -> pausing & abandoning focus")
                abandonSystemFocusOnly()
                runOnMainIfNeeded {
                    if (wasDucked) cb.onUnduck()
                    cb.onPauseForFocusLoss(false)
                }
            }
        }
    }

    fun abandonAudioFocus() {
        synchronized(lock) {
            pausedDueToAudioFocus = false
            delayedFocusPending = false
            isDucked = false
            focusState = AudioFocusState.NONE
        }
        abandonSystemFocusOnly()
    }

    @VisibleForTesting
    fun resetForTest() {
        abandonSystemFocusOnly()
        ownerCallbacks.clear()
        synchronized(lock) {
            activeOwner = PlaybackOwner.NONE
            focusState = AudioFocusState.NONE
            pauseReason = FocusPauseReason.NONE
            pausedByUser = false
            pausedDueToAudioFocus = false
            delayedFocusPending = false
            isDucked = false
            isExternalAudioPlaying = false
        }
    }

    private fun executeSystemFocusRequest(): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    setAcceptsDelayedFocusGain(true)
                    setWillPauseWhenDucked(false)
                    setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
                }.build()
                audioFocusRequest = request
                audioManager.requestAudioFocus(request)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    focusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "requestAudioFocus failed: ${t.message}", t)
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
    }

    private fun abandonSystemFocusOnly() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { req ->
                    audioManager.abandonAudioFocusRequest(req)
                }
                audioFocusRequest = null
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(focusChangeListener)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "abandonAudioFocus failed: ${t.message}")
        }
    }

    private fun runOnMainIfNeeded(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }
}
