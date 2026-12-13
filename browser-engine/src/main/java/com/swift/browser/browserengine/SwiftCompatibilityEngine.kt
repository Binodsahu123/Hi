package com.swift.browser.browserengine

import android.content.Context
import android.os.Build
import android.util.Log
import android.webkit.WebView

object SwiftCompatibilityEngine {
    private const val TAG = "SwiftCompatibilityEngine"

    fun injectCompatibilityLayer(view: WebView?, url: String?, context: Context, isDesktop: Boolean = false) {
        if (view == null || url == null || url.startsWith("swift://") || url.startsWith("about:") || url.startsWith("file://")) {
            return
        }

        val webViewVersion = try {
            val packageInfo = WebView.getCurrentWebViewPackage()
            packageInfo?.versionName ?: "Unknown"
        } catch (e: Exception) {
            "Unknown"
        }

        Log.i(TAG, "Initializing Swift Compatibility Layer on Android SDK ${Build.VERSION.SDK_INT}, System WebView version: $webViewVersion")

        val desktopEmulationJs = if (isDesktop) """
            var desktopWidth = 1280;
            var desktopHeight = 800;
            try {
                Object.defineProperty(window.screen, 'width', { get: function() { return desktopWidth; }, configurable: true });
                Object.defineProperty(window.screen, 'availWidth', { get: function() { return desktopWidth; }, configurable: true });
                Object.defineProperty(window.screen, 'height', { get: function() { return desktopHeight; }, configurable: true });
                Object.defineProperty(window.screen, 'availHeight', { get: function() { return desktopHeight; }, configurable: true });
                Object.defineProperty(window, 'innerWidth', { get: function() { return desktopWidth; }, configurable: true });
                Object.defineProperty(window, 'innerHeight', { get: function() { return desktopHeight; }, configurable: true });
                Object.defineProperty(window, 'outerWidth', { get: function() { return desktopWidth; }, configurable: true });
                Object.defineProperty(window, 'outerHeight', { get: function() { return desktopHeight; }, configurable: true });
                Object.defineProperty(window, 'devicePixelRatio', { get: function() { return 1.0; }, configurable: true });
            } catch (e) {
                console.log("Swift: screen metrics redefine failed:", e);
            }

            try {
                var originalMatchMedia = window.matchMedia;
                window.matchMedia = function(query) {
                    if (query.indexOf('max-width') !== -1 || query.indexOf('max-device-width') !== -1) {
                        return {
                            matches: false,
                            media: query,
                            addListener: function() {},
                            removeListener: function() {},
                            addEventListener: function() {},
                            removeEventListener: function() {}
                        };
                    }
                    if (query.indexOf('min-width') !== -1 || query.indexOf('min-device-width') !== -1) {
                        return {
                            matches: true,
                            media: query,
                            addListener: function() {},
                            removeListener: function() {},
                            addEventListener: function() {},
                            removeEventListener: function() {}
                        };
                    }
                    return originalMatchMedia.call(window, query);
                };
            } catch (e) {
                console.log("Swift: matchMedia redefine failed:", e);
            }

            try {
                var dStyle = document.createElement('style');
                dStyle.setAttribute('id', 'swift-desktop-css');
                dStyle.innerHTML = 'html { min-width: 1200px !important; }';
                document.head.appendChild(dStyle);
            } catch(e) {}

            function fixViewport() {
                var meta = document.querySelector('meta[name="viewport"]');
                if (!meta) {
                    meta = document.createElement('meta');
                    meta.name = 'viewport';
                    document.head.appendChild(meta);
                }
                meta.content = 'width=1280';
            }
            if (document.head) {
                fixViewport();
            } else {
                document.addEventListener('DOMContentLoaded', fixViewport);
            }
        """ else """
            function fixMobileViewport() {
                var meta = document.querySelector('meta[name="viewport"]');
                if (meta) {
                    meta.content = 'width=device-width, initial-scale=1.0, minimum-scale=1.0, user-scalable=yes';
                }
            }
            if (document.head) {
                fixMobileViewport();
            } else {
                document.addEventListener('DOMContentLoaded', fixMobileViewport);
            }
        """

        val polyfallsJs = """
            (function() {
                if (typeof globalThis === 'object') return;
                try {
                    Object.defineProperty(Object.prototype, '__magic__', {
                        get: function() { return this; },
                        configurable: true
                    });
                    __magic__.globalThis = __magic__;
                    delete Object.prototype.__magic__;
                } catch (e) {
                    try { window.globalThis = window; } catch (err) {}
                }
            })();

            window.requestIdleCallback = window.requestIdleCallback || function(cb) {
                var start = Date.now();
                return setTimeout(function() {
                    cb({
                        didTimeout: false,
                        timeRemaining: function() {
                            return Math.max(0, 50 - (Date.now() - start));
                        }
                    });
                }, 1);
            };
            window.cancelIdleCallback = window.cancelIdleCallback || function(id) {
                clearTimeout(id);
            };

            ${WebSpeechRecognitionBridge.getPolyfillJs()}
            ${WebClipboardBridge.getPolyfillJs()}
            ${com.swift.browser.browserengine.screencapture.WebScreenCaptureBridge.getPolyfillJs()}
            ${com.swift.browser.browserengine.webrtc.WebRtcRuntimeManager.getPolyfillJs((view as? BrowserWebView)?.tabId ?: "unknown")}

            // Background Media Playback Polyfill
            (function() {
                if (window.__SWIFT_BG_MEDIA_POLYFILL__) return;
                window.__SWIFT_BG_MEDIA_POLYFILL__ = true;

                try {
                    Object.defineProperty(document, 'hidden', { get: function() { return false; }, configurable: true });
                    Object.defineProperty(document, 'visibilityState', { get: function() { return 'visible'; }, configurable: true });
                } catch(e) {}

                var stopVisibilityEvt = function(e) {
                    var mediaList = document.querySelectorAll('video, audio');
                    var isPlayingAny = false;
                    for (var i = 0; i < mediaList.length; i++) {
                        if (!mediaList[i].paused || window.__swiftWasPlaying) {
                            isPlayingAny = true;
                            break;
                        }
                    }
                    if (isPlayingAny) {
                        e.stopImmediatePropagation();
                        if (e.preventDefault) e.preventDefault();
                    }
                };
                window.addEventListener('visibilitychange', stopVisibilityEvt, true);
                document.addEventListener('visibilitychange', stopVisibilityEvt, true);

                window.__swiftWasPlaying = false;
                window.__swiftUserPaused = false;
                window.__swiftFocusPaused = false;
                window.__swiftExternalPauseAt = 0;
                window.__swiftLastUserInput = 0;
                var hasEverPlayedAudible = false;
                var lastReportedPlaying = null;
                var lastReportedTitle = null;
                var lastReportedUrl = null;
                var lastReportedDurMs = -1;
                var lastReportedPosMs = -1;
                var lastReportedArtwork = null;

                var noteUserGesture = function() {
                    window.__swiftLastUserInput = Date.now();
                };
                try {
                    window.addEventListener('touchstart', noteUserGesture, true);
                    window.addEventListener('pointerdown', noteUserGesture, true);
                    window.addEventListener('mousedown', noteUserGesture, true);
                    window.addEventListener('click', noteUserGesture, true);
                    window.addEventListener('keydown', noteUserGesture, true);
                } catch(_e) {}

                function isAudibleElement(m) {
                    if (!m) return false;
                    if (m.muted || m.volume === 0) return false;
                    if (isFinite(m.duration) && m.duration > 0 && m.duration < 2.0) return false;
                    return (m.readyState >= 2 || m.currentTime > 0 || (isFinite(m.duration) && m.duration >= 2.0));
                }

                function isActivelyPlayingAudible(m) {
                    if (!m) return false;
                    if (m.paused || m.ended) return false;
                    if (m.muted || m.volume === 0) return false;
                    if (isFinite(m.duration) && m.duration > 0 && m.duration < 2.0) return false;
                    return (m.readyState >= 2 || m.currentTime > 0);
                }

                function extractPageTitle() {
                    try {
                        if (navigator.mediaSession && navigator.mediaSession.metadata && navigator.mediaSession.metadata.title) {
                            var msTitle = String(navigator.mediaSession.metadata.title).trim();
                            if (msTitle) return msTitle;
                        }
                    } catch(_e) {}
                    var title = document.title || '';
                    title = title.replace(/^\(\d+\)\s*/, '').replace(/\s*-\s*YouTube$/i, '').trim();
                    return title || 'Web Media';
                }

                function extractArtworkUrl(mediaEl) {
                    try {
                        if (navigator.mediaSession && navigator.mediaSession.metadata && Array.isArray(navigator.mediaSession.metadata.artwork)) {
                            var art = navigator.mediaSession.metadata.artwork;
                            if (art.length > 0 && art[art.length - 1] && art[art.length - 1].src) {
                                return String(art[art.length - 1].src);
                            }
                        }
                    } catch(_e) {}
                    try {
                        if (mediaEl && mediaEl.poster && /^https?:/i.test(mediaEl.poster)) {
                            return mediaEl.poster;
                        }
                    } catch(_e) {}
                    try {
                        var u = new URL(window.location.href);
                        if (/(?:^|\.)youtube\.com$|youtu\.be$/i.test(u.hostname)) {
                            var vid = u.searchParams.get('v');
                            if (!vid && u.pathname.indexOf('/shorts/') === 0) {
                                vid = u.pathname.split('/')[2];
                            } else if (!vid && u.hostname === 'youtu.be') {
                                vid = u.pathname.slice(1).split('/')[0];
                            }
                            if (vid) return 'https://i.ytimg.com/vi/' + vid + '/hqdefault.jpg';
                        }
                    } catch(_e) {}
                    try {
                        var og = document.querySelector('meta[property="og:image"], meta[name="twitter:image"]');
                        if (og && og.content && /^https?:/i.test(og.content)) return og.content;
                    } catch(_e) {}
                    return '';
                }

                function pickPrimaryMedia(mediaList) {
                    var best = null;
                    for (var i = 0; i < mediaList.length; i++) {
                        var m = mediaList[i];
                        if (isActivelyPlayingAudible(m)) return m;
                        if (hasEverPlayedAudible && !best && !m.ended && isAudibleElement(m)) {
                            best = m;
                        }
                    }
                    return best;
                }

                function reportMediaEnded() {
                    if (!hasEverPlayedAudible && lastReportedPlaying === null) return;
                    hasEverPlayedAudible = false;
                    lastReportedPlaying = null;
                    lastReportedTitle = null;
                    lastReportedUrl = null;
                    lastReportedDurMs = -1;
                    lastReportedPosMs = -1;
                    lastReportedArtwork = null;
                    window.__swiftWasPlaying = false;
                    window.__swiftUserPaused = false;
                    window.__swiftFocusPaused = false;
                    if (window.AndroidNotificationBridge && window.AndroidNotificationBridge.onMediaEnded) {
                        window.AndroidNotificationBridge.onMediaEnded();
                    } else if (window.AndroidNotificationBridge && window.AndroidNotificationBridge.onMediaStateChangedWithReason) {
                        window.AndroidNotificationBridge.onMediaStateChangedWithReason(false, '', window.location.href, 0, 0, '', true);
                    }
                }

                function monitorMediaElements() {
                    var mediaList = document.querySelectorAll('video, audio');
                    var anyPlaying = false;

                    for (var i = 0; i < mediaList.length; i++) {
                        var media = mediaList[i];
                        if (!media.__swiftTracked) {
                            media.__swiftTracked = true;

                            media.addEventListener('play', function() {
                                if (!isAudibleElement(this)) return;
                                hasEverPlayedAudible = true;
                                window.__swiftWasPlaying = true;
                                window.__swiftUserPaused = false;
                                window.__swiftFocusPaused = false;
                                window.__swiftExternalPauseAt = 0;
                                reportCurrentState(true, false);
                            }, true);

                            media.addEventListener('playing', function() {
                                if (!isAudibleElement(this)) return;
                                hasEverPlayedAudible = true;
                                window.__swiftWasPlaying = true;
                                window.__swiftUserPaused = false;
                                window.__swiftFocusPaused = false;
                                window.__swiftExternalPauseAt = 0;
                                reportCurrentState(true, false);
                            }, true);

                            media.addEventListener('volumechange', function() {
                                if (isActivelyPlayingAudible(this)) {
                                    hasEverPlayedAudible = true;
                                    window.__swiftWasPlaying = true;
                                    window.__swiftUserPaused = false;
                                    window.__swiftFocusPaused = false;
                                    reportCurrentState(true, false);
                                }
                            }, true);

                            media.addEventListener('pause', function() {
                                if (!hasEverPlayedAudible) return;
                                var userTouchedPage = !window.__swiftBgActive && ((Date.now() - (window.__swiftLastUserInput || 0)) < 2500);
                                var isUserPause = !!window.__swiftUserPaused || userTouchedPage;
                                if (isUserPause) {
                                    window.__swiftUserPaused = true;
                                    window.__swiftFocusPaused = false;
                                    window.__swiftWasPlaying = false;
                                    reportCurrentState(false, true);
                                } else {
                                    // Respect Chromium / OS AudioFocusDelegate suspension in background.
                                    // Never force media.play() back over another active app (Instagram, Spotify, etc.).
                                    window.__swiftUserPaused = false;
                                    window.__swiftFocusPaused = !!window.__swiftBgActive;
                                    window.__swiftWasPlaying = false;
                                    reportCurrentState(false, false);
                                }
                            }, true);

                            media.addEventListener('seeked', function() {
                                if (!hasEverPlayedAudible) return;
                                reportCurrentState(isActivelyPlayingAudible(this), !!window.__swiftUserPaused);
                            }, true);

                            media.addEventListener('durationchange', function() {
                                if (!hasEverPlayedAudible) return;
                                reportCurrentState(isActivelyPlayingAudible(this), !!window.__swiftUserPaused);
                            }, true);

                            media.addEventListener('loadedmetadata', function() {
                                if (!hasEverPlayedAudible) return;
                                reportCurrentState(isActivelyPlayingAudible(this), !!window.__swiftUserPaused);
                            }, true);

                            media.addEventListener('ended', function() {
                                if (!hasEverPlayedAudible) return;
                                var stillPlaying = false;
                                var all = document.querySelectorAll('video, audio');
                                for (var k = 0; k < all.length; k++) {
                                    if (isActivelyPlayingAudible(all[k])) { stillPlaying = true; break; }
                                }
                                if (!stillPlaying) {
                                    reportMediaEnded();
                                }
                            }, true);
                        }

                        if (isActivelyPlayingAudible(media)) {
                            anyPlaying = true;
                        }
                    }

                    if (anyPlaying) {
                        hasEverPlayedAudible = true;
                        window.__swiftWasPlaying = true;
                        window.__swiftFocusPaused = false;
                        reportCurrentState(true, false);
                    } else if (hasEverPlayedAudible) {
                        var remainingPrimary = pickPrimaryMedia(mediaList);
                        if (!remainingPrimary) {
                            reportMediaEnded();
                        } else {
                            reportCurrentState(false, !!window.__swiftUserPaused);
                        }
                    }
                }

                function reportCurrentState(isPlaying, pausedByUserFlag) {
                    if (!isPlaying && !hasEverPlayedAudible) return;
                    var pausedByUser = !isPlaying && !!pausedByUserFlag;
                    var primary = pickPrimaryMedia(document.querySelectorAll('video, audio'));
                    if (!primary) {
                        if (hasEverPlayedAudible) reportMediaEnded();
                        return;
                    }
                    var title = extractPageTitle();
                    var currentUrl = window.location.href;
                    var posMs = (primary && isFinite(primary.currentTime)) ? Math.max(0, Math.round(primary.currentTime * 1000)) : 0;
                    var durMs = (primary && isFinite(primary.duration) && primary.duration > 0) ? Math.round(primary.duration * 1000) : 0;
                    var artwork = extractArtworkUrl(primary);

                    var posDelta = Math.abs(posMs - lastReportedPosMs);
                    var shouldEmit = (lastReportedPlaying !== isPlaying) ||
                        (lastReportedTitle !== title) ||
                        (lastReportedUrl !== currentUrl) ||
                        (lastReportedDurMs !== durMs && durMs > 0) ||
                        (artwork && lastReportedArtwork !== artwork) ||
                        (isPlaying && posDelta >= 3000) ||
                        (!isPlaying && posDelta >= 1000);

                    if (!shouldEmit) return;

                    lastReportedPlaying = isPlaying;
                    lastReportedTitle = title;
                    lastReportedUrl = currentUrl;
                    lastReportedDurMs = durMs;
                    lastReportedPosMs = posMs;
                    if (artwork) lastReportedArtwork = artwork;

                    if (window.AndroidNotificationBridge && window.AndroidNotificationBridge.onMediaStateChangedWithReason) {
                        window.AndroidNotificationBridge.onMediaStateChangedWithReason(isPlaying, title, currentUrl, posMs, durMs, artwork, pausedByUser);
                    } else if (window.AndroidNotificationBridge && window.AndroidNotificationBridge.onMediaStateChangedDetailed) {
                        window.AndroidNotificationBridge.onMediaStateChangedDetailed(isPlaying, title, currentUrl, posMs, durMs, artwork);
                    } else if (window.AndroidNotificationBridge && window.AndroidNotificationBridge.onMediaStateChanged) {
                        window.AndroidNotificationBridge.onMediaStateChanged(isPlaying, title, currentUrl);
                    } else if (window.AndroidBridge && window.AndroidBridge.updateState) {
                        window.AndroidBridge.updateState(isPlaying, title, posMs / 1000.0, durMs / 1000.0, currentUrl);
                    }
                }

                try {
                    window.addEventListener('pagehide', function() {
                        if (hasEverPlayedAudible) reportMediaEnded();
                    });
                } catch(_e) {}

                setInterval(monitorMediaElements, 1000);
            })();

            window.__SWIFT_COMPAT_ACTIVE__ = true;
            window.__SWIFT_ENGINE_VERSION__ = "2.1.0";
        """

        val combinedJs = """
            (function() {
                if (!window.__SWIFT_COMPAT_ACTIVE__) {
                    $desktopEmulationJs
                    $polyfallsJs
                }
            })();
        """.trimIndent()

        view.evaluateJavascript(combinedJs, null)

        fun loadAssetString(vararg fileNames: String): String? {
            for (name in fileNames) {
                try {
                    return context.assets.open(name).bufferedReader().use { it.readText() }
                } catch (_: Exception) {
                    // Try next fallback
                }
            }
            return null
        }

        val desktopProbeJs = loadAssetString("swift_desktop_probe.js", "orion_desktop_probe.js")
        if (desktopProbeJs != null) {
            view.evaluateJavascript(desktopProbeJs, null)
            Log.d("SwiftCompatibilityEngine", "Successfully loaded and injected desktop probe!")
        }

        val siteLayoutProbeJs = loadAssetString("swift_site_layout_probe.js", "orion_site_layout_probe.js")
        if (siteLayoutProbeJs != null) {
            view.evaluateJavascript(siteLayoutProbeJs, null)
            Log.d("SwiftCompatibilityEngine", "Successfully loaded and injected layout probe!")
        }

        // WebMediaCompatibilityEngine: Inject probe and record media compatibility diagnostics
        WebMediaCompatibilityEngine.injectCapabilityProbe(view) { caps ->
            WebMediaCompatibilityEngine.logDiagnostics(context, url, caps)
        }

        Log.d("SwiftCompatibilityEngine", "Bypassed ui_interceptor.js to preserve high-performance, native WebRTC streams.")
    }
}
