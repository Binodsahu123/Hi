package com.swift.browser.audioengine

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebView
import com.swift.browser.audioengine.engine.AudioSessionEngine
import com.swift.browser.audioengine.engine.FocusCallbacks
import com.swift.browser.audioengine.engine.PlaybackOwner
import com.swift.browser.permissionengine.PermissionEngineApi
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

object WebMediaPlaybackController {
    private const val TAG = "WebMediaPlaybackController"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeWebViews = ConcurrentHashMap<String, WeakReference<WebView>>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var activeMediaWebViewStrongRef: WebView? = null

    @Volatile
    var activeTabId: String? = null
        private set

    @Volatile
    var isMediaPlaying: Boolean = false
        private set

    @Volatile
    var isPausedByUser: Boolean = false
        private set

    @Volatile
    var isPausedByAudioFocus: Boolean = false
        private set

    @Volatile
    var currentTitle: String = "Web Media"
        private set

    @Volatile
    var currentUrl: String = ""
        private set

    @Volatile
    var currentPositionMs: Long = 0L
        private set

    @Volatile
    var durationMs: Long = 0L
        private set

    @Volatile
    var currentArtworkUrl: String = ""
        private set

    @Volatile
    var isPrivateSession: Boolean = false
        private set

    fun registerWebView(tabId: String, webView: WebView) {
        if (tabId.isBlank()) return
        appContext = webView.context.applicationContext
        activeWebViews[tabId] = WeakReference(webView)
        Log.d(TAG, "Registered WebView for tabId: $tabId")
    }

    fun unregisterWebView(tabId: String) {
        if (tabId.isBlank()) return
        val removedRef = activeWebViews.remove(tabId)
        val wasActiveTab = activeTabId == tabId
        if (removedRef?.get() == activeMediaWebViewStrongRef || wasActiveTab) {
            activeMediaWebViewStrongRef = null
            if (wasActiveTab) {
                val ctx = appContext
                activeTabId = null
                isMediaPlaying = false
                isPausedByUser = false
                isPausedByAudioFocus = false
                currentTitle = "Web Media"
                currentUrl = ""
                currentPositionMs = 0L
                durationMs = 0L
                currentArtworkUrl = ""
                ctx?.let {
                    AudioSessionEngine.getInstance(it).onOwnerStopped(PlaybackOwner.WEB_MEDIA)
                    try {
                        val endedIntent = Intent("com.swift.browser.WEB_MEDIA_ENDED").apply {
                            setPackage(it.packageName)
                            putExtra("TAB_ID", tabId)
                        }
                        it.sendBroadcast(endedIntent)
                    } catch (_: Exception) {}
                }
            }
        }
        Log.d(TAG, "Unregistered WebView for tabId: $tabId")
    }

    private fun buildWebMediaFocusCallbacks(): FocusCallbacks {
        return FocusCallbacks(
            onPauseForFocusLoss = { isTransient ->
                isPausedByAudioFocus = isTransient
                isMediaPlaying = false
                pauseWebMediaElementsOnly(markUserPaused = false, markFocusPaused = true)
            },
            onPauseForSwitch = {
                pauseWebMediaForSwitch()
            },
            onResumeOnFocusGain = {
                if (!isPausedByUser && isPausedByAudioFocus) {
                    playWebMedia()
                }
            }
        )
    }

    private fun pauseTabWebView(tabIdToPause: String) {
        val prevWv = activeWebViews[tabIdToPause]?.get() ?: return
        mainHandler.post {
            val js = """
                (function() {
                    window.__swiftWasPlaying = false;
                    window.__swiftUserPaused = true;
                    window.__swiftFocusPaused = false;
                    window.__swiftExternalPauseAt = Date.now();
                    var p = document.querySelector('#movie_player');
                    if (p && typeof p.pauseVideo === 'function') { try { p.pauseVideo(); } catch(_e) {} }
                    var mediaList = document.querySelectorAll('video, audio');
                    for (var i = 0; i < mediaList.length; i++) {
                        mediaList[i].pause();
                    }
                })();
            """.trimIndent()
            prevWv.evaluateJavascript(js, null)
        }
    }

    fun updateMediaState(
        tabId: String,
        webView: WebView?,
        title: String,
        playing: Boolean,
        url: String,
        posMs: Long = -1L,
        durMs: Long = -1L,
        artworkUrl: String = "",
        isPrivate: Boolean = false,
        pausedByUserHint: Boolean? = null
    ) {
        if (webView != null) {
            appContext = webView.context.applicationContext
        }
        val previousTabId = activeTabId
        val urlChanged = url.isNotBlank() && url != currentUrl
        if (urlChanged) {
            currentPositionMs = 0L
            durationMs = 0L
            currentArtworkUrl = ""
            isPausedByUser = false
            isPausedByAudioFocus = false
        }
        if (tabId.isNotBlank()) {
            if (playing && !previousTabId.isNullOrBlank() && previousTabId != tabId) {
                pauseTabWebView(previousTabId)
            }
            activeTabId = tabId
            if (webView != null) {
                activeWebViews[tabId] = WeakReference(webView)
            }
        }
        isMediaPlaying = playing
        isPrivateSession = isPrivate
        val targetWebView = webView ?: activeWebViews[tabId]?.get() ?: getAnyActiveWebView()
        if (targetWebView != null) {
            appContext = targetWebView.context.applicationContext
            activeMediaWebViewStrongRef = targetWebView
        }
        if (title.isNotBlank()) currentTitle = title
        if (url.isNotBlank()) currentUrl = url
        if (posMs >= 0L) currentPositionMs = posMs
        if (durMs >= 0L) durationMs = durMs
        if (artworkUrl.isNotBlank()) currentArtworkUrl = artworkUrl

        val ctx = appContext
        if (playing) {
            isPausedByUser = false
            isPausedByAudioFocus = false
            ctx?.let {
                AudioSessionEngine.getInstance(it).onWebMediaStarted(PlaybackOwner.WEB_MEDIA, buildWebMediaFocusCallbacks())
            }
        } else {
            if (pausedByUserHint == true) {
                isPausedByUser = true
                isPausedByAudioFocus = false
            } else if (!isPausedByUser) {
                isPausedByAudioFocus = true
            }
            ctx?.let {
                AudioSessionEngine.getInstance(it).onWebMediaPaused(PlaybackOwner.WEB_MEDIA, byUser = isPausedByUser)
            }
        }

        Log.i(TAG, "[MEDIA_STATE_UPDATED] tabId=$tabId, playing=$playing, userPaused=$isPausedByUser, focusPaused=$isPausedByAudioFocus, posMs=$currentPositionMs, durMs=$durationMs, title=$title")
    }

    fun getActiveWebView(): WebView? {
        val strongRef = activeMediaWebViewStrongRef
        if (strongRef != null) return strongRef
        val tabId = activeTabId ?: return getAnyActiveWebView()
        return activeWebViews[tabId]?.get() ?: getAnyActiveWebView()
    }

    fun setBgActive(active: Boolean) {
        mainHandler.post {
            val wv = getActiveWebView()
            if (wv != null) {
                val js = if (active) {
                    "window.__swiftBgActive = true;"
                } else {
                    "window.__swiftBgActive = false;"
                }
                wv.evaluateJavascript(js, null)
            }
        }
    }

    private fun getAnyActiveWebView(): WebView? {
        for ((_, ref) in activeWebViews) {
            val wv = ref.get()
            if (wv != null) return wv
        }
        return null
    }

    fun playWebMedia() {
        isPausedByUser = false
        isPausedByAudioFocus = false
        appContext?.let {
            AudioSessionEngine.getInstance(it).onWebMediaStarted(PlaybackOwner.WEB_MEDIA, buildWebMediaFocusCallbacks())
        }
        mainHandler.post {
            val wv = getActiveWebView()
            if (wv != null) {
                Log.i(TAG, "[MEDIA_PLAY_REQUESTED] Dispatching JS play() to active WebView")
                val js = """
                    (function() {
                        window.__swiftWasPlaying = true;
                        window.__swiftUserPaused = false;
                        window.__swiftFocusPaused = false;
                        window.__swiftExternalPauseAt = 0;
                        var p = document.querySelector('#movie_player');
                        if (p && typeof p.playVideo === 'function') { try { p.playVideo(); } catch(_e) {} }
                        var mediaList = document.querySelectorAll('video, audio');
                        for (var i = 0; i < mediaList.length; i++) {
                            var m = mediaList[i];
                            if (!m.ended && (m.readyState > 0 || m.src || mediaList.length === 1)) {
                                m.play().catch(function(e){ console.log('Swift play error:', e); });
                            }
                        }
                    })();
                """.trimIndent()
                wv.evaluateJavascript(js, null)
                isMediaPlaying = true
            } else {
                Log.w(TAG, "[MEDIA_PLAY_REQUESTED] No active WebView found to trigger play")
            }
        }
    }

    private fun pauseWebMediaElementsOnly(
        markUserPaused: Boolean,
        markFocusPaused: Boolean,
        targetWebView: WebView? = null
    ) {
        mainHandler.post {
            val wv = targetWebView ?: getActiveWebView()
            if (wv != null) {
                val js = """
                    (function() {
                        window.__swiftWasPlaying = false;
                        window.__swiftUserPaused = $markUserPaused;
                        window.__swiftFocusPaused = $markFocusPaused;
                        window.__swiftExternalPauseAt = Date.now();
                        var p = document.querySelector('#movie_player');
                        if (p && typeof p.pauseVideo === 'function') { try { p.pauseVideo(); } catch(_e) {} }
                        var mediaList = document.querySelectorAll('video, audio');
                        for (var i = 0; i < mediaList.length; i++) {
                            mediaList[i].pause();
                        }
                    })();
                """.trimIndent()
                wv.evaluateJavascript(js, null)
            }
        }
    }

    fun pauseWebMedia() {
        isPausedByUser = true
        isPausedByAudioFocus = false
        isMediaPlaying = false
        appContext?.let {
            AudioSessionEngine.getInstance(it).onUserPaused(PlaybackOwner.WEB_MEDIA)
        }
        Log.i(TAG, "[MEDIA_PAUSE_REQUESTED] User paused active WebView media")
        pauseWebMediaElementsOnly(markUserPaused = true, markFocusPaused = false)
    }

    fun pauseWebMediaForSwitch() {
        isPausedByUser = true
        isPausedByAudioFocus = false
        isMediaPlaying = false
        Log.i(TAG, "[MEDIA_PAUSE_SWITCH] Pausing WebView media due to internal player switch")
        pauseWebMediaElementsOnly(markUserPaused = true, markFocusPaused = false)
    }

    fun stopWebMedia() {
        val wvToPause = getActiveWebView()
        isPausedByUser = true
        isPausedByAudioFocus = false
        isMediaPlaying = false
        activeTabId = null
        currentTitle = "Web Media"
        currentUrl = ""
        currentPositionMs = 0L
        durationMs = 0L
        currentArtworkUrl = ""
        activeMediaWebViewStrongRef = null
        appContext?.let {
            AudioSessionEngine.getInstance(it).onOwnerStopped(PlaybackOwner.WEB_MEDIA)
        }
        pauseWebMediaElementsOnly(
            markUserPaused = true,
            markFocusPaused = false,
            targetWebView = wvToPause
        )
    }

    fun seekWebMediaByDelta(deltaMs: Long, onPositionUpdated: ((Long) -> Unit)? = null) {
        mainHandler.post {
            val wv = getActiveWebView()
            if (wv != null) {
                val deltaSec = deltaMs / 1000.0
                val js = """
                    (function() {
                        var list = document.querySelectorAll('video, audio');
                        var target = null;
                        for (var i = 0; i < list.length; i++) {
                            if (!list[i].paused && !list[i].ended) { target = list[i]; break; }
                            if (!target && ((isFinite(list[i].duration) && list[i].duration > 0) || list[i].readyState > 0)) target = list[i];
                        }
                        if (!target && list.length > 0) target = list[0];
                        if (!target) return -1;
                        var cur = isFinite(target.currentTime) ? target.currentTime : 0;
                        var dur = (isFinite(target.duration) && target.duration > 0) ? target.duration : 1e9;
                        var nextSec = Math.max(0, Math.min(dur, cur + ($deltaSec)));
                        var p = document.querySelector('#movie_player');
                        if (p && typeof p.seekTo === 'function') { try { p.seekTo(nextSec, true); } catch(_e) {} }
                        target.currentTime = nextSec;
                        return Math.round(nextSec * 1000);
                    })();
                """.trimIndent()
                wv.evaluateJavascript(js) { res ->
                    val updated = res?.trim()?.toLongOrNull()
                    if (updated != null && updated >= 0L) {
                        currentPositionMs = updated
                        onPositionUpdated?.invoke(updated)
                    }
                }
            }
        }
    }

    fun seekWebMedia(posMs: Long) {
        mainHandler.post {
            val wv = getActiveWebView()
            if (wv != null) {
                val clampedMs = posMs.coerceAtLeast(0L)
                val posSec = clampedMs / 1000.0
                Log.i(TAG, "[MEDIA_SEEK_REQUESTED] Seeking to $posSec seconds in active WebView")
                val js = """
                    (function() {
                        var p = document.querySelector('#movie_player');
                        if (p && typeof p.seekTo === 'function') { try { p.seekTo($posSec, true); } catch(_e) {} }
                        var mediaList = document.querySelectorAll('video, audio');
                        for (var i = 0; i < mediaList.length; i++) {
                            if (mediaList.length === 1 || mediaList[i].readyState > 0 || (isFinite(mediaList[i].duration) && mediaList[i].duration > 0)) {
                                mediaList[i].currentTime = $posSec;
                            }
                        }
                    })();
                """.trimIndent()
                wv.evaluateJavascript(js, null)
                currentPositionMs = clampedMs
            }
        }
    }

    fun hasActiveWebMedia(context: Context? = null): Boolean {
        if (activeTabId == null && currentUrl.isBlank() && activeMediaWebViewStrongRef == null) return false
        if (context != null && currentUrl.isNotBlank()) {
            val allowed = PermissionEngineApi.isBackgroundWebMediaPlaybackAllowed(context, currentUrl)
            if (!allowed) {
                Log.d(TAG, "[BACKGROUND_MEDIA_PERMISSION_DENIED] Background media playback blocked by PermissionEngine")
                return false
            }
        }
        return true
    }

    fun isAnyWebMediaPlaying(context: Context? = null): Boolean {
        if (!isMediaPlaying) return false
        if (context != null) {
            val allowed = PermissionEngineApi.isBackgroundWebMediaPlaybackAllowed(context, currentUrl)
            if (!allowed) {
                Log.d(TAG, "[BACKGROUND_MEDIA_PERMISSION_DENIED] Background media playback blocked by PermissionEngine")
                return false
            }
        }
        return true
    }

    /**
     * Keeps the active background WebView unfrozen both while actively playing AND while
     * suspended purely due to OS Audio Focus loss (so Chromium can resume on AUDIOFOCUS_GAIN).
     * Explicit user pause/stop allows normal background freezing.
     */
    fun shouldKeepBackgroundWebViewAlive(context: Context? = null): Boolean {
        if (isAnyWebMediaPlaying(context)) return true
        return hasActiveWebMedia(context) && !isPausedByUser && isPausedByAudioFocus
    }
}
