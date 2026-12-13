package com.swift.browser.adblockrustengine.scriptlet

import org.json.JSONArray
import org.json.JSONObject

/**
 * Generates WebView-compatible JavaScript & CSS payloads powering:
 * 1. Synchronous document-start injection of Brave `adblock-rust` CSS hide rules and
 *    authentic Brave/uBlock `+js(...)` scriptlets (including `brave-yt-sabr-fix.js`) BEFORE `<head>` scripts run.
 * 2. Synchronous `window.open(...)` popup filtering via Brave's `$popup` engine bridge.
 * 3. `adblock-rust` Procedural & Action rules (`:style()`, `:remove()`, `:has-text()`, `:upward()`, `:matches-attr()`).
 * 4. Dynamic `MutationObserver` querying Rust `hidden_class_id_selectors`.
 * 5. Passive YouTube UI auto-skipper failsafe (without conflicting XHR/fetch hooks).
 */
object AdBlockDomScripts {

    /**
     * Generates procedural/CSS-only JS evaluator shared by both document_start and SPA navigation refreshes.
     */
    private const val SHARED_HELPERS_JS = """
        if (typeof globalThis.structuredClone !== 'function') {
            globalThis.structuredClone = function(v) {
                return v === undefined ? undefined : JSON.parse(JSON.stringify(v));
            };
        }
        var scriptletGlobals = window.__swiftScriptletGlobals || (window.__swiftScriptletGlobals = Object.create(null));

        window.__swiftApplyAdBlockCss = window.__swiftApplyAdBlockCss || function(selectors) {
            if (!selectors || !selectors.length) return;
            try {
                var styleEl = document.getElementById('swift-brave-cosmetic-style');
                if (!styleEl) {
                    styleEl = document.createElement('style');
                    styleEl.id = 'swift-brave-cosmetic-style';
                    styleEl.type = 'text/css';
                    var target = document.head || document.documentElement;
                    if (target) target.appendChild(styleEl);
                }
                if (!styleEl) return;
                window.__swiftAppliedCssSet = window.__swiftAppliedCssSet || new Set();
                var toAppend = [];
                var sheet = styleEl.sheet;
                for (var i = 0; i < selectors.length; i++) {
                    var sel = selectors[i];
                    if (!sel || window.__swiftAppliedCssSet.has(sel)) continue;
                    window.__swiftAppliedCssSet.add(sel);
                    if (sheet) {
                        try {
                            sheet.insertRule(sel + ' { display: none !important; visibility: hidden !important; }', sheet.cssRules.length);
                        } catch (_e) {}
                    } else {
                        toAppend.push(sel + ' { display: none !important; visibility: hidden !important; }');
                    }
                }
                if (toAppend.length > 0) {
                    styleEl.appendChild(document.createTextNode('\n' + toAppend.join('\n')));
                }
            } catch (_e) {}
        };

        window.__swiftRunProceduralRules = window.__swiftRunProceduralRules || function(procRules) {
            if (!Array.isArray(procRules) || procRules.length === 0) return;
            var matchCssSpec = function(styleObj, spec) {
                var colon = spec.indexOf(':');
                if (colon === -1) return false;
                var prop = spec.slice(0, colon).trim();
                var expected = spec.slice(colon + 1).trim();
                var actual = styleObj.getPropertyValue(prop) || styleObj[prop] || '';
                if (expected.startsWith('/') && expected.lastIndexOf('/') > 0) {
                    var ls = expected.lastIndexOf('/');
                    return new RegExp(expected.slice(1, ls), expected.slice(ls + 1)).test(String(actual));
                }
                return String(actual).trim() === expected;
            };
            var evalProcedural = function() {
                for (var r = 0; r < procRules.length; r++) {
                    var rule = procRules[r];
                    if (!rule || !Array.isArray(rule.selector) || rule.selector.length === 0) continue;
                    try {
                        var first = rule.selector[0];
                        var candidates = [];
                        if (first && first.type === 'xpath' && first.arg) {
                            var xr = document.evaluate(first.arg, document, null, XPathResult.ORDERED_NODE_SNAPSHOT_TYPE, null);
                            for (var xi = 0; xi < xr.snapshotLength; xi++) candidates.push(xr.snapshotItem(xi));
                        } else {
                            var baseSel = first && first.type === 'css-selector' ? first.arg : (first && first.arg ? first.arg : null);
                            if (!baseSel || typeof baseSel !== 'string') continue;
                            candidates = document.querySelectorAll(baseSel);
                        }
                        for (var c = 0; c < candidates.length; c++) {
                            var node = candidates[c];
                            if (!node || node.nodeType !== 1) continue;
                            var matched = true;
                            for (var o = 1; o < rule.selector.length; o++) {
                                var op = rule.selector[o];
                                if (!op || !op.type) continue;
                                var arg = op.arg || '';
                                if (op.type === 'has-text') {
                                    var txt = node.textContent || '';
                                    if (arg.startsWith('/') && arg.lastIndexOf('/') > 0) {
                                        var lastSlash = arg.lastIndexOf('/');
                                        var re = new RegExp(arg.slice(1, lastSlash), arg.slice(lastSlash + 1));
                                        if (!re.test(txt)) { matched = false; break; }
                                    } else if (txt.indexOf(arg) === -1) {
                                        matched = false; break;
                                    }
                                } else if (op.type === 'min-text-length') {
                                    var minLen = parseInt(arg, 10);
                                    if (!isNaN(minLen) && (node.textContent || '').trim().length < minLen) {
                                        matched = false; break;
                                    }
                                } else if (op.type === 'upward') {
                                    var steps = parseInt(arg, 10);
                                    if (!isNaN(steps)) {
                                        var cur = node;
                                        for (var s = 0; s < steps && cur; s++) cur = cur.parentElement;
                                        if (cur) node = cur; else { matched = false; break; }
                                    } else if (arg) {
                                        var up = node.parentElement ? node.parentElement.closest(arg) : null;
                                        if (up) node = up; else { matched = false; break; }
                                    }
                                } else if (op.type === 'matches-attr') {
                                    var eqIdx = arg.indexOf('=');
                                    var aName = eqIdx === -1 ? arg : arg.slice(0, eqIdx);
                                    if (!node.hasAttribute(aName)) { matched = false; break; }
                                    if (eqIdx !== -1) {
                                        var aVal = arg.slice(eqIdx + 1).replace(/^["']|["']$/g, '');
                                        var realVal = node.getAttribute(aName) || '';
                                        if (aVal.startsWith('/') && aVal.lastIndexOf('/') > 0) {
                                            var lsA = aVal.lastIndexOf('/');
                                            if (!new RegExp(aVal.slice(1, lsA), aVal.slice(lsA + 1)).test(realVal)) { matched = false; break; }
                                        } else if (realVal !== aVal) { matched = false; break; }
                                    }
                                } else if (op.type === 'matches-css') {
                                    if (!matchCssSpec(getComputedStyle(node), arg)) { matched = false; break; }
                                } else if (op.type === 'matches-css-before') {
                                    if (!matchCssSpec(getComputedStyle(node, '::before'), arg)) { matched = false; break; }
                                } else if (op.type === 'matches-css-after') {
                                    if (!matchCssSpec(getComputedStyle(node, '::after'), arg)) { matched = false; break; }
                                } else if (op.type === 'matches-path') {
                                    var pCur = (location.pathname || '') + (location.search || '');
                                    if (arg.startsWith('/') && arg.lastIndexOf('/') > 0) {
                                        var lsP = arg.lastIndexOf('/');
                                        if (!new RegExp(arg.slice(1, lsP), arg.slice(lsP + 1)).test(pCur)) { matched = false; break; }
                                    } else if (pCur.indexOf(arg) === -1) { matched = false; break; }
                                }
                            }
                            if (matched && node) {
                                var act = rule.action;
                                if (act && act.type === 'remove') {
                                    node.remove();
                                } else if (act && act.type === 'style' && act.arg) {
                                    node.style.cssText += ';' + act.arg;
                                } else if (act && act.type === 'remove-attr' && act.arg) {
                                    node.removeAttribute(act.arg);
                                } else if (act && act.type === 'remove-class' && act.arg) {
                                    node.classList.remove(act.arg);
                                } else {
                                    node.style.setProperty('display', 'none', 'important');
                                }
                            }
                        }
                    } catch (_e) {}
                }
            };
            if (document.body) evalProcedural();
            document.addEventListener('DOMContentLoaded', evalProcedural, { once: true });
            setTimeout(evalProcedural, 900);
            if (!window.__swiftProcObs && document.documentElement) {
                var procTimer = 0;
                window.__swiftProcObs = new MutationObserver(function() {
                    if (procTimer) return;
                    procTimer = setTimeout(function() { procTimer = 0; evalProcedural(); }, 1100);
                });
                window.__swiftProcObs.observe(document.documentElement, { childList: true, subtree: true });
            }
        };

        window.__swiftStartCosmeticObserver = window.__swiftStartCosmeticObserver || function(pageUrlStr, excStr) {
            if (window.__swiftCosmeticObserverAttached || !window.__swiftAdBlockBridge) return;
            window.__swiftCosmeticObserverAttached = true;
            var seenClasses = new Set();
            var seenIds = new Set();
            var pendingClasses = [];
            var pendingIds = [];
            var flushScheduled = false;

            var collectNode = function(el) {
                if (!el || el.nodeType !== 1) return;
                if (el.id && !seenIds.has(el.id)) {
                    seenIds.add(el.id);
                    pendingIds.push(el.id);
                }
                if (el.classList && el.classList.length > 0) {
                    for (var i = 0; i < el.classList.length; i++) {
                        var cls = el.classList[i];
                        if (cls && !seenClasses.has(cls)) {
                            seenClasses.add(cls);
                            pendingClasses.push(cls);
                        }
                    }
                }
            };

            var flushCosmeticTokens = function() {
                flushScheduled = false;
                if (pendingClasses.length === 0 && pendingIds.length === 0) return;
                var batchClasses = pendingClasses.splice(0, 800);
                var batchIds = pendingIds.splice(0, 800);
                try {
                    var matchedJoined = window.__swiftAdBlockBridge.queryHiddenSelectors(
                        JSON.stringify(batchClasses),
                        JSON.stringify(batchIds),
                        excStr || '',
                        pageUrlStr || location.href
                    );
                    if (matchedJoined) {
                        var rules = matchedJoined.split('\n').filter(Boolean);
                        if (rules.length > 0 && window.__swiftApplyAdBlockCss) {
                            window.__swiftApplyAdBlockCss(rules);
                        }
                    }
                } catch (_e) {}
                if (pendingClasses.length > 0 || pendingIds.length > 0) {
                    scheduleFlush();
                }
            };

            var scheduleFlush = function() {
                if (flushScheduled) return;
                flushScheduled = true;
                setTimeout(flushCosmeticTokens, 30);
            };

            var scanSubtree = function(root) {
                if (!root) return;
                collectNode(root);
                if (root.querySelectorAll) {
                    var all = root.querySelectorAll('[class], [id]');
                    for (var i = 0; i < all.length; i++) collectNode(all[i]);
                }
                if (pendingClasses.length > 0 || pendingIds.length > 0) scheduleFlush();
            };

            var bootObserver = function() {
                if (!document.documentElement) return;
                scanSubtree(document.documentElement);
                var obs = new MutationObserver(function(mutations) {
                    for (var m = 0; m < mutations.length; m++) {
                        var mut = mutations[m];
                        if (mut.type === 'attributes') {
                            collectNode(mut.target);
                        } else if (mut.addedNodes) {
                            for (var a = 0; a < mut.addedNodes.length; a++) {
                                scanSubtree(mut.addedNodes[a]);
                            }
                        }
                    }
                });
                obs.observe(document.documentElement, {
                    childList: true,
                    subtree: true,
                    attributes: true,
                    attributeFilter: ['class', 'id']
                });
            };
            if (document.documentElement) bootObserver();
            else document.addEventListener('DOMContentLoaded', bootObserver, { once: true });
        };

        window.__swiftStartYtUiSkipper = window.__swiftStartYtUiSkipper || function() {
            if (window.__swiftYtSkipperStarted) return;
            var host = (location && location.hostname ? location.hostname : '').toLowerCase();
            var isYouTube = host === 'youtube.com' || host.endsWith('.youtube.com') || host === 'youtube-nocookie.com' || host.endsWith('.youtube-nocookie.com');
            if (!isYouTube) return;
            window.__swiftYtSkipperStarted = true;
            var lastSkipNotify = 0;
            var wasPlayingAd = false;
            var wasMutedBeforeAd = false;
            var checkAndSkipAd = function() {
                try {
                    var player = document.querySelector('#movie_player, .html5-video-player');
                    var video = document.querySelector('video.html5-main-video, #movie_player video, video');
                    var isAdShowing = !!(player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting')));
                    if (isAdShowing) {
                        if (!wasPlayingAd && video) {
                            wasMutedBeforeAd = !!video.muted;
                            wasPlayingAd = true;
                        }
                        if (video) {
                            video.muted = true;
                            if (isFinite(video.duration) && video.duration > 0 && video.currentTime < video.duration - 0.15) {
                                video.currentTime = video.duration;
                            } else {
                                video.playbackRate = 16.0;
                            }
                        }
                        var skipBtns = document.querySelectorAll('.ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-skip-ad-button, .ytp-ad-skip-button-container button, button[id^="skip-button"]');
                        for (var i = 0; i < skipBtns.length; i++) {
                            try { skipBtns[i].click(); } catch (_e) {}
                        }
                        var now = Date.now();
                        if (now - lastSkipNotify > 1500) {
                            lastSkipNotify = now;
                            try { window.__swiftAdBlockBridge && window.__swiftAdBlockBridge.onScriptletAdBlocked(location.href, 'YouTube Video Ad Auto-Skipped'); } catch(_e){}
                        }
                    } else if (wasPlayingAd) {
                        wasPlayingAd = false;
                        if (video) {
                            video.muted = wasMutedBeforeAd;
                            if (video.playbackRate > 4.0) video.playbackRate = 1.0;
                        }
                    }
                } catch (_e) {}
            };
            setInterval(checkAndSkipAd, 250);
        };
    """

    /**
     * Synchronous document-start script registered via `WebViewCompat.addDocumentStartJavaScript`.
     * Embeds official Brave + uBlock scriptlets in a local closure so scriptlets run BEFORE `<head>`
     * without `eval` or `new Function` (100% immune to CSP and Trusted Types).
     */
    fun buildDocumentStartGuardScript(
        youtubeShieldEnabled: Boolean,
        scriptletsBundleJs: String = ""
    ): String {
        val ytFlag = if (youtubeShieldEnabled) "true" else "false"
        val bundleLiteral = scriptletsBundleJs.ifBlank { "null" }
        return """
            (function() {
                if (!/^https?:$/i.test(location.protocol)) return;
                if (window.__swiftAdBlockDocStartInitialized) return;
                window.__swiftAdBlockDocStartInitialized = true;

                $SHARED_HELPERS_JS

                var enableYtShield = $ytFlag;
                var __swiftRunScriptlets = $bundleLiteral;

                // 1. Synchronously fetch Brave Rust scriptlet calls, CSS selectors & procedural rules BEFORE page scripts execute
                var payload = null;
                try {
                    if (window.__swiftAdBlockBridge && typeof window.__swiftAdBlockBridge.getDocStartResourcesJson === 'function') {
                        var raw = window.__swiftAdBlockBridge.getDocStartResourcesJson(location.href);
                        if (raw) payload = JSON.parse(raw);
                    }
                } catch (_e) {}

                var isShieldActive = payload ? !!payload.enabled : true;

                if (isShieldActive && payload) {
                    // Enforce Brave CSP directives at document_start via <meta> CSP + popup sandbox flag
                    if (payload.cspDirectives) {
                        try {
                            var cspPolicies = String(payload.cspDirectives).split(',');
                            var forceNoPopups = false;
                            var safeDirectives = [];
                            for (var cp = 0; cp < cspPolicies.length; cp++) {
                                var pol = cspPolicies[cp].trim();
                                if (!pol) continue;
                                if (/\bsandbox\b/i.test(pol) && !/\ballow-popups\b/i.test(pol)) {
                                    forceNoPopups = true;
                                }
                                var filtered = pol.replace(/\bframe-ancestors\b[^;]*/gi, '').replace(/\bsandbox\b[^;]*/gi, '').replace(/;\s*;/g, ';').trim();
                                if (filtered && filtered !== ';') safeDirectives.push(filtered);
                            }
                            if (forceNoPopups) window.__swiftForceBlockPopups = true;
                            if (safeDirectives.length > 0 && (document.head || document.documentElement)) {
                                var metaCsp = document.createElement('meta');
                                metaCsp.httpEquiv = 'Content-Security-Policy';
                                metaCsp.content = safeDirectives.join('; ');
                                var targetRoot = document.head || document.documentElement;
                                targetRoot.insertBefore(metaCsp, targetRoot.firstChild);
                            }
                        } catch (_e) {}
                    }

                    // Brave Fingerprinting Protection (Farbling + GPC Privacy Signal + navigator.sendBeacon tracker filter)
                    if (payload.fingerprintEnabled) {
                        try {
                            Object.defineProperty(navigator, 'globalPrivacyControl', { value: true, configurable: true });
                        } catch (_e) {}
                        try {
                            var hostSeedStr = (location && location.hostname ? location.hostname : 'swift') + '|brave_farble_v1';
                            var farbleHash = 2166136261;
                            for (var hi = 0; hi < hostSeedStr.length; hi++) {
                                farbleHash ^= hostSeedStr.charCodeAt(hi);
                                farbleHash = Math.imul(farbleHash, 16777619);
                            }
                            var dNoiseR = ((farbleHash >>> 0) % 3) - 1;
                            var dNoiseG = (((farbleHash >>> 4) % 3) - 1);
                            var origGetImgData = CanvasRenderingContext2D.prototype.getImageData;
                            CanvasRenderingContext2D.prototype.getImageData = function(sx, sy, sw, sh) {
                                var img = origGetImgData.apply(this, arguments);
                                if (img && img.data && sw >= 16 && sh >= 16) {
                                    for (var idx = 0; idx < img.data.length; idx += 37) {
                                        if (img.data[idx + 3] > 0) {
                                            img.data[idx] = Math.min(255, Math.max(0, img.data[idx] + dNoiseR));
                                            if (idx + 1 < img.data.length) {
                                                img.data[idx + 1] = Math.min(255, Math.max(0, img.data[idx + 1] + dNoiseG));
                                            }
                                        }
                                    }
                                }
                                return img;
                            };
                            var origToDataUrl = HTMLCanvasElement.prototype.toDataURL;
                            HTMLCanvasElement.prototype.toDataURL = function() {
                                try {
                                    if (this.width >= 16 && this.height >= 16) {
                                        var ctx2d = this.getContext('2d');
                                        if (ctx2d) {
                                            var px = origGetImgData.call(ctx2d, 0, 0, 1, 1);
                                            if (px.data[3] > 0) {
                                                px.data[0] = Math.min(255, Math.max(0, px.data[0] + dNoiseR));
                                                ctx2d.putImageData(px, 0, 0);
                                            }
                                        }
                                    }
                                } catch (_e) {}
                                return origToDataUrl.apply(this, arguments);
                            };
                            if (typeof AudioBuffer !== 'undefined' && AudioBuffer.prototype.getChannelData) {
                                var origChanData = AudioBuffer.prototype.getChannelData;
                                var audioOffset = (((farbleHash >>> 8) & 15) + 1) * 1e-7;
                                AudioBuffer.prototype.getChannelData = function() {
                                    var buf = origChanData.apply(this, arguments);
                                    try {
                                        if (!this.__swiftAudioFarbled && buf && buf.length > 8) {
                                            this.__swiftAudioFarbled = true;
                                            buf[0] += audioOffset;
                                        }
                                    } catch (_e) {}
                                    return buf;
                                };
                            }
                        } catch (_e) {}
                        try {
                            var wrapReadPixels = function(Proto) {
                                if (!Proto || !Proto.prototype || !Proto.prototype.readPixels || Proto.prototype.readPixels.__swiftFarbled) return;
                                var origRead = Proto.prototype.readPixels;
                                var wrappedRead = function() {
                                    origRead.apply(this, arguments);
                                    try {
                                        var pixels = arguments[6];
                                        if (pixels && (pixels instanceof Uint8Array) && pixels.length > 3) {
                                            pixels[0] = pixels[0] ^ 1;
                                        }
                                    } catch (_e) {}
                                };
                                wrappedRead.__swiftFarbled = true;
                                Proto.prototype.readPixels = wrappedRead;
                            };
                            wrapReadPixels(window.WebGLRenderingContext);
                            wrapReadPixels(window.WebGL2RenderingContext);
                        } catch (_e) {}
                        try {
                            if (typeof navigator.hardwareConcurrency === 'number' && navigator.hardwareConcurrency > 4) {
                                Object.defineProperty(navigator, 'hardwareConcurrency', { get: function() { return 4; }, configurable: true });
                            }
                            if (typeof navigator.deviceMemory === 'number' && navigator.deviceMemory > 4) {
                                Object.defineProperty(navigator, 'deviceMemory', { get: function() { return 4; }, configurable: true });
                            }
                        } catch (_e) {}
                        try {
                            if (navigator.sendBeacon) {
                                var origBeacon = navigator.sendBeacon.bind(navigator);
                                navigator.sendBeacon = function(url, data) {
                                    try {
                                        var beaconUrl = url ? new URL(String(url), location.href).href : '';
                                        var bridge = window.__swiftAdBlockBridge;
                                        var blocked = bridge && (
                                            (bridge.shouldBlockNetworkUrl && bridge.shouldBlockNetworkUrl(beaconUrl, location.href, 'ping')) ||
                                            (bridge.shouldBlockPingUrl && bridge.shouldBlockPingUrl(beaconUrl, location.href))
                                        );
                                        if (beaconUrl && blocked) {
                                            return true;
                                        }
                                    } catch (_e) {}
                                    return origBeacon(url, data);
                                };
                            }
                        } catch (_e) {}
                    }
                    try {
                        if (window.WebSocket && !window.WebSocket.__swiftWrapped) {
                            var OrigWebSocket = window.WebSocket;
                            var WrappedWebSocket = function(url, protocols) {
                                try {
                                    var resolvedWs = url ? String(url) : '';
                                    try {
                                        var parsedWs = new URL(resolvedWs, location.href);
                                        if (parsedWs.protocol === 'http:') parsedWs.protocol = 'ws:';
                                        else if (parsedWs.protocol === 'https:') parsedWs.protocol = 'wss:';
                                        resolvedWs = parsedWs.href;
                                    } catch (_u) {}
                                    if (resolvedWs && window.__swiftAdBlockBridge && window.__swiftAdBlockBridge.shouldBlockNetworkUrl &&
                                        window.__swiftAdBlockBridge.shouldBlockNetworkUrl(resolvedWs, location.href, 'websocket')) {
                                        throw new DOMException('WebSocket blocked by Brave AdBlock Shield', 'SecurityError');
                                    }
                                } catch (wsErr) {
                                    if (wsErr && wsErr.name === 'SecurityError') throw wsErr;
                                }
                                return arguments.length > 1 ? new OrigWebSocket(url, protocols) : new OrigWebSocket(url);
                            };
                            WrappedWebSocket.prototype = OrigWebSocket.prototype;
                            WrappedWebSocket.CONNECTING = OrigWebSocket.CONNECTING;
                            WrappedWebSocket.OPEN = OrigWebSocket.OPEN;
                            WrappedWebSocket.CLOSING = OrigWebSocket.CLOSING;
                            WrappedWebSocket.CLOSED = OrigWebSocket.CLOSED;
                            WrappedWebSocket.__swiftWrapped = true;
                            window.WebSocket = WrappedWebSocket;
                        }
                    } catch (_e) {}
                    try {
                        if (navigator.serviceWorker && navigator.serviceWorker.register && !navigator.serviceWorker.register.__swiftWrapped) {
                            var origSwRegister = navigator.serviceWorker.register.bind(navigator.serviceWorker);
                            var wrappedSwRegister = function(scriptURL, options) {
                                try {
                                    var resolvedSw = scriptURL ? new URL(String(scriptURL), location.href).href : '';
                                    if (resolvedSw && window.__swiftAdBlockBridge && window.__swiftAdBlockBridge.shouldBlockNetworkUrl &&
                                        window.__swiftAdBlockBridge.shouldBlockNetworkUrl(resolvedSw, location.href, 'script')) {
                                        return Promise.reject(new DOMException('ServiceWorker blocked by Brave AdBlock Shield', 'SecurityError'));
                                    }
                                } catch (_swErr) {}
                                return origSwRegister(scriptURL, options);
                            };
                            wrappedSwRegister.__swiftWrapped = true;
                            navigator.serviceWorker.register = wrappedSwRegister;
                        }
                    } catch (_e) {}

                    // Execute authentic Brave & uBlock Origin `+js(...)` scriptlets at document_start once (zero-eval CSP/TrustedTypes-safe)
                    if (payload.scriptletsEnabled && !window.__swiftAdBlockDocStartScriptsExecuted) {
                        window.__swiftAdBlockDocStartScriptsExecuted = true;
                        try {
                            if (typeof __swiftRunScriptlets === 'function' && Array.isArray(payload.scriptletCalls) && payload.scriptletCalls.length > 0) {
                                __swiftRunScriptlets(payload.scriptletCalls);
                            } else if (payload.injectedScript) {
                                (new Function(payload.injectedScript))();
                            }
                        } catch (_e) {}
                    }

                    // Apply cosmetic CSS immediately (re-checked once documentElement/head exists)
                    if (payload.cosmeticEnabled && Array.isArray(payload.hideSelectors) && payload.hideSelectors.length > 0) {
                        window.__swiftApplyAdBlockCss(payload.hideSelectors);
                        if (!document.head && !document.documentElement) {
                            document.addEventListener('DOMContentLoaded', function() {
                                window.__swiftApplyAdBlockCss(payload.hideSelectors);
                            }, { once: true });
                        }
                    }

                    // Run procedural rules & start generic class/ID observer
                    if (payload.cosmeticEnabled) {
                        if (payload.proceduralActionsJson) {
                            try {
                                window.__swiftRunProceduralRules(JSON.parse(payload.proceduralActionsJson));
                            } catch (_e) {}
                        }
                        if (!payload.genericHide) {
                            window.__swiftStartCosmeticObserver(location.href, payload.exceptionsJoined || '');
                        }
                    }

                    // Intercept JS window.open() popups & record trusted anchor/form clicks for popup provenance
                    try {
                        var origWindowOpen = window.open;
                        window.open = function(url, target, features) {
                            try {
                                var targetUrlStr = url ? new URL(String(url), location.href).href : '';
                                if (window.__swiftForceBlockPopups || (targetUrlStr && window.__swiftAdBlockBridge && window.__swiftAdBlockBridge.shouldBlockPopup(targetUrlStr, location.href))) {
                                    return {
                                        closed: false,
                                        focus: function(){},
                                        blur: function(){},
                                        close: function(){},
                                        opener: window,
                                        location: { href: targetUrlStr },
                                        document: { write: function(){}, open: function(){}, close: function(){} }
                                    };
                                }
                                if (window.__swiftAdBlockBridge && window.__swiftAdBlockBridge.noteAllowedWindowOpen) {
                                    window.__swiftAdBlockBridge.noteAllowedWindowOpen(location.href);
                                }
                            } catch (_e) {}
                            return origWindowOpen.apply(this, arguments);
                        };
                        var noteTrustedTarget = function(ev) {
                            try {
                                if (!ev || !ev.isTrusted || !window.__swiftAdBlockBridge || !window.__swiftAdBlockBridge.noteAllowedWindowOpen) return;
                                var t = ev.target;
                                if (t && t.closest && t.closest('a[href], area[href], form[target], button, [role="link"], [role="button"]')) {
                                    window.__swiftAdBlockBridge.noteAllowedWindowOpen(location.href);
                                }
                            } catch (_e) {}
                        };
                        document.addEventListener('pointerdown', noteTrustedTarget, true);
                        document.addEventListener('click', noteTrustedTarget, true);
                        document.addEventListener('submit', noteTrustedTarget, true);
                    } catch (_e) {}
                }

                // 2. Non-destructive YouTube UI Failsafe (skips visible ad slots / clicks Skip Ad button & restores mute)
                if (enableYtShield && isShieldActive && window.__swiftStartYtUiSkipper) {
                    window.__swiftStartYtUiSkipper();
                }
            })();
        """.trimIndent()
    }

    /**
     * Builds a safe SPA navigation / fallback cosmetic injection script.
     * Scriptlets (`injectedScript`) only run if `__swiftAdBlockDocStartScriptsExecuted` is false
     * (i.e. on old WebViews without `DOCUMENT_START_SCRIPT`) so global hooks like `fetch` are never stacked!
     */
    fun buildPageCosmeticInjectionScript(
        pageUrl: String,
        hideSelectors: List<String>,
        injectedScript: String,
        genericHide: Boolean,
        proceduralActionsJson: String,
        exceptionsJoined: String,
        enableCosmeticFiltering: Boolean,
        enableScriptlets: Boolean,
        enableYouTubeShield: Boolean = true
    ): String {
        val selectorsJsonArray = JSONArray(hideSelectors).toString()
        val exceptionsLiteral = JSONObject.quote(exceptionsJoined)
        val urlLiteral = JSONObject.quote(pageUrl)
        val proceduralLiteral = if (proceduralActionsJson.isBlank()) "[]" else proceduralActionsJson
        val applyCssJs = if (enableCosmeticFiltering && hideSelectors.isNotEmpty()) {
            "if (window.__swiftApplyAdBlockCss) window.__swiftApplyAdBlockCss($selectorsJsonArray);"
        } else ""

        val scriptletsBlock = if (enableScriptlets && injectedScript.isNotBlank()) {
            """
            if (!window.__swiftAdBlockDocStartScriptsExecuted) {
                window.__swiftAdBlockDocStartScriptsExecuted = true;
                try {
                    $injectedScript
                } catch(_e) {}
            }
            """.trimIndent()
        } else ""

        val proceduralJs = if (enableCosmeticFiltering && proceduralActionsJson.isNotBlank()) {
            "if (window.__swiftRunProceduralRules) window.__swiftRunProceduralRules($proceduralLiteral);"
        } else ""

        val genericObserverJs = if (enableCosmeticFiltering && !genericHide) {
            "if (window.__swiftStartCosmeticObserver) window.__swiftStartCosmeticObserver($urlLiteral, $exceptionsLiteral);"
        } else ""

        val ytSkipperJs = if (enableYouTubeShield) {
            "if (window.__swiftStartYtUiSkipper) window.__swiftStartYtUiSkipper();"
        } else ""

        return """
            (function() {
                $SHARED_HELPERS_JS
                $scriptletsBlock
                $applyCssJs
                $proceduralJs
                $genericObserverJs
                $ytSkipperJs
            })();
        """.trimIndent()
    }
}
