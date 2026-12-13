package com.swift.browser.extensionengine

import android.webkit.WebView

object ChromeWebStoreScript {

    fun isWebStoreUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val lower = url.lowercase()
        return lower.contains("chromewebstore.google.com") ||
                lower.contains("chrome.google.com/webstore") ||
                lower.contains("microsoftedge.microsoft.com/addons")
    }

    fun injectWebStoreBridge(webView: WebView, url: String) {
        if (!isWebStoreUrl(url)) return

        val script = """
            (function() {
                if (window.__swift_webstore_injected) return;
                window.__swift_webstore_injected = true;

                // 0. Desktop Chromium userAgentData polyfill for Chrome Web Store compatibility (Kiwi Browser style)
                try {
                    var desktopBrands = [
                        { brand: "Chromium", version: "134" },
                        { brand: "Google Chrome", version: "134" },
                        { brand: "Not:A-Brand", version: "24" }
                    ];
                    Object.defineProperty(navigator, 'userAgentData', {
                        get: function() {
                            return {
                                brands: desktopBrands,
                                mobile: false,
                                platform: "Linux",
                                getHighEntropyValues: function(hints) {
                                    return Promise.resolve({
                                        architecture: "x86",
                                        bitness: "64",
                                        brands: desktopBrands,
                                        fullVersionList: [
                                            { brand: "Chromium", version: "134.0.6998.89" },
                                            { brand: "Google Chrome", version: "134.0.6998.89" },
                                            { brand: "Not:A-Brand", version: "24.0.0.0" }
                                        ],
                                        mobile: false,
                                        model: "",
                                        platform: "Linux",
                                        platformVersion: "6.5.0",
                                        uaFullVersion: "134.0.6998.89"
                                    });
                                },
                                toJSON: function() {
                                    return { brands: desktopBrands, mobile: false, platform: "Linux" };
                                }
                            };
                        },
                        configurable: true
                    });
                } catch (e) {}

                function getExtensionIdFromUrl() {
                    var match = location.href.match(/(?:detail\/|detail\/[^\/]+\/)?([a-p]{32})/i);
                    return match ? match[1].toLowerCase() : null;
                }

                function getExtensionName() {
                    var h1 = document.querySelector('h1');
                    if (h1 && h1.innerText && h1.innerText.trim().length > 0) {
                        return h1.innerText.trim();
                    }
                    var title = document.title || "";
                    title = title.replace(/\s*-\s*Chrome\s*Web\s*Store.*/i, "").trim();
                    title = title.replace(/\s*-\s*Chrome\s*वेब\s*स्टोर.*/i, "").trim();
                    title = title.replace(/\s*-\s*Microsoft\s*Edge\s*Addons.*/i, "").trim();
                    return title || "Chrome Extension";
                }

                function getExtensionIcon() {
                    var img = document.querySelector('img[src*="googleusercontent.com"], img[src*="chromewebstore"]');
                    return img ? img.src : "";
                }

                // 1. Kiwi Browser chrome.webstorePrivate + chrome.webstore + chrome.management polyfills
                window.chrome = window.chrome || {};
                window.chrome.runtime = window.chrome.runtime || {
                    id: "ahfgeienlihckogmohjhadlkjgocpleb",
                    lastError: null,
                    connect: function() {
                        return {
                            onMessage: { addListener: function() {}, removeListener: function() {} },
                            onDisconnect: { addListener: function() {}, removeListener: function() {} },
                            postMessage: function() {},
                            disconnect: function() {}
                        };
                    },
                    sendMessage: function(extId, msg, opts, cb) {
                        var callback = typeof opts === 'function' ? opts : cb;
                        if (callback) setTimeout(function() { callback({}); }, 0);
                    }
                };

                window.chrome.webstorePrivate = window.chrome.webstorePrivate || {
                    Result: {
                        SUCCESS: "",
                        EMPTY_STRING: "",
                        USER_GESTURE_REQUIRED: "user_gesture_required",
                        UNKNOWN_ERROR: "unknown_error",
                        FEATURE_DISABLED: "feature_disabled",
                        UNSUPPORTED_EXTENSION_TYPE: "unsupported_extension_type",
                        MISSING_DEPENDENCIES: "missing_dependencies",
                        INSTALL_ERROR: "install_error",
                        USER_CANCELLED: "user_cancelled",
                        INVALID_ID: "invalid_id",
                        BLACKLISTED: "blacklisted",
                        BLOCKED_BY_POLICY: "blocked_by_policy",
                        INSTALL_IN_PROGRESS: "install_in_progress",
                        MANIFEST_ERROR: "manifest_error",
                        ICON_ERROR: "icon_error",
                        INVALID_ICON_URL: "invalid_icon_url",
                        ALREADY_INSTALLED: "already_installed"
                    },
                    ExtensionInstallStatus: {
                        CAN_REQUEST: "can_request",
                        REQUEST_PENDING: "request_pending",
                        BLOCKED_BY_POLICY: "blocked_by_policy",
                        INSTALLABLE: "installable",
                        ENABLED: "enabled",
                        DISABLED: "disabled",
                        TERMINATED: "terminated",
                        BLACKLISTED: "blacklisted",
                        CUSTODIAN_APPROVAL_REQUIRED: "custodian_approval_required",
                        FORCE_INSTALLED: "force_installed",
                        DEPRECATED_MANIFEST_VERSION: "deprecated_manifest_version",
                        CORRUPTED: "corrupted"
                    },
                    beginInstallWithManifest3: function(details, callback) {
                        var extId = (details && details.id) ? details.id : (getExtensionIdFromUrl() || "");
                        var manifest = (details && details.manifest) ? details.manifest : "";
                        var iconUrl = (details && details.iconUrl) ? details.iconUrl : getExtensionIcon();
                        var localizedName = (details && details.localizedName) ? details.localizedName : getExtensionName();
                        var res = "";
                        if (!extId) {
                            res = "invalid_id";
                        } else if (window.SwiftWebStoreBridge) {
                            res = window.SwiftWebStoreBridge.beginInstallWithManifest3(extId, manifest, iconUrl, localizedName) || "";
                        }
                        if (callback) setTimeout(function() { callback(res); }, 50);
                        return Promise.resolve(res);
                    },
                    completeInstall: function(expectedId, callback) {
                        var extId = expectedId || getExtensionIdFromUrl() || "";
                        var res = "";
                        if (!extId) {
                            res = "invalid_id";
                        } else if (window.SwiftWebStoreBridge) {
                            res = window.SwiftWebStoreBridge.completeInstall(extId) || "";
                        }
                        if (callback) setTimeout(function() { callback(res); }, 50);
                        return Promise.resolve(res);
                    },
                    install: function(expectedId, callback) {
                        var extId = expectedId || getExtensionIdFromUrl() || "";
                        if (window.SwiftWebStoreBridge && extId) {
                            window.SwiftWebStoreBridge.promptInstall(extId, getExtensionName(), getExtensionIcon());
                        }
                        if (callback) setTimeout(function() { callback(""); }, 50);
                        return Promise.resolve("");
                    },
                    getExtensionStatus: function(id, manifest, callback) {
                        var cb = typeof manifest === 'function' ? manifest : callback;
                        var manifestArg = typeof manifest === 'string' ? manifest : null;
                        var status = "installable";
                        try {
                            if (window.SwiftWebStoreBridge && id) {
                                status = window.SwiftWebStoreBridge.getExtensionStatus(id, manifestArg) || "installable";
                            }
                        } catch (e) {}
                        if (cb) setTimeout(function() { cb(status); }, 0);
                        return Promise.resolve(status);
                    },
                    getBrowserLogin: function(callback) {
                        var res = { login: "" };
                        if (callback) setTimeout(function() { callback(res); }, 0);
                        return Promise.resolve(res);
                    },
                    getStoreLogin: function(callback) {
                        if (callback) setTimeout(function() { callback(""); }, 0);
                        return Promise.resolve("");
                    },
                    setStoreLogin: function(login, callback) {
                        if (callback) setTimeout(function() { callback(); }, 0);
                        return Promise.resolve();
                    },
                    getIsLauncherEnabled: function(callback) {
                        if (callback) setTimeout(function() { callback(true); }, 0);
                        return Promise.resolve(true);
                    },
                    isInIncognitoMode: function(callback) {
                        if (callback) setTimeout(function() { callback(false); }, 0);
                        return Promise.resolve(false);
                    },
                    isPendingCustodianApproval: function(id, callback) {
                        if (callback) setTimeout(function() { callback(false); }, 0);
                        return Promise.resolve(false);
                    },
                    getWebGLStatus: function(callback) {
                        if (callback) setTimeout(function() { callback("webgl_allowed"); }, 0);
                        return Promise.resolve("webgl_allowed");
                    },
                    getReferrerChain: function(callback) {
                        if (callback) setTimeout(function() { callback(""); }, 0);
                        return Promise.resolve("");
                    }
                };

                window.chrome.management = window.chrome.management || {
                    getAll: function(callback) {
                        var list = [];
                        try {
                            if (window.SwiftWebStoreBridge) {
                                list = JSON.parse(window.SwiftWebStoreBridge.getInstalledExtensionsJson() || "[]");
                            }
                        } catch (e) {}
                        if (callback) setTimeout(function() { callback(list); }, 0);
                        return Promise.resolve(list);
                    },
                    get: function(id, callback) {
                        var list = [];
                        try {
                            if (window.SwiftWebStoreBridge) {
                                list = JSON.parse(window.SwiftWebStoreBridge.getInstalledExtensionsJson() || "[]");
                            }
                        } catch (e) {}
                        var found = list.find(function(item) { return item && (item.id === id || item === id); }) || null;
                        if (callback) setTimeout(function() { callback(found); }, 0);
                        return Promise.resolve(found);
                    },
                    setEnabled: function(id, enabled, callback) {
                        try {
                            if (window.SwiftWebStoreBridge && id) {
                                window.SwiftWebStoreBridge.setExtensionEnabled(id, !!enabled);
                            }
                        } catch (e) {}
                        if (callback) setTimeout(function() { callback(); }, 0);
                        return Promise.resolve();
                    },
                    uninstall: function(id, opts, callback) {
                        var cb = typeof opts === 'function' ? opts : callback;
                        try {
                            if (window.SwiftWebStoreBridge && id) {
                                window.SwiftWebStoreBridge.uninstallExtension(id);
                            }
                        } catch (e) {}
                        if (cb) setTimeout(function() { cb(); }, 0);
                        return Promise.resolve();
                    },
                    onInstalled: { addListener: function() {}, removeListener: function() {} },
                    onUninstalled: { addListener: function() {}, removeListener: function() {} },
                    onEnabled: { addListener: function() {}, removeListener: function() {} },
                    onDisabled: { addListener: function() {}, removeListener: function() {} }
                };

                window.chrome.webstore = window.chrome.webstore || {
                    install: function(url, onSuccess, onFailure) {
                        var idMatch = (url || location.href).match(/([a-p]{32})/i);
                        var extId = idMatch ? idMatch[1] : "";
                        var title = getExtensionName();
                        if (window.SwiftWebStoreBridge && extId) {
                            window.SwiftWebStoreBridge.promptInstall(extId, title, getExtensionIcon());
                            if (onSuccess) onSuccess();
                        } else if (onFailure) {
                            onFailure("Bridge not found");
                        }
                    }
                };

                window.chrome.app = window.chrome.app || {
                    isInstalled: false,
                    InstallState: { DISABLED: "disabled", INSTALLED: "installed", NOT_INSTALLED: "not_installed" },
                    RunningState: { CANNOT_RUN: "cannot_run", READY_TO_RUN: "ready_to_run", RUNNING: "running" },
                    getIsInstalled: function() { return false; },
                    getInstallState: function(cb) { if (cb) cb("not_installed"); }
                };

                // 2. Intercept Add to Chrome / Add to Desktop buttons and enhance with native trigger
                var __cachedInstalledMap = {};
                var __lastRenderedBannerKey = "";
                var __syncScheduledTimer = null;

                function getCachedInstalled(extId) {
                    if (!extId || !window.SwiftWebStoreBridge) return false;
                    var entry = __cachedInstalledMap[extId];
                    var now = Date.now();
                    if (entry && (now - entry.ts) < 1500) {
                        return entry.val;
                    }
                    var val = false;
                    try {
                        val = !!window.SwiftWebStoreBridge.isInstalled(extId);
                    } catch (e) {}
                    __cachedInstalledMap[extId] = { val: val, ts: now };
                    return val;
                }

                function attachListeners() {
                    var extId = getExtensionIdFromUrl();
                    var isInstalled = getCachedInstalled(extId);

                    var buttons = document.querySelectorAll('button, div[role="button"], a[role="button"]');
                    for (var i = 0; i < buttons.length; i++) {
                        var btn = buttons[i];
                        if (!btn || btn.id === '__swift_banner_btn') continue;
                        var rawText = (btn.innerText || btn.textContent || btn.getAttribute('aria-label') || "").trim();
                        var text = rawText.toLowerCase();
                        var isAddBtn = text.indexOf('add to chrome') !== -1 ||
                                       text.indexOf('add to desktop') !== -1 ||
                                       text.indexOf('chrome में जोड़ें') !== -1 ||
                                       text.indexOf('desktop में जोड़ें') !== -1 ||
                                       text.indexOf('añadir a chrome') !== -1 ||
                                       text.indexOf('añadir a escritorio') !== -1 ||
                                       text.indexOf('ajouter à chrome') !== -1 ||
                                       text.indexOf('ajouter à desktop') !== -1 ||
                                       text.indexOf('zum desktop hinzufügen') !== -1 ||
                                       text.indexOf('zu chrome hinzufügen') !== -1 ||
                                       text.indexOf('instalar') !== -1 ||
                                       text.indexOf('get extension') !== -1 ||
                                       text === 'install';

                        if (isAddBtn) {
                            if (isInstalled && btn.innerText !== "✓ Added to Chrome") {
                                btn.innerText = "✓ Added to Chrome";
                                btn.style.backgroundColor = "#1E8E3E";
                                btn.style.color = "#FFFFFF";
                            }

                            if (!btn.__swift_hooked) {
                                btn.__swift_hooked = true;
                                btn.addEventListener('click', function(e) {
                                    var currentId = getExtensionIdFromUrl();
                                    if (currentId && window.SwiftWebStoreBridge) {
                                        delete __cachedInstalledMap[currentId];
                                        e.preventDefault();
                                        e.stopPropagation();
                                        window.SwiftWebStoreBridge.promptInstall(currentId, getExtensionName(), getExtensionIcon());
                                    }
                                }, true);
                            }
                        }
                    }
                }

                function injectFloatingInstallBanner() {
                    var extId = getExtensionIdFromUrl();
                    if (!extId) {
                        var existing = document.getElementById('__swift_floating_install_banner');
                        if (existing) existing.remove();
                        __lastRenderedBannerKey = "";
                        return;
                    }
                    var banner = document.getElementById('__swift_floating_install_banner');
                    var isInstalled = getCachedInstalled(extId);
                    var name = getExtensionName();
                    var renderKey = extId + "|" + (isInstalled ? "1" : "0") + "|" + name;

                    if (!banner) {
                        banner = document.createElement('div');
                        banner.id = '__swift_floating_install_banner';
                        banner.style.position = 'fixed';
                        banner.style.bottom = '16px';
                        banner.style.left = '16px';
                        banner.style.right = '16px';
                        banner.style.zIndex = '9999999';
                        banner.style.backgroundColor = '#1A73E8';
                        banner.style.color = '#FFFFFF';
                        banner.style.padding = '12px 18px';
                        banner.style.borderRadius = '28px';
                        banner.style.boxShadow = '0 4px 16px rgba(0,0,0,0.35)';
                        banner.style.display = 'flex';
                        banner.style.alignItems = 'center';
                        banner.style.justifyContent = 'space-between';
                        banner.style.fontFamily = 'system-ui, -apple-system, Roboto, sans-serif';
                        banner.style.fontSize = '14px';
                        banner.style.fontWeight = '500';

                        var textSpan = document.createElement('span');
                        textSpan.id = '__swift_banner_text';
                        textSpan.style.overflow = 'hidden';
                        textSpan.style.textOverflow = 'ellipsis';
                        textSpan.style.whiteSpace = 'nowrap';
                        textSpan.style.marginRight = '12px';

                        var actionBtn = document.createElement('button');
                        actionBtn.id = '__swift_banner_btn';
                        actionBtn.style.border = 'none';
                        actionBtn.style.padding = '8px 16px';
                        actionBtn.style.borderRadius = '20px';
                        actionBtn.style.fontWeight = 'bold';
                        actionBtn.style.cursor = 'pointer';
                        actionBtn.style.fontSize = '13px';
                        actionBtn.style.flexShrink = '0';

                        banner.appendChild(textSpan);
                        banner.appendChild(actionBtn);
                        (document.body || document.documentElement).appendChild(banner);
                        __lastRenderedBannerKey = "";
                    }

                    if (__lastRenderedBannerKey !== renderKey) {
                        __lastRenderedBannerKey = renderKey;
                        var textSpan = document.getElementById('__swift_banner_text');
                        var actionBtn = document.getElementById('__swift_banner_btn');
                        if (textSpan && actionBtn) {
                            textSpan.innerText = isInstalled ? '✓ ' + name + ' (Installed)' : name;
                            actionBtn.style.backgroundColor = isInstalled ? '#1E8E3E' : '#FFFFFF';
                            actionBtn.style.color = isInstalled ? '#FFFFFF' : '#1A73E8';
                            actionBtn.innerText = isInstalled ? 'Installed' : 'Add to Browser';
                            actionBtn.onclick = function(e) {
                                e.preventDefault();
                                e.stopPropagation();
                                delete __cachedInstalledMap[extId];
                                if (window.SwiftWebStoreBridge) {
                                    window.SwiftWebStoreBridge.promptInstall(extId, name, getExtensionIcon());
                                }
                            };
                        }
                    }
                }

                var __lastStoreHref = location.href;
                function syncStoreUi() {
                    attachListeners();
                    injectFloatingInstallBanner();
                }

                function scheduleStoreSync() {
                    if (__syncScheduledTimer !== null) return;
                    __syncScheduledTimer = setTimeout(function() {
                        __syncScheduledTimer = null;
                        syncStoreUi();
                    }, 160);
                }

                var observer = new MutationObserver(function(mutations) {
                    var hasRelevantMutation = false;
                    for (var i = 0; i < mutations.length; i++) {
                        var t = mutations[i].target;
                        if (t && (t.id === '__swift_floating_install_banner' || (t.closest && t.closest('#__swift_floating_install_banner')))) {
                            continue;
                        }
                        hasRelevantMutation = true;
                        break;
                    }
                    if (hasRelevantMutation) {
                        scheduleStoreSync();
                    }
                });

                window.addEventListener('popstate', function() {
                    __cachedInstalledMap = {};
                    setTimeout(syncStoreUi, 200);
                });
                setInterval(function() {
                    if (location.href !== __lastStoreHref) {
                        __lastStoreHref = location.href;
                        __cachedInstalledMap = {};
                        syncStoreUi();
                    }
                }, 800);

                if (document.body) {
                    observer.observe(document.body, { childList: true, subtree: true });
                    syncStoreUi();
                } else {
                    document.addEventListener('DOMContentLoaded', function() {
                        if (document.body) {
                            observer.observe(document.body, { childList: true, subtree: true });
                        }
                        syncStoreUi();
                    });
                }
            })();
        """.trimIndent()

        webView.post {
            webView.evaluateJavascript(script, null)
        }
    }
}
