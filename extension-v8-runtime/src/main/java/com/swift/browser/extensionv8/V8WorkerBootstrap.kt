package com.swift.browser.extensionv8

import org.json.JSONObject

/**
 * Canonical worker-global bootstrap used exclusively by the Native V8 MV3 runtime.
 *
 * The JVM WebView worker implementation is retained only under test sources.
 */
object V8WorkerBootstrap {
    fun buildDefaultBootstrapScript(
        extensionId: String,
        manifestJson: String = "{}",
        messagesJson: String = "{}"
    ): String {
            val manifestLiteral = JSONObject.quote(if (manifestJson.isBlank()) "{}" else manifestJson)
            val messagesLiteral = JSONObject.quote(if (messagesJson.isBlank()) "{}" else messagesJson)
            return """
                (function(global) {
                    global.self = global;
                    global.globalThis = global;

                    function __safeStringify(val) {
                        var seen = [];
                        return JSON.stringify(val, function(k, v) {
                            if (typeof v === 'bigint') return v.toString();
                            if (v instanceof Error) {
                                return { name: v.name, message: v.message, stack: v.stack };
                            }
                            if (typeof v === 'object' && v !== null) {
                                if (seen.indexOf(v) !== -1) return '[Circular]';
                                seen.push(v);
                            }
                            return v;
                        });
                    }

                    function __uint8ToBase64(bytes) {
                        if (!bytes || bytes.length === 0) return '';
                        var CHUNK = 0x8000;
                        var parts = [];
                        for (var i = 0; i < bytes.length; i += CHUNK) {
                            var sub = bytes.subarray(i, Math.min(i + CHUNK, bytes.length));
                            parts.push(String.fromCharCode.apply(null, sub));
                        }
                        return global.btoa(parts.join(''));
                    }

                    function __base64ToUint8(b64) {
                        if (!b64) return new Uint8Array(0);
                        var bin = global.atob(String(b64));
                        var out = new Uint8Array(bin.length);
                        for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
                        return out;
                    }

                    // 1. Base64 encoding/decoding utilities (Web Worker standards)
                    var _b64chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=';
                    global.btoa = global.btoa || function(input) {
                        var str = String(input);
                        var output = '';
                        for (var block = 0, charCode, i = 0, map = _b64chars;
                             str.charAt(i | 0) || (map = '=', i % 1);
                             output += map.charAt(63 & block >> 8 - i % 1 * 8)) {
                            charCode = str.charCodeAt(i += 3/4);
                            if (charCode > 0xFF) {
                                throw new Error("'btoa' failed: The string to be encoded contains characters outside of the Latin1 range.");
                            }
                            block = block << 8 | charCode;
                        }
                        return output;
                    };
                    global.atob = global.atob || function(input) {
                        var str = String(input).replace(/[=]+$/, '');
                        if (str.length % 4 === 1) {
                            throw new Error("'atob' failed: The string to be decoded is not correctly encoded.");
                        }
                        var output = '';
                        for (var bc = 0, bs = 0, buffer, i = 0;
                             buffer = str.charAt(i++);
                             ~buffer && (bs = bc % 4 ? bs * 64 + buffer : buffer,
                               bc++ % 4) ? output += String.fromCharCode(255 & bs >> (-2 * bc & 6)) : 0
                            ) {
                            buffer = _b64chars.indexOf(buffer);
                        }
                        return output;
                    };

                    // 2. Console implementation
                    function __formatConsoleArgs(rawArgs) {
                        var list = Array.prototype.slice.call(rawArgs);
                        return list.map(function(a) {
                            if (a === null) return 'null';
                            if (a === undefined) return 'undefined';
                            if (typeof a === 'bigint') return a.toString();
                            if (a instanceof Error) return a.stack || a.message || String(a);
                            if (typeof a === 'object') {
                                try { return __safeStringify(a); } catch (_) { return String(a); }
                            }
                            return String(a);
                        }).join(' ');
                    }
                    global.console = {
                        log: function() { __orionNativeConsole('log', __formatConsoleArgs(arguments)); },
                        info: function() { __orionNativeConsole('info', __formatConsoleArgs(arguments)); },
                        warn: function() { __orionNativeConsole('warn', __formatConsoleArgs(arguments)); },
                        error: function() { __orionNativeConsole('error', __formatConsoleArgs(arguments)); },
                        debug: function() { __orionNativeConsole('debug', __formatConsoleArgs(arguments)); }
                    };

                    // 3. Timers
                    var __nextTimerId = 1;
                    var __timerMap = {};

                    global.setTimeout = function(fn, delay) {
                        var extraArgs = Array.prototype.slice.call(arguments, 2);
                        var id = __nextTimerId++;
                        __timerMap[id] = { fn: fn, args: extraArgs, isInterval: false };
                        __orionNativeSetTimer(false, Math.max(0, delay || 0), id);
                        return id;
                    };

                    global.clearTimeout = function(id) {
                        delete __timerMap[id];
                        __orionNativeClearTimer(id);
                    };

                    global.setInterval = function(fn, period) {
                        var extraArgs = Array.prototype.slice.call(arguments, 2);
                        var id = __nextTimerId++;
                        __timerMap[id] = { fn: fn, args: extraArgs, isInterval: true };
                        __orionNativeSetTimer(true, Math.max(0, period || 0), id);
                        return id;
                    };

                    global.clearInterval = function(id) {
                        global.clearTimeout(id);
                    };

                    global.__orionFireTimer = function(id) {
                        var item = __timerMap[id];
                        if (!item) return;
                        if (!item.isInterval) {
                            delete __timerMap[id];
                        }
                        try {
                            if (typeof item.fn === 'function') {
                                item.fn.apply(null, item.args);
                            } else if (typeof item.fn === 'string') {
                                (new Function(item.fn))();
                            }
                        } catch (e) {
                            console.error('Timer execution error: ' + (e.stack || e.message || e));
                        }
                    };

                    // 4. Microtasks
                    // Use V8's native Promise microtask queue. The previous JS-side array was
                    // never guaranteed to drain at every checkpoint and could reorder Promise jobs.
                    global.queueMicrotask = function(fn) {
                        if (typeof fn !== 'function') throw new TypeError('queueMicrotask callback must be a function');
                        Promise.resolve().then(fn);
                    };

                    // Kept as a compatibility no-op for older Orion bridge callers. Native V8
                    // checkpoints are driven by the C++ context after each worker turn/event.
                    global.__orionDrainMicrotasks = function() {};

                    // 5. Host bridge async request/response
                    var __reqCounter = 1;
                    var __pendingCalls = {};

                    function __callHost(apiName, argsArray, callback) {
                        var reqId = 'v8_req_' + (__reqCounter++) + '_' + Date.now();
                        var isPromise = false;
                        var resolveFn = null;
                        var rejectFn = null;

                        if (typeof callback === 'function') {
                            __pendingCalls[reqId] = { callback: callback, isPromise: false };
                        } else {
                            isPromise = true;
                            var p = new Promise(function(resolve, reject) {
                                resolveFn = resolve;
                                rejectFn = reject;
                            });
                            __pendingCalls[reqId] = { resolve: resolveFn, reject: rejectFn, isPromise: true };
                        }

                        var normalizedArgs = Array.isArray(argsArray) ? argsArray : (argsArray !== undefined && argsArray !== null ? [argsArray] : []);
                        var payloadStr = __safeStringify({ args: normalizedArgs });

                        try {
                            __orionNativeHostBridge(apiName, reqId, payloadStr);
                        } catch (e) {
                            delete __pendingCalls[reqId];
                            if (isPromise) {
                                rejectFn(e);
                            } else if (typeof callback === 'function') {
                                if (global.chrome && global.chrome.runtime) {
                                    global.chrome.runtime.lastError = { message: e.message || String(e) };
                                }
                                callback(undefined);
                            }
                        }

                        if (isPromise) {
                            return p;
                        }
                    }

                    global.__orionResolveHostCall = function(reqId, resultJson, errorMsg) {
                        var pending = __pendingCalls[reqId];
                        if (!pending) return;
                        delete __pendingCalls[reqId];

                        var parsed = undefined;
                        if (typeof resultJson === 'string') {
                            if (resultJson.length > 0) {
                                try { parsed = JSON.parse(resultJson); } catch (e) { parsed = resultJson; }
                            }
                        } else if (resultJson !== undefined) {
                            parsed = resultJson;
                        }

                        if (errorMsg) {
                            if (global.chrome && global.chrome.runtime) {
                                global.chrome.runtime.lastError = { message: errorMsg };
                            }
                            if (pending.isPromise) {
                                pending.reject(new Error(errorMsg));
                            } else {
                                pending.callback(undefined);
                            }
                        } else {
                            if (global.chrome && global.chrome.runtime) {
                                global.chrome.runtime.lastError = null;
                            }
                            if (pending.isPromise) {
                                pending.resolve(parsed);
                            } else {
                                pending.callback(parsed);
                            }
                        }
                    };

                    // 6. ExtendableEvent and waitUntil implementation
                    function ExtendableEvent(type) {
                        this.type = type;
                        var waitId = 'wait_' + (++__reqCounter) + '_' + Date.now();
                        this.waitUntil = function(promise) {
                            if (promise && typeof promise.then === 'function') {
                                __callHost('runtime.keepalive', ['startWaitUntil', waitId, 'waitUntil_' + type]);
                                promise.then(function() {
                                    __callHost('runtime.keepalive', ['endWaitUntil', waitId]);
                                }, function(err) {
                                    __callHost('runtime.keepalive', ['endWaitUntil', waitId]);
                                });
                            }
                        };
                    }
                    global.ExtendableEvent = ExtendableEvent;

                    var __workerListeners = {};
                    global.addEventListener = function(type, fn) {
                        if (typeof fn !== 'function') return;
                        __workerListeners[type] = __workerListeners[type] || [];
                        if (__workerListeners[type].indexOf(fn) === -1) {
                            __workerListeners[type].push(fn);
                        }
                    };
                    global.removeEventListener = function(type, fn) {
                        var list = __workerListeners[type];
                        if (!list) return;
                        var idx = list.indexOf(fn);
                        if (idx !== -1) list.splice(idx, 1);
                    };

                    // 7. Chrome Event implementation
                    var __eventObjects = {};
                    function __createEvent(eventName) {
                        if (eventName && __eventObjects[eventName]) return __eventObjects[eventName];
                        var listeners = [];
                        var registered = false;
                        var registerWithHost = function() {
                            if (!registered && eventName) {
                                registered = true;
                                try { __callHost('runtime.registerEventListener', [eventName]); }
                                catch (e) { registered = false; console.error('Failed to register event ' + eventName + ': ' + e); }
                            }
                        };
                        var unregisterFromHost = function() {
                            if (registered && eventName) {
                                registered = false;
                                try { __callHost('runtime.unregisterEventListener', [eventName]); }
                                catch (e) { console.error('Failed to unregister event ' + eventName + ': ' + e); }
                            }
                        };
                        var eventObject = {
                            addListener: function(fn) {
                                if (typeof fn === 'function' && listeners.indexOf(fn) === -1) {
                                    listeners.push(fn);
                                    registerWithHost();
                                }
                            },
                            removeListener: function(fn) {
                                var idx = listeners.indexOf(fn);
                                if (idx !== -1) listeners.splice(idx, 1);
                                if (listeners.length === 0) unregisterFromHost();
                            },
                            hasListener: function(fn) { return listeners.indexOf(fn) !== -1; },
                            hasListeners: function() { return listeners.length > 0; },
                            _dispatch: function() {
                                var args = Array.prototype.slice.call(arguments);
                                var asyncExpected = false;
                                var copy = listeners.slice();
                                for (var i = 0; i < copy.length; i++) {
                                    try {
                                        var res = copy[i].apply(null, args);
                                        if (res === true) {
                                            asyncExpected = true;
                                        } else if (res && typeof res.then === 'function') {
                                            asyncExpected = true;
                                            let eventKeepId = 'event_' + (++__reqCounter) + '_' + Date.now();
                                            __callHost('runtime.keepalive', ['startKeepalive', eventKeepId, 'EVENT_PROMISE:' + (eventName || 'unknown')]);
                                            Promise.resolve(res).then(function() {
                                                __callHost('runtime.keepalive', ['endKeepalive', eventKeepId]);
                                            }, function() {
                                                __callHost('runtime.keepalive', ['endKeepalive', eventKeepId]);
                                            });
                                        }
                                    } catch (e) {
                                        console.error('Event listener error: ' + (e.stack || e.message || e));
                                    }
                                }
                                return asyncExpected;
                            }
                        };
                        if (eventName) __eventObjects[eventName] = eventObject;
                        return eventObject;
                    }

                    // 8. Port implementation
                    var __activePorts = {};
                    function Port(channelId, name, sender) {
                        this.channelId = channelId;
                        this.name = name || '';
                        this.sender = sender || { id: '${extensionId}' };
                        this.onMessage = __createEvent();
                        this.onDisconnect = __createEvent();
                        var self = this;
                        this.postMessage = function(msg) {
                            __callHost('runtime.portPostMessage', [channelId, msg]);
                        };
                        this.disconnect = function() {
                            delete __activePorts[channelId];
                            __callHost('runtime.portDisconnect', [channelId]);
                        };
                    }

                    // 9. Chrome / Browser API surface
                    var extId = '${extensionId}';
                    var __manifestJson = ${manifestLiteral};
                    var __i18nMessages = {};
                    try { __i18nMessages = JSON.parse(${messagesLiteral} || '{}') || {}; } catch (_) { __i18nMessages = {}; }
                    global.chrome = {
                        runtime: {
                            id: extId,
                            lastError: null,
                            getURL: function(path) {
                                return 'chrome-extension://' + extId + '/' + (path ? String(path).replace(/^\/+/, '') : '');
                            },
                            getManifest: function() {
                                try { return JSON.parse(__manifestJson); } catch (e) { return {}; }
                            },
                            getVersion: function() {
                                try { var m = JSON.parse(__manifestJson); return m.version || ''; } catch (e) { return ''; }
                            },
                            ContextType: {
                                TAB: 'TAB',
                                POPUP: 'POPUP',
                                BACKGROUND: 'BACKGROUND',
                                OFFSCREEN_DOCUMENT: 'OFFSCREEN_DOCUMENT',
                                SIDE_PANEL: 'SIDE_PANEL',
                                DEVELOPER_TOOLS: 'DEVELOPER_TOOLS'
                            },
                            OnInstalledReason: {
                                INSTALL: 'install',
                                UPDATE: 'update',
                                CHROME_UPDATE: 'chrome_update',
                                SHARED_MODULE_UPDATE: 'shared_module_update'
                            },
                            PlatformOs: {
                                MAC: 'mac',
                                WIN: 'win',
                                ANDROID: 'android',
                                CROS: 'cros',
                                LINUX: 'linux',
                                OPENBSD: 'openbsd'
                            },
                            PlatformArch: {
                                ARM: 'arm',
                                ARM64: 'arm64',
                                X86_32: 'x86-32',
                                X86_64: 'x86-64',
                                MIPS: 'mips',
                                MIPS64: 'mips64'
                            },
                            getPlatformInfo: function(cb) { return __callHost('runtime.getPlatformInfo', [], cb); },
                            openOptionsPage: function(cb) { return __callHost('runtime.openOptionsPage', [], cb); },
                            setUninstallURL: function(url, cb) { return __callHost('runtime.setUninstallURL', [url], cb); },
                            getContexts: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('runtime.getContexts', [filter || {}], cb);
                            },
                            reload: function() { return __callHost('runtime.reload', []); },

                            sendMessage: function(arg1, arg2, arg3, arg4) {
                                var targetId = extId;
                                var message = arg1;
                                var options = {};
                                var cb = null;
                                if (typeof arg1 === 'string' && arguments.length > 1 && typeof arg2 !== 'function') {
                                    targetId = arg1;
                                    message = arg2;
                                    if (typeof arg3 === 'function') {
                                        cb = arg3;
                                    } else if (typeof arg3 === 'object' && arg3 !== null) {
                                        options = arg3;
                                        if (typeof arg4 === 'function') cb = arg4;
                                    }
                                } else {
                                    if (typeof arg2 === 'function') {
                                        cb = arg2;
                                    } else if (typeof arg2 === 'object' && arg2 !== null) {
                                        options = arg2;
                                        if (typeof arg3 === 'function') cb = arg3;
                                    }
                                }
                                return __callHost('runtime.sendMessage', [targetId, message, options], cb);
                            },
                            connect: function(arg1, arg2) {
                                var targetId = extId;
                                var name = '';
                                if (typeof arg1 === 'string') {
                                    targetId = arg1;
                                    if (arg2 && arg2.name) name = arg2.name;
                                } else if (arg1 && typeof arg1 === 'object') {
                                    if (arg1.name) name = arg1.name;
                                }
                                var channelId = 'channel_' + (++__reqCounter) + '_' + Date.now();
                                var port = new Port(channelId, name, { id: extId });
                                __activePorts[channelId] = port;
                                __callHost('runtime.portConnect', [targetId, channelId, name]);
                                return port;
                            },
                            onMessage: __createEvent('runtime.onMessage'),
                            onConnect: __createEvent('runtime.onConnect'),
                            onInstalled: __createEvent('runtime.onInstalled'),
                            onStartup: __createEvent('runtime.onStartup'),
                            onSuspend: __createEvent('runtime.onSuspend'),
                            onSuspendCanceled: __createEvent('runtime.onSuspendCanceled'),
                            onMessageExternal: __createEvent('runtime.onMessageExternal'),
                            onConnectExternal: __createEvent('runtime.onConnectExternal'),
                            onUpdateAvailable: __createEvent('runtime.onUpdateAvailable')
                        },
                        storage: {
                            local: {
                                get: function(keys, cb) {
                                    if (typeof keys === 'function') { cb = keys; keys = null; }
                                    return __callHost('storage.local.get', ['local', keys === undefined ? null : keys], cb);
                                },
                                set: function(items, cb) { return __callHost('storage.local.set', ['local', items], cb); },
                                remove: function(keys, cb) { return __callHost('storage.local.remove', ['local', keys], cb); },
                                clear: function(cb) { return __callHost('storage.local.clear', ['local'], cb); },
                                getBytesInUse: function(keys, cb) {
                                    if (typeof keys === 'function') { cb = keys; keys = null; }
                                    return __callHost('storage.local.getBytesInUse', ['local', keys === undefined ? null : keys], cb);
                                },
                                getKeys: function(cb) { return __callHost('storage.local.getKeys', ['local'], cb); },
                                setAccessLevel: function(details, cb) { return __callHost('storage.local.setAccessLevel', ['local', details && details.accessLevel ? details.accessLevel : 'TRUSTED_AND_UNTRUSTED_CONTEXTS'], cb); },
                                getAccessLevel: function(cb) { return __callHost('storage.local.getAccessLevel', ['local'], cb); },
                                onChanged: __createEvent('storage.local.onChanged')
                            },
                            sync: {
                                get: function(keys, cb) {
                                    if (typeof keys === 'function') { cb = keys; keys = null; }
                                    return __callHost('storage.sync.get', ['sync', keys === undefined ? null : keys], cb);
                                },
                                set: function(items, cb) { return __callHost('storage.sync.set', ['sync', items], cb); },
                                remove: function(keys, cb) { return __callHost('storage.sync.remove', ['sync', keys], cb); },
                                clear: function(cb) { return __callHost('storage.sync.clear', ['sync'], cb); },
                                getBytesInUse: function(keys, cb) {
                                    if (typeof keys === 'function') { cb = keys; keys = null; }
                                    return __callHost('storage.sync.getBytesInUse', ['sync', keys === undefined ? null : keys], cb);
                                },
                                getKeys: function(cb) { return __callHost('storage.sync.getKeys', ['sync'], cb); },
                                setAccessLevel: function(details, cb) { return __callHost('storage.sync.setAccessLevel', ['sync', details && details.accessLevel ? details.accessLevel : 'TRUSTED_AND_UNTRUSTED_CONTEXTS'], cb); },
                                getAccessLevel: function(cb) { return __callHost('storage.sync.getAccessLevel', ['sync'], cb); },
                                onChanged: __createEvent('storage.sync.onChanged')
                            },
                            session: {
                                get: function(keys, cb) {
                                    if (typeof keys === 'function') { cb = keys; keys = null; }
                                    return __callHost('storage.session.get', ['session', keys === undefined ? null : keys], cb);
                                },
                                set: function(items, cb) { return __callHost('storage.session.set', ['session', items], cb); },
                                remove: function(keys, cb) { return __callHost('storage.session.remove', ['session', keys], cb); },
                                clear: function(cb) { return __callHost('storage.session.clear', ['session'], cb); },
                                getBytesInUse: function(keys, cb) {
                                    if (typeof keys === 'function') { cb = keys; keys = null; }
                                    return __callHost('storage.session.getBytesInUse', ['session', keys === undefined ? null : keys], cb);
                                },
                                getKeys: function(cb) { return __callHost('storage.session.getKeys', ['session'], cb); },
                                setAccessLevel: function(details, cb) { return __callHost('storage.session.setAccessLevel', ['session', details && details.accessLevel ? details.accessLevel : 'TRUSTED_AND_UNTRUSTED_CONTEXTS'], cb); },
                                getAccessLevel: function(cb) { return __callHost('storage.session.getAccessLevel', ['session'], cb); },
                                onChanged: __createEvent('storage.session.onChanged')
                            },
                            onChanged: __createEvent('storage.onChanged')
                        },
                        tabs: {
                            query: function(queryInfo, cb) {
                                if (typeof queryInfo === 'function') { cb = queryInfo; queryInfo = {}; }
                                return __callHost('tabs.query', [queryInfo || {}], cb);
                            },
                            get: function(tabId, cb) { return __callHost('tabs.get', [tabId], cb); },
                            sendMessage: function(tabId, message, optionsOrCallback, responseCallback) {
                                var opts = {};
                                var cb = null;
                                if (typeof optionsOrCallback === 'function') {
                                    cb = optionsOrCallback;
                                } else if (typeof optionsOrCallback === 'object' && optionsOrCallback !== null) {
                                    opts = optionsOrCallback;
                                    if (typeof responseCallback === 'function') cb = responseCallback;
                                }
                                return __callHost('tabs.sendMessage', [tabId, message, opts], cb);
                            },
                            connect: function(tabId, connectInfo) {
                                var name = (connectInfo && connectInfo.name) ? connectInfo.name : '';
                                var channelId = 'tab_channel_' + (++__reqCounter) + '_' + Date.now();
                                var port = new Port(channelId, name, { id: extId, tabId: tabId });
                                __activePorts[channelId] = port;
                                var infoPayload = {
                                    name: name,
                                    frameId: (connectInfo && connectInfo.frameId !== undefined) ? connectInfo.frameId : -1,
                                    channelId: channelId
                                };
                                __callHost('tabs.connect', [tabId, infoPayload]);
                                return port;
                            },
                            create: function(createProperties, cb) { return __callHost('tabs.create', [createProperties || {}], cb); },
                            update: function(tabId, updateProperties, cb) {
                                if (typeof tabId === 'object' && tabId !== null) {
                                    cb = updateProperties;
                                    updateProperties = tabId;
                                    tabId = null;
                                }
                                return __callHost('tabs.update', [tabId, updateProperties || {}], cb);
                            },
                            reload: function(tabId, reloadProperties, cb) {
                                if (typeof tabId === 'function') { cb = tabId; tabId = null; reloadProperties = {}; }
                                else if (typeof reloadProperties === 'function') { cb = reloadProperties; reloadProperties = {}; }
                                return __callHost('tabs.reload', [tabId, reloadProperties || {}], cb);
                            },
                            remove: function(tabIds, cb) { return __callHost('tabs.remove', [tabIds], cb); },
                            onUpdated: __createEvent('tabs.onUpdated'),
                            onCreated: __createEvent('tabs.onCreated'),
                            onRemoved: __createEvent('tabs.onRemoved'),
                            onActivated: __createEvent('tabs.onActivated'),
                            onAttached: __createEvent('tabs.onAttached'),
                            onDetached: __createEvent('tabs.onDetached'),
                            onHighlighted: __createEvent('tabs.onHighlighted'),
                            onMoved: __createEvent('tabs.onMoved'),
                            onReplaced: __createEvent('tabs.onReplaced'),
                            onZoomChange: __createEvent('tabs.onZoomChange')
                        },
                        alarms: {
                            create: function(nameOrInfo, alarmInfo) {
                                var name = '';
                                var info = {};
                                if (typeof nameOrInfo === 'string') {
                                    name = nameOrInfo;
                                    info = alarmInfo || {};
                                } else if (typeof nameOrInfo === 'object' && nameOrInfo !== null) {
                                    info = nameOrInfo;
                                }
                                return __callHost('alarms.create', [name, info]);
                            },
                            get: function(name, cb) {
                                if (typeof name === 'function') { cb = name; name = ''; }
                                return __callHost('alarms.get', [name || ''], cb);
                            },
                            getAll: function(cb) { return __callHost('alarms.getAll', [], cb); },
                            clear: function(name, cb) {
                                if (typeof name === 'function') { cb = name; name = ''; }
                                return __callHost('alarms.clear', [name || ''], cb);
                            },
                            clearAll: function(cb) { return __callHost('alarms.clearAll', [], cb); },
                            onAlarm: __createEvent('alarms.onAlarm')
                        },
                        action: {
                            setIcon: function(details, cb) { return __callHost('action.setIcon', [details], cb); },
                            setTitle: function(details, cb) { return __callHost('action.setTitle', [details], cb); },
                            setBadgeText: function(details, cb) { return __callHost('action.setBadgeText', [details], cb); },
                            setBadgeBackgroundColor: function(details, cb) { return __callHost('action.setBadgeBackgroundColor', [details], cb); },
                            setBadgeTextColor: function(details, cb) { return __callHost('action.setBadgeTextColor', [details], cb); },
                            setPopup: function(details, cb) { return __callHost('action.setPopup', [details], cb); },
                            getPopup: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('action.getPopup', [details || {}], cb);
                            },
                            getBadgeText: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('action.getBadgeText', [details || {}], cb);
                            },
                            getBadgeBackgroundColor: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('action.getBadgeBackgroundColor', [details || {}], cb);
                            },
                            getTitle: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('action.getTitle', [details || {}], cb);
                            },
                            enable: function(tabId, cb) {
                                if (typeof tabId === 'function') { cb = tabId; tabId = null; }
                                var details = (tabId && typeof tabId === 'object') ? tabId : (tabId !== null && tabId !== undefined ? { tabId: tabId } : {});
                                return __callHost('action.enable', [details], cb);
                            },
                            disable: function(tabId, cb) {
                                if (typeof tabId === 'function') { cb = tabId; tabId = null; }
                                var details = (tabId && typeof tabId === 'object') ? tabId : (tabId !== null && tabId !== undefined ? { tabId: tabId } : {});
                                return __callHost('action.disable', [details], cb);
                            },
                            isEnabled: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('action.isEnabled', [details || {}], cb);
                            },
                            getUserSettings: function(cb) {
                                return __callHost('action.getUserSettings', [], cb);
                            },
                            openPopup: function(options, cb) {
                                if (typeof options === 'function') { cb = options; options = {}; }
                                return __callHost('action.openPopup', [options || {}], cb);
                            },
                            onClicked: __createEvent('action.onClicked')
                        },
                        cookies: {
                            get: function(details, cb) { return __callHost('cookies.get', [details], cb); },
                            getAll: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('cookies.getAll', [details || {}], cb);
                            },
                            set: function(details, cb) { return __callHost('cookies.set', [details], cb); },
                            remove: function(details, cb) { return __callHost('cookies.remove', [details], cb); },
                            onChanged: __createEvent('cookies.onChanged')
                        },
                        scripting: {
                            executeScript: function(injection, cb) { return __callHost('scripting.executeScript', [injection], cb); },
                            insertCSS: function(injection, cb) { return __callHost('scripting.insertCSS', [injection], cb); },
                            removeCSS: function(injection, cb) { return __callHost('scripting.removeCSS', [injection], cb); },
                            registerContentScripts: function(scripts, cb) { return __callHost('scripting.registerContentScripts', [scripts], cb); },
                            unregisterContentScripts: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('scripting.unregisterContentScripts', [filter || {}], cb);
                            },
                            updateContentScripts: function(scripts, cb) { return __callHost('scripting.updateContentScripts', [scripts], cb); },
                            getRegisteredContentScripts: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('scripting.getRegisteredContentScripts', [filter || {}], cb);
                            }
                        },
                        userScripts: {
                            register: function(scripts, cb) { return __callHost('userScripts.register', [scripts || []], cb); },
                            unregister: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('userScripts.unregister', [filter || {}], cb);
                            },
                            update: function(scripts, cb) { return __callHost('userScripts.update', [scripts || []], cb); },
                            getScripts: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('userScripts.getScripts', [filter || {}], cb);
                            },
                            configureWorld: function(properties, cb) { return __callHost('userScripts.configureWorld', [properties || {}], cb); },
                            getWorldConfigurations: function(cb) { return __callHost('userScripts.getWorldConfigurations', [], cb); },
                            resetWorldConfiguration: function(worldId, cb) {
                                if (typeof worldId === 'function') { cb = worldId; worldId = null; }
                                return __callHost('userScripts.resetWorldConfiguration', worldId ? [worldId] : [], cb);
                            }
                        },
                        permissions: {
                            contains: function(permissions, cb) { return __callHost('permissions.contains', [permissions], cb); },
                            request: function(permissions, cb) { return __callHost('permissions.request', [permissions], cb); },
                            remove: function(permissions, cb) { return __callHost('permissions.remove', [permissions], cb); },
                            getAll: function(cb) { return __callHost('permissions.getAll', [], cb); }
                        },
                        contextMenus: {
                            create: function(props, cb) { return __callHost('contextMenus.create', [props], cb); },
                            update: function(id, props, cb) { return __callHost('contextMenus.update', [id, props], cb); },
                            remove: function(id, cb) { return __callHost('contextMenus.remove', [id], cb); },
                            removeAll: function(cb) { return __callHost('contextMenus.removeAll', [], cb); },
                            onClicked: __createEvent('contextMenus.onClicked')
                        },
                        bookmarks: {
                            get: function(ids, cb) { return __callHost('bookmarks.get', [ids], cb); },
                            getChildren: function(id, cb) { return __callHost('bookmarks.getChildren', [id], cb); },
                            getRecent: function(numberOfItems, cb) { return __callHost('bookmarks.getRecent', [numberOfItems], cb); },
                            getTree: function(cb) { return __callHost('bookmarks.getTree', [], cb); },
                            getSubTree: function(id, cb) { return __callHost('bookmarks.getSubTree', [id], cb); },
                            search: function(query, cb) { return __callHost('bookmarks.search', [query], cb); },
                            create: function(details, cb) { return __callHost('bookmarks.create', [details], cb); },
                            update: function(id, changes, cb) { return __callHost('bookmarks.update', [id, changes], cb); },
                            move: function(id, destination, cb) { return __callHost('bookmarks.move', [id, destination], cb); },
                            remove: function(id, cb) { return __callHost('bookmarks.remove', [id], cb); },
                            removeTree: function(id, cb) { return __callHost('bookmarks.removeTree', [id], cb); },
                            onCreated: __createEvent('bookmarks.onCreated'),
                            onRemoved: __createEvent('bookmarks.onRemoved'),
                            onChanged: __createEvent('bookmarks.onChanged'),
                            onMoved: __createEvent('bookmarks.onMoved'),
                            onChildrenReordered: __createEvent('bookmarks.onChildrenReordered'),
                            onImportBegan: __createEvent('bookmarks.onImportBegan'),
                            onImportEnded: __createEvent('bookmarks.onImportEnded')
                        },
                        history: {
                            search: function(details, cb) { return __callHost('history.search', [details || {}], cb); },
                            getVisits: function(details, cb) { return __callHost('history.getVisits', [details || {}], cb); },
                            addUrl: function(details, cb) { return __callHost('history.addUrl', [details || {}], cb); },
                            deleteUrl: function(details, cb) { return __callHost('history.deleteUrl', [details || {}], cb); },
                            deleteRange: function(range, cb) { return __callHost('history.deleteRange', [range || {}], cb); },
                            deleteAll: function(cb) { return __callHost('history.deleteAll', [], cb); },
                            onVisited: __createEvent('history.onVisited'),
                            onVisitRemoved: __createEvent('history.onVisitRemoved')
                        },
                        downloads: {
                            download: function(options, cb) { return __callHost('downloads.download', [options || {}], cb); },
                            search: function(query, cb) { return __callHost('downloads.search', [query || {}], cb); },
                            pause: function(id, cb) { return __callHost('downloads.pause', [id], cb); },
                            resume: function(id, cb) { return __callHost('downloads.resume', [id], cb); },
                            cancel: function(id, cb) { return __callHost('downloads.cancel', [id], cb); },
                            removeFile: function(id, cb) { return __callHost('downloads.removeFile', [id], cb); },
                            erase: function(query, cb) { return __callHost('downloads.erase', [query || {}], cb); },
                            open: function(id, cb) { return __callHost('downloads.open', [id], cb); },
                            onCreated: __createEvent('downloads.onCreated'),
                            onChanged: __createEvent('downloads.onChanged'),
                            onDeterminingFilename: __createEvent('downloads.onDeterminingFilename'),
                            onErased: __createEvent('downloads.onErased')
                        },
                        windows: {
                            WINDOW_ID_NONE: -1,
                            WINDOW_ID_CURRENT: -2,
                            get: function(windowId, getInfo, cb) {
                                if (typeof getInfo === 'function') { cb = getInfo; getInfo = {}; }
                                return __callHost('windows.get', [windowId, getInfo || {}], cb);
                            },
                            getCurrent: function(populate, cb) {
                                if (typeof populate === 'function') { cb = populate; populate = {}; }
                                return __callHost('windows.getCurrent', [populate || {}], cb);
                            },
                            getLastFocused: function(populate, cb) {
                                if (typeof populate === 'function') { cb = populate; populate = {}; }
                                return __callHost('windows.getLastFocused', [populate || {}], cb);
                            },
                            getAll: function(getInfo, cb) {
                                if (typeof getInfo === 'function') { cb = getInfo; getInfo = {}; }
                                return __callHost('windows.getAll', [getInfo || {}], cb);
                            },
                            update: function(windowId, updateInfo, cb) { return __callHost('windows.update', [windowId, updateInfo || {}], cb); },
                            remove: function(windowId, cb) { return __callHost('windows.remove', [windowId], cb); },
                            onCreated: __createEvent('windows.onCreated'),
                            onRemoved: __createEvent('windows.onRemoved'),
                            onFocusChanged: __createEvent('windows.onFocusChanged')
                        },
                        tabGroups: {
                            query: function(queryInfo, cb) {
                                if (typeof queryInfo === 'function') { cb = queryInfo; queryInfo = {}; }
                                return __callHost('tabGroups.query', [queryInfo || {}], cb);
                            },
                            get: function(groupId, cb) { return __callHost('tabGroups.get', [groupId], cb); },
                            update: function(groupId, updateInfo, cb) { return __callHost('tabGroups.update', [groupId, updateInfo || {}], cb); },
                            move: function(groupId, moveInfo, cb) { return __callHost('tabGroups.move', [groupId, moveInfo || {}], cb); }
                        },
                        sessions: {
                            restore: function(sessionId, cb) { return __callHost('sessions.restore', [sessionId], cb); },
                            getDevices: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('sessions.getDevices', [filter || {}], cb);
                            },
                            getRecentlyClosed: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('sessions.getRecentlyClosed', [filter || {}], cb);
                            }
                        },
                        declarativeNetRequest: {
                            DYNAMIC_RULESET_ID: '_dynamic',
                            SESSION_RULESET_ID: '_session',
                            GUARANTEED_MINIMUM_STATIC_RULES: 30000,
                            MAX_NUMBER_OF_DYNAMIC_RULES: 5000,
                            MAX_NUMBER_OF_SESSION_RULES: 5000,
                            MAX_NUMBER_OF_DYNAMIC_AND_SESSION_RULES: 5000,
                            MAX_NUMBER_OF_REGEX_RULES: 1000,
                            MAX_NUMBER_OF_ENABLED_STATIC_RULESETS: 50,
                            MAX_NUMBER_OF_STATIC_RULESETS: 100,
                            RuleActionType: {
                                BLOCK: 'block',
                                REDIRECT: 'redirect',
                                ALLOW: 'allow',
                                UPGRADE_SCHEME: 'upgradeScheme',
                                MODIFY_HEADERS: 'modifyHeaders',
                                ALLOW_ALL_REQUESTS: 'allowAllRequests'
                            },
                            ResourceType: {
                                MAIN_FRAME: 'main_frame',
                                SUB_FRAME: 'sub_frame',
                                STYLESHEET: 'stylesheet',
                                SCRIPT: 'script',
                                IMAGE: 'image',
                                FONT: 'font',
                                OBJECT: 'object',
                                XMLHTTPREQUEST: 'xmlhttprequest',
                                PING: 'ping',
                                CSP_REPORT: 'csp_report',
                                MEDIA: 'media',
                                WEBSOCKET: 'websocket',
                                WEBTRANSPORT: 'webtransport',
                                WEBBUNDLE: 'webbundle',
                                OTHER: 'other'
                            },
                            DomainType: {
                                FIRST_PARTY: 'firstParty',
                                THIRD_PARTY: 'thirdParty'
                            },
                            HeaderOperation: {
                                APPEND: 'append',
                                SET: 'set',
                                REMOVE: 'remove'
                            },
                            RequestMethod: {
                                CONNECT: 'connect',
                                DELETE: 'delete',
                                GET: 'get',
                                HEAD: 'head',
                                OPTIONS: 'options',
                                OTHER: 'other',
                                PATCH: 'patch',
                                POST: 'post',
                                PUT: 'put'
                            },
                            updateDynamicRules: function(options, cb) { return __callHost('declarativeNetRequest.updateDynamicRules', [options || {}], cb); },
                            getDynamicRules: function(options, cb) {
                                if (typeof options === 'function') { cb = options; options = {}; }
                                return __callHost('declarativeNetRequest.getDynamicRules', [options || {}], cb);
                            },
                            updateSessionRules: function(options, cb) { return __callHost('declarativeNetRequest.updateSessionRules', [options || {}], cb); },
                            getSessionRules: function(options, cb) {
                                if (typeof options === 'function') { cb = options; options = {}; }
                                return __callHost('declarativeNetRequest.getSessionRules', [options || {}], cb);
                            },
                            getMatchedRules: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('declarativeNetRequest.getMatchedRules', [filter || {}], cb);
                            },
                            isRegexSupported: function(details, cb) { return __callHost('declarativeNetRequest.isRegexSupported', [details || {}], cb); },
                            setExtensionActionOptions: function(details, cb) { return __callHost('declarativeNetRequest.setExtensionActionOptions', [details || {}], cb); },
                            getEnabledRulesets: function(cb) { return __callHost('declarativeNetRequest.getEnabledRulesets', [], cb); },
                            updateEnabledRulesets: function(options, cb) { return __callHost('declarativeNetRequest.updateEnabledRulesets', [options || {}], cb); },
                            getAvailableStaticRuleCount: function(cb) { return __callHost('declarativeNetRequest.getAvailableStaticRuleCount', [], cb); },
                            testMatchOutcome: function(options, cb) { return __callHost('declarativeNetRequest.testMatchOutcome', [options || {}], cb); },
                            onRuleMatchedDebug: __createEvent('declarativeNetRequest.onRuleMatchedDebug')
                        },
                        i18n: {
                            getUILanguage: function() { return 'en-US'; },
                            getMessage: function(messageName, substitutions) {
                                var name = String(messageName || '');
                                if (name === '@@extension_id') return extId;
                                if (name === '@@ui_locale') return 'en_US';
                                if (name === '@@bidi_dir') return 'ltr';
                                if (name === '@@bidi_reversed_dir') return 'rtl';
                                if (name === '@@bidi_start_edge') return 'left';
                                if (name === '@@bidi_end_edge') return 'right';
                                var entry = __i18nMessages && (Object.prototype.hasOwnProperty.call(__i18nMessages, name) ? __i18nMessages[name] : null);
                                if (!entry) {
                                    var lowerName = name.toLowerCase();
                                    for (var mk in __i18nMessages) {
                                        if (Object.prototype.hasOwnProperty.call(__i18nMessages, mk) && mk.toLowerCase() === lowerName) {
                                            entry = __i18nMessages[mk];
                                            break;
                                        }
                                    }
                                }
                                if (!entry || entry.message === undefined) return '';
                                var msg = String(entry.message);
                                var subs = Array.isArray(substitutions) ? substitutions : (substitutions !== undefined && substitutions !== null ? [substitutions] : []);
                                var placeholders = entry.placeholders || {};
                                var dollar = String.fromCharCode(36);
                                var namedRx = new RegExp('\\x24([A-Za-z0-9_@]+)\\x24', 'g');
                                msg = msg.replace(namedRx, function(m, key) {
                                    var phKey = String(key).toLowerCase();
                                    var ph = null;
                                    for (var pk in placeholders) {
                                        if (Object.prototype.hasOwnProperty.call(placeholders, pk) && pk.toLowerCase() === phKey) {
                                            ph = placeholders[pk];
                                            break;
                                        }
                                    }
                                    if (!ph || ph.content === undefined) return m;
                                    return String(ph.content).replace(new RegExp('\\x24([1-9])', 'g'), function(_, idx) {
                                        var pos = Number(idx) - 1;
                                        return subs[pos] !== undefined ? String(subs[pos]) : '';
                                    });
                                });
                                msg = msg.replace(new RegExp('\\x24\\x24', 'g'), dollar);
                                msg = msg.replace(new RegExp('\\x24([1-9])', 'g'), function(_, idx) {
                                    var pos = Number(idx) - 1;
                                    return subs[pos] !== undefined ? String(subs[pos]) : '';
                                });
                                return msg;
                            },
                            getAcceptLanguages: function(cb) {
                                return __callHost('i18n.getAcceptLanguages', [], cb);
                            },
                            detectLanguage: function(text, cb) {
                                return __callHost('i18n.detectLanguage', [String(text || '')], cb);
                            }
                        },
                        webNavigation: {
                            getFrame: function(details, cb) { return __callHost('webNavigation.getFrame', [details || {}], cb); },
                            getAllFrames: function(details, cb) { return __callHost('webNavigation.getAllFrames', [details || {}], cb); },
                            onBeforeNavigate: __createEvent('webNavigation.onBeforeNavigate'),
                            onCommitted: __createEvent('webNavigation.onCommitted'),
                            onDOMContentLoaded: __createEvent('webNavigation.onDOMContentLoaded'),
                            onCompleted: __createEvent('webNavigation.onCompleted'),
                            onErrorOccurred: __createEvent('webNavigation.onErrorOccurred'),
                            onHistoryStateUpdated: __createEvent('webNavigation.onHistoryStateUpdated'),
                            onReferenceFragmentUpdated: __createEvent('webNavigation.onReferenceFragmentUpdated')
                        },
                        offscreen: {
                            Reason: {
                                TESTING: 'TESTING',
                                AUDIO_PLAYBACK: 'AUDIO_PLAYBACK',
                                IFRAME_SCRIPTING: 'IFRAME_SCRIPTING',
                                DOM_SCRAPING: 'DOM_SCRAPING',
                                BLOBS: 'BLOBS',
                                DOM_PARSER: 'DOM_PARSER',
                                USER_MEDIA: 'USER_MEDIA',
                                DISPLAY_MEDIA: 'DISPLAY_MEDIA',
                                WEB_RTC: 'WEB_RTC',
                                CLIPBOARD: 'CLIPBOARD',
                                LOCAL_STORAGE: 'LOCAL_STORAGE',
                                WORKERS: 'WORKERS',
                                BATTERY_STATUS: 'BATTERY_STATUS',
                                MATCH_MEDIA: 'MATCH_MEDIA',
                                GEOLOCATION: 'GEOLOCATION'
                            },
                            createDocument: function(params, cb) { return __callHost('offscreen.createDocument', [params || {}], cb); },
                            closeDocument: function(cb) { return __callHost('offscreen.closeDocument', [], cb); },
                            hasDocument: function(cb) { return __callHost('offscreen.hasDocument', [], cb); }
                        },
                        management: {
                            get: function(id, cb) { return __callHost('management.get', [id], cb); },
                            getSelf: function(cb) { return __callHost('management.getSelf', [], cb); },
                            getAll: function(cb) { return __callHost('management.getAll', [], cb); },
                            setEnabled: function(id, enabled, cb) { return __callHost('management.setEnabled', [id, enabled], cb); },
                            uninstall: function(id, options, cb) { return __callHost('management.uninstall', [id, options || {}], cb); },
                            onInstalled: __createEvent('management.onInstalled'),
                            onUninstalled: __createEvent('management.onUninstalled'),
                            onEnabled: __createEvent('management.onEnabled'),
                            onDisabled: __createEvent('management.onDisabled')
                        },
                        idle: {
                            queryState: function(detectionIntervalInSeconds, cb) { return __callHost('idle.queryState', [detectionIntervalInSeconds], cb); },
                            setDetectionInterval: function(intervalInSeconds, cb) { return __callHost('idle.setDetectionInterval', [intervalInSeconds], cb); },
                            onStateChanged: __createEvent('idle.onStateChanged')
                        },
                        tts: {
                            speak: function(utterance, options, cb) { return __callHost('tts.speak', [utterance, options || {}], cb); },
                            stop: function(cb) { return __callHost('tts.stop', [], cb); },
                            pause: function(cb) { return __callHost('tts.pause', [], cb); },
                            resume: function(cb) { return __callHost('tts.resume', [], cb); },
                            isSpeaking: function(cb) { return __callHost('tts.isSpeaking', [], cb); },
                            getVoices: function(cb) { return __callHost('tts.getVoices', [], cb); },
                            onEvent: __createEvent('tts.onEvent')
                        },
                        search: {
                            query: function(queryInfo, cb) { return __callHost('search.query', [queryInfo || {}], cb); }
                        },
                        notifications: {
                            create: function(idOrOptions, optionsOrCb, cb) {
                                if (typeof idOrOptions === 'string') return __callHost('notifications.create', [idOrOptions, optionsOrCb || {}], cb);
                                return __callHost('notifications.create', [idOrOptions || {}], optionsOrCb);
                            },
                            update: function(id, options, cb) { return __callHost('notifications.update', [id, options || {}], cb); },
                            clear: function(id, cb) { return __callHost('notifications.clear', [id], cb); },
                            getAll: function(cb) { return __callHost('notifications.getAll', [], cb); },
                            onClosed: __createEvent('notifications.onClosed'),
                            onClicked: __createEvent('notifications.onClicked'),
                            onButtonClicked: __createEvent('notifications.onButtonClicked')
                        },
                        sidePanel: {
                            setOptions: function(options, cb) { return __callHost('sidePanel.setOptions', [options || {}], cb); },
                            getOptions: function(options, cb) { return __callHost('sidePanel.getOptions', [options || {}], cb); },
                            setPanelBehavior: function(options, cb) { return __callHost('sidePanel.setPanelBehavior', [options || {}], cb); },
                            getPanelBehavior: function(cb) { return __callHost('sidePanel.getPanelBehavior', [], cb); },
                            open: function(options, cb) { return __callHost('sidePanel.open', [options || {}], cb); }
                        },
                        omnibox: {
                            setDefaultSuggestion: function(suggestion, cb) { return __callHost('omnibox.setDefaultSuggestion', [suggestion || {}], cb); },
                            onInputStarted: __createEvent('omnibox.onInputStarted'),
                            onInputChanged: __createEvent('omnibox.onInputChanged'),
                            onInputEntered: __createEvent('omnibox.onInputEntered'),
                            onInputCancelled: __createEvent('omnibox.onInputCancelled')
                        },
                        commands: {
                            getAll: function(cb) { return __callHost('commands.getAll', [], cb); },
                            onCommand: __createEvent('commands.onCommand')
                        },
                        topSites: {
                            get: function(cb) { return __callHost('topSites.get', [], cb); }
                        },
                        system: {
                            cpu: { getInfo: function(cb) { return __callHost('system.cpu.getInfo', [], cb); } },
                            memory: { getInfo: function(cb) { return __callHost('system.memory.getInfo', [], cb); } },
                            storage: { getInfo: function(cb) { return __callHost('system.storage.getInfo', [], cb); } }
                        },
                        webRequest: {
                            onBeforeRequest: __createEvent('webRequest.onBeforeRequest'),
                            onBeforeSendHeaders: __createEvent('webRequest.onBeforeSendHeaders'),
                            onHeadersReceived: __createEvent('webRequest.onHeadersReceived'),
                            onCompleted: __createEvent('webRequest.onCompleted'),
                            onErrorOccurred: __createEvent('webRequest.onErrorOccurred')
                        },
                        browsingData: {
                            remove: function(options, dataToRemove, cb) {
                                var opts = Object.assign({}, options || {});
                                if (dataToRemove && typeof dataToRemove === 'object') opts.dataToRemove = dataToRemove;
                                return __callHost('browsingData.remove', [opts], cb);
                            },
                            removeHistory: function(options, cb) { return __callHost('browsingData.removeHistory', [options || {}], cb); },
                            removeDownloads: function(options, cb) { return __callHost('browsingData.removeDownloads', [options || {}], cb); },
                            removeCookies: function(options, cb) { return __callHost('browsingData.removeCookies', [options || {}], cb); },
                            removeBookmarks: function(options, cb) { return __callHost('browsingData.removeBookmarks', [options || {}], cb); },
                            removeCache: function(options, cb) { return __callHost('browsingData.removeCache', [options || {}], cb); },
                            settings: function(cb) { return __callHost('browsingData.settings', [], cb); }
                        },
                        power: {
                            requestKeepAwake: function(level) { return __callHost('power.requestKeepAwake', [String(level || 'system')]); },
                            releaseKeepAwake: function() { return __callHost('power.releaseKeepAwake', []); }
                        },
                        identity: {
                            getRedirectURL: function(path, cb) { return __callHost('identity.getRedirectURL', [path ? String(path) : ''], cb); },
                            getAuthToken: function(details, cb) { return __callHost('identity.getAuthToken', [details || {}], cb); },
                            launchWebAuthFlow: function(details, cb) { return __callHost('identity.launchWebAuthFlow', [details || {}], cb); },
                            getProfileUserInfo: function(details, cb) { return __callHost('identity.getProfileUserInfo', [details || {}], cb); },
                            removeCachedAuthToken: function(details, cb) { return __callHost('identity.removeCachedAuthToken', [details || {}], cb); },
                            clearAllCachedAuthTokens: function(cb) { return __callHost('identity.clearAllCachedAuthTokens', [], cb); },
                            onSignInChanged: __createEvent('identity.onSignInChanged')
                        },
                        desktopCapture: {
                            chooseDesktopMedia: function(sources, targetTab, cb) {
                                var callback = typeof targetTab === 'function' ? targetTab : cb;
                                return __callHost('desktopCapture.chooseDesktopMedia', [sources || [], typeof targetTab === 'object' ? targetTab : {}], callback);
                            },
                            cancelChooseDesktopMedia: function(id) { return __callHost('desktopCapture.cancelChooseDesktopMedia', [Number(id || -1)]); }
                        },
                        debugger: {
                            attach: function(target, requiredVersion, cb) { return __callHost('debugger.attach', [target || {}, String(requiredVersion || '1.3')], cb); },
                            detach: function(target, cb) { return __callHost('debugger.detach', [target || {}], cb); },
                            sendCommand: function(target, method, commandParams, cb) {
                                var callback = typeof commandParams === 'function' ? commandParams : cb;
                                var params = typeof commandParams === 'object' ? commandParams : {};
                                return __callHost('debugger.sendCommand', [target || {}, String(method || ''), params], callback);
                            },
                            getTargets: function(cb) { return __callHost('debugger.getTargets', [], cb); },
                            onEvent: __createEvent('debugger.onEvent'),
                            onDetach: __createEvent('debugger.onDetach')
                        }
                    };
                    function __createChromeSetting(prefix, withResourceIdentifiers) {
                        var obj = {
                            get: function(details, cb) { return __callHost(prefix + '.get', [details || {}], cb); },
                            set: function(details, cb) { return __callHost(prefix + '.set', [details || {}], cb); },
                            clear: function(details, cb) { return __callHost(prefix + '.clear', [details || {}], cb); },
                            onChange: __createEvent(prefix + '.onChange')
                        };
                        if (withResourceIdentifiers) {
                            obj.getResourceIdentifiers = function(cb) { return __callHost(prefix + '.getResourceIdentifiers', [], cb); };
                        }
                        return obj;
                    }
                    global.chrome.proxy = {
                        settings: __createChromeSetting('proxy.settings', false),
                        onProxyError: __createEvent('proxy.onProxyError')
                    };
                    global.chrome.privacy = {
                        network: {
                            networkPredictionEnabled: __createChromeSetting('privacy.network.networkPredictionEnabled', false),
                            webRTCIPHandlingPolicy: __createChromeSetting('privacy.network.webRTCIPHandlingPolicy', false)
                        },
                        services: {
                            alternateErrorPagesEnabled: __createChromeSetting('privacy.services.alternateErrorPagesEnabled', false),
                            autofillEnabled: __createChromeSetting('privacy.services.autofillEnabled', false),
                            autofillAddressEnabled: __createChromeSetting('privacy.services.autofillAddressEnabled', false),
                            autofillCreditCardEnabled: __createChromeSetting('privacy.services.autofillCreditCardEnabled', false),
                            passwordSavingEnabled: __createChromeSetting('privacy.services.passwordSavingEnabled', false),
                            safeBrowsingEnabled: __createChromeSetting('privacy.services.safeBrowsingEnabled', false),
                            safeBrowsingExtendedReportingEnabled: __createChromeSetting('privacy.services.safeBrowsingExtendedReportingEnabled', false),
                            searchSuggestEnabled: __createChromeSetting('privacy.services.searchSuggestEnabled', false),
                            spellingServiceEnabled: __createChromeSetting('privacy.services.spellingServiceEnabled', false),
                            translationServiceEnabled: __createChromeSetting('privacy.services.translationServiceEnabled', false)
                        },
                        websites: {
                            thirdPartyCookiesAllowed: __createChromeSetting('privacy.websites.thirdPartyCookiesAllowed', false),
                            hyperlinkAuditingEnabled: __createChromeSetting('privacy.websites.hyperlinkAuditingEnabled', false),
                            referrersEnabled: __createChromeSetting('privacy.websites.referrersEnabled', false),
                            protectedContentEnabled: __createChromeSetting('privacy.websites.protectedContentEnabled', false),
                            doNotTrackEnabled: __createChromeSetting('privacy.websites.doNotTrackEnabled', false)
                        }
                    };
                    global.chrome.contentSettings = {};
                    ['cookies', 'images', 'javascript', 'location', 'plugins', 'popups', 'notifications', 'fullscreen', 'mouselock', 'microphone', 'camera', 'unsandboxedPlugins', 'automaticDownloads'].forEach(function(ct) {
                        global.chrome.contentSettings[ct] = __createChromeSetting('contentSettings.' + ct, true);
                    });
                    // MV2 compatibility aliases. Chrome exposes browserAction/pageAction for
                    // legacy manifests; internally both map to the action host adapter.
                    global.chrome.browserAction = global.chrome.action;
                    global.chrome.pageAction = global.chrome.action;
                    global.chrome.extension = {
                        inIncognitoContext: false,
                        getURL: global.chrome.runtime.getURL,
                        getManifest: global.chrome.runtime.getManifest,
                        isAllowedIncognitoAccess: function(cb) { return __callHost('extension.isAllowedIncognitoAccess', [], cb); },
                        isAllowedFileSchemeAccess: function(cb) { return __callHost('extension.isAllowedFileSchemeAccess', [], cb); },
                        getBackgroundPage: function(cb) {
                            var p = Promise.resolve(undefined);
                            if (typeof cb === 'function') p.then(cb);
                            return p;
                        }
                    };
                    global.browser = global.chrome;

                    // Web-platform primitives commonly used by MV3 service-worker extensions.
                    function __toUint8(input) {
                        if (!input) return new Uint8Array(0);
                        if (input instanceof Uint8Array) return input;
                        if (input instanceof ArrayBuffer) return new Uint8Array(input);
                        if (ArrayBuffer.isView(input)) return new Uint8Array(input.buffer, input.byteOffset, input.byteLength);
                        return new Uint8Array(0);
                    }

                    if (typeof global.TextEncoder === 'undefined' || typeof __orionNativeUtf8Encode === 'function') {
                        global.TextEncoder = function TextEncoder() {
                            this.encoding = 'utf-8';
                        };
                        global.TextEncoder.prototype.encode = function(input) {
                            var str = input === undefined ? '' : String(input);
                            if (typeof __orionNativeUtf8Encode === 'function') {
                                return __orionNativeUtf8Encode(str);
                            }
                            var bytes = [];
                            for (var i = 0; i < str.length; i++) {
                                var c = str.charCodeAt(i);
                                if (c < 0x80) {
                                    bytes.push(c);
                                } else if (c < 0x800) {
                                    bytes.push(0xC0 | (c >> 6), 0x80 | (c & 0x3F));
                                } else if (c >= 0xD800 && c <= 0xDBFF && i + 1 < str.length) {
                                    var c2 = str.charCodeAt(i + 1);
                                    if (c2 >= 0xDC00 && c2 <= 0xDFFF) {
                                        var cp = 0x10000 + (((c - 0xD800) << 10) | (c2 - 0xDC00));
                                        bytes.push(0xF0 | (cp >> 18), 0x80 | ((cp >> 12) & 0x3F), 0x80 | ((cp >> 6) & 0x3F), 0x80 | (cp & 0x3F));
                                        i++;
                                    } else {
                                        bytes.push(0xEF, 0xBF, 0xBD);
                                    }
                                } else if (c >= 0xD800 && c <= 0xDFFF) {
                                    bytes.push(0xEF, 0xBF, 0xBD);
                                } else {
                                    bytes.push(0xE0 | (c >> 12), 0x80 | ((c >> 6) & 0x3F), 0x80 | (c & 0x3F));
                                }
                            }
                            return new Uint8Array(bytes);
                        };
                        global.TextEncoder.prototype.encodeInto = function(src, dest) {
                            var encoded = this.encode(src);
                            var len = Math.min(encoded.length, dest ? dest.length : 0);
                            if (dest && len > 0) dest.set(encoded.subarray(0, len));
                            return { read: len, written: len };
                        };
                    }

                    function __decodeUtf8Fallback(bytes, fatal, ignoreBOM) {
                        var start = (!ignoreBOM && bytes.length >= 3 && bytes[0] === 0xEF && bytes[1] === 0xBB && bytes[2] === 0xBF) ? 3 : 0;
                        var out = [];
                        var i = start;
                        var len = bytes.length;
                        while (i < len) {
                            var b0 = bytes[i];
                            if (b0 < 0x80) {
                                out.push(b0);
                                i += 1;
                            } else if ((b0 & 0xE0) === 0xC0) {
                                if (i + 1 >= len || (bytes[i + 1] & 0xC0) !== 0x80 || b0 < 0xC2) {
                                    if (fatal) throw new TypeError('The encoded data was not valid.');
                                    out.push(0xFFFD); i += 1; continue;
                                }
                                out.push(((b0 & 0x1F) << 6) | (bytes[i + 1] & 0x3F));
                                i += 2;
                            } else if ((b0 & 0xF0) === 0xE0) {
                                if (i + 2 >= len || (bytes[i + 1] & 0xC0) !== 0x80 || (bytes[i + 2] & 0xC0) !== 0x80) {
                                    if (fatal) throw new TypeError('The encoded data was not valid.');
                                    out.push(0xFFFD); i += 1; continue;
                                }
                                var cp3 = ((b0 & 0x0F) << 12) | ((bytes[i + 1] & 0x3F) << 6) | (bytes[i + 2] & 0x3F);
                                if (cp3 < 0x800 || (cp3 >= 0xD800 && cp3 <= 0xDFFF)) {
                                    if (fatal) throw new TypeError('The encoded data was not valid.');
                                    out.push(0xFFFD); i += 1; continue;
                                }
                                out.push(cp3);
                                i += 3;
                            } else if ((b0 & 0xF8) === 0xF0) {
                                if (i + 3 >= len || (bytes[i + 1] & 0xC0) !== 0x80 || (bytes[i + 2] & 0xC0) !== 0x80 || (bytes[i + 3] & 0xC0) !== 0x80) {
                                    if (fatal) throw new TypeError('The encoded data was not valid.');
                                    out.push(0xFFFD); i += 1; continue;
                                }
                                var cp4 = ((b0 & 0x07) << 18) | ((bytes[i + 1] & 0x3F) << 12) | ((bytes[i + 2] & 0x3F) << 6) | (bytes[i + 3] & 0x3F);
                                if (cp4 < 0x10000 || cp4 > 0x10FFFF) {
                                    if (fatal) throw new TypeError('The encoded data was not valid.');
                                    out.push(0xFFFD); i += 1; continue;
                                }
                                cp4 -= 0x10000;
                                out.push(0xD800 + (cp4 >> 10), 0xDC00 + (cp4 & 0x3FF));
                                i += 4;
                            } else {
                                if (fatal) throw new TypeError('The encoded data was not valid.');
                                out.push(0xFFFD);
                                i += 1;
                            }
                            if (out.length >= 16384) {
                                // flushed later cleanly by chunking loop
                            }
                        }
                        var parts = [];
                        for (var k = 0; k < out.length; k += 8192) {
                            parts.push(String.fromCharCode.apply(null, out.slice(k, Math.min(k + 8192, out.length))));
                        }
                        return parts.join('');
                    }

                    if (typeof global.TextDecoder === 'undefined' || typeof __orionNativeUtf8Decode === 'function') {
                        global.TextDecoder = function TextDecoder(label, options) {
                            var enc = String(label || 'utf-8').trim().toLowerCase();
                            if (enc === 'utf8' || enc === 'unicode-1-1-utf-8') enc = 'utf-8';
                            if (enc === 'latin1' || enc === 'iso-8859-1' || enc === 'ascii' || enc === 'us-ascii') enc = 'windows-1252';
                            this.encoding = enc;
                            this.fatal = !!(options && options.fatal);
                            this.ignoreBOM = !!(options && options.ignoreBOM);
                            this._pending = null;
                            this._bomSeen = false;
                        };
                        global.TextDecoder.prototype.decode = function(input, options) {
                            var stream = !!(options && options.stream);
                            var chunk = __toUint8(input);
                            if (this._pending && this._pending.length > 0) {
                                var combined = new Uint8Array(this._pending.length + chunk.length);
                                combined.set(this._pending, 0);
                                combined.set(chunk, this._pending.length);
                                chunk = combined;
                                this._pending = null;
                            }
                            if (chunk.length === 0) return '';

                            if (this.encoding === 'windows-1252') {
                                var lp = [];
                                for (var i = 0; i < chunk.length; i += 8192) {
                                    lp.push(String.fromCharCode.apply(null, chunk.subarray(i, Math.min(i + 8192, chunk.length))));
                                }
                                return lp.join('');
                            }
                            if (this.encoding === 'utf-16le' || this.encoding === 'utf-16') {
                                if (stream && (chunk.length % 2) === 1) {
                                    this._pending = chunk.slice(chunk.length - 1);
                                    chunk = chunk.subarray(0, chunk.length - 1);
                                }
                                var codes = [];
                                for (var u = 0; u + 1 < chunk.length; u += 2) {
                                    codes.push(chunk[u] | (chunk[u + 1] << 8));
                                }
                                return String.fromCharCode.apply(null, codes);
                            }

                            if (stream && chunk.length > 0) {
                                // Hold back incomplete trailing multi-byte UTF-8 sequence when streaming.
                                var hold = 0;
                                var tailStart = Math.max(0, chunk.length - 3);
                                for (var p = chunk.length - 1; p >= tailStart; p--) {
                                    var b = chunk[p];
                                    if (b < 0x80) break;
                                    if ((b & 0xC0) === 0xC0) {
                                        var need = (b & 0xE0) === 0xC0 ? 2 : ((b & 0xF0) === 0xE0 ? 3 : ((b & 0xF8) === 0xF0 ? 4 : 1));
                                        var avail = chunk.length - p;
                                        if (avail < need) hold = avail;
                                        break;
                                    }
                                }
                                if (hold > 0) {
                                    this._pending = chunk.slice(chunk.length - hold);
                                    chunk = chunk.subarray(0, chunk.length - hold);
                                }
                            }
                            if (chunk.length === 0) return '';
                            var effectiveIgnoreBom = this.ignoreBOM || this._bomSeen;
                            if (!effectiveIgnoreBom && chunk.length >= 3 && chunk[0] === 0xEF && chunk[1] === 0xBB && chunk[2] === 0xBF) {
                                this._bomSeen = true;
                            } else if (chunk.length >= 3) {
                                this._bomSeen = true;
                            }
                            if (typeof __orionNativeUtf8Decode === 'function') {
                                return __orionNativeUtf8Decode(chunk, this.fatal, effectiveIgnoreBom);
                            }
                            return __decodeUtf8Fallback(chunk, this.fatal, effectiveIgnoreBom);
                        };
                    }

                    if (typeof global.performance === 'undefined') {
                        var __perfStart = Date.now();
                        global.performance = {
                            timeOrigin: __perfStart,
                            now: function() { return Date.now() - __perfStart; }
                        };
                    }

                    // FIPS 180-4 SHA-1 / SHA-256 / SHA-384 / SHA-512 + HMAC + WebCrypto SubtleCrypto
                    function __rotr32(n, bits) { return (n >>> bits) | (n << (32 - bits)); }
                    function __rotl32(n, bits) { return (n << bits) | (n >>> (32 - bits)); }
                    function __sha1Bytes(data) {
                        var len = data.length;
                        var bitLenHi = Math.floor((len * 8) / 0x100000000);
                        var bitLenLo = (len * 8) >>> 0;
                        var padLen = ((len + 9 + 63) & ~63);
                        var buf = new Uint8Array(padLen);
                        buf.set(data, 0);
                        buf[len] = 0x80;
                        var view = new DataView(buf.buffer);
                        view.setUint32(padLen - 8, bitLenHi, false);
                        view.setUint32(padLen - 4, bitLenLo, false);
                        var h0 = 0x67452301 | 0, h1 = 0xEFCDAB89 | 0, h2 = 0x98BADCFE | 0, h3 = 0x10325476 | 0, h4 = 0xC3D2E1F0 | 0;
                        var w = new Int32Array(80);
                        for (var off = 0; off < padLen; off += 64) {
                            for (var i = 0; i < 16; i++) w[i] = view.getInt32(off + i * 4, false);
                            for (var j = 16; j < 80; j++) w[j] = __rotl32(w[j - 3] ^ w[j - 8] ^ w[j - 14] ^ w[j - 16], 1);
                            var a = h0, b = h1, c = h2, d = h3, e = h4;
                            for (var t = 0; t < 80; t++) {
                                var f, k;
                                if (t < 20) { f = (b & c) | ((~b) & d); k = 0x5A827999 | 0; }
                                else if (t < 40) { f = b ^ c ^ d; k = 0x6ED9EBA1 | 0; }
                                else if (t < 60) { f = (b & c) | (b & d) | (c & d); k = 0x8F1BBCDC | 0; }
                                else { f = b ^ c ^ d; k = 0xCA62C1D6 | 0; }
                                var temp = (__rotl32(a, 5) + f + e + k + w[t]) | 0;
                                e = d; d = c; c = __rotl32(b, 30); b = a; a = temp;
                            }
                            h0 = (h0 + a) | 0; h1 = (h1 + b) | 0; h2 = (h2 + c) | 0; h3 = (h3 + d) | 0; h4 = (h4 + e) | 0;
                        }
                        var out = new ArrayBuffer(20);
                        var ov = new DataView(out);
                        ov.setUint32(0, h0, false); ov.setUint32(4, h1, false); ov.setUint32(8, h2, false);
                        ov.setUint32(12, h3, false); ov.setUint32(16, h4, false);
                        return new Uint8Array(out);
                    }
                    var __sha256K = new Uint32Array([
                        0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
                        0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
                        0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
                        0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
                        0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
                        0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
                        0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
                        0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
                    ]);
                    function __sha256Bytes(data) {
                        var len = data.length;
                        var bitLenHi = Math.floor((len * 8) / 0x100000000);
                        var bitLenLo = (len * 8) >>> 0;
                        var padLen = ((len + 9 + 63) & ~63);
                        var buf = new Uint8Array(padLen);
                        buf.set(data, 0);
                        buf[len] = 0x80;
                        var view = new DataView(buf.buffer);
                        view.setUint32(padLen - 8, bitLenHi, false);
                        view.setUint32(padLen - 4, bitLenLo, false);
                        var H = new Uint32Array([0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19]);
                        var w = new Uint32Array(64);
                        for (var off = 0; off < padLen; off += 64) {
                            for (var i = 0; i < 16; i++) w[i] = view.getUint32(off + i * 4, false);
                            for (var j = 16; j < 64; j++) {
                                var s0 = __rotr32(w[j - 15], 7) ^ __rotr32(w[j - 15], 18) ^ (w[j - 15] >>> 3);
                                var s1 = __rotr32(w[j - 2], 17) ^ __rotr32(w[j - 2], 19) ^ (w[j - 2] >>> 10);
                                w[j] = (w[j - 16] + s0 + w[j - 7] + s1) >>> 0;
                            }
                            var a = H[0], b = H[1], c = H[2], d = H[3], e = H[4], f = H[5], g = H[6], h = H[7];
                            for (var t = 0; t < 64; t++) {
                                var S1 = __rotr32(e, 6) ^ __rotr32(e, 11) ^ __rotr32(e, 25);
                                var ch = (e & f) ^ ((~e) & g);
                                var temp1 = (h + S1 + ch + __sha256K[t] + w[t]) >>> 0;
                                var S0 = __rotr32(a, 2) ^ __rotr32(a, 13) ^ __rotr32(a, 22);
                                var maj = (a & b) ^ (a & c) ^ (b & c);
                                var temp2 = (S0 + maj) >>> 0;
                                h = g; g = f; f = e; e = (d + temp1) >>> 0;
                                d = c; c = b; b = a; a = (temp1 + temp2) >>> 0;
                            }
                            H[0] = (H[0] + a) >>> 0; H[1] = (H[1] + b) >>> 0; H[2] = (H[2] + c) >>> 0; H[3] = (H[3] + d) >>> 0;
                            H[4] = (H[4] + e) >>> 0; H[5] = (H[5] + f) >>> 0; H[6] = (H[6] + g) >>> 0; H[7] = (H[7] + h) >>> 0;
                        }
                        var out = new ArrayBuffer(32);
                        var ov = new DataView(out);
                        for (var x = 0; x < 8; x++) ov.setUint32(x * 4, H[x], false);
                        return new Uint8Array(out);
                    }
                    // 64-bit BigInt SHA-512 / SHA-384 (native BigInt supported by V8 14.9)
                    var __sha512K = null;
                    function __getSha512K() {
                        if (__sha512K) return __sha512K;
                        var hex = [
                            '428a2f98d728ae22','7137449123ef65cd','b5c0fbcfec4d3b2f','e9b5dba58189dbbc',
                            '3956c25bf348b538','59f111f1b605d019','923f82a4af194f9b','ab1c5ed5da6d8118',
                            'd807aa98a3030242','12835b0145706fbe','243185be4ee4b28c','550c7dc3d5ffb4e2',
                            '72be5d74f27b896f','80deb1fe3b1696b1','9bdc06a725c71235','c19bf174cf692694',
                            'e49b69c19ef14ad2','efbe4786384f25e3','0fc19dc68b8cd5b5','240ca1cc77ac9c65',
                            '2de92c6f592b0275','4a7484aa6ea6e483','5cb0a9dcbd41fbd4','76f988da831153b5',
                            '983e5152ee66dfab','a831c66d2db43210','b00327c898fb213f','bf597fc7beef0ee4',
                            'c6e00bf33da88fc2','d5a79147930aa725','06ca6351e003826f','142929670a0e6e70',
                            '27b70a8546d22ffc','2e1b21385c26c926','4d2c6dfc5ac42aed','53380d139d95b3df',
                            '650a73548baf63de','766a0abb3c77b2a8','81c2c92e47edaee6','92722c851482353b',
                            'a2bfe8a14cf10364','a81a664bbc423001','c24b8b70d0f89791','c76c51a30654be30',
                            'd192e819d6ef5218','d69906245565a910','f40e35855771202a','106aa07032bbd1b8',
                            '19a4c116b8d2d0c8','1e376c085141ab53','2748774cdf8eeb99','34b0bcb5e19b48a8',
                            '391c0cb3c5c95a63','4ed8aa4ae3418acb','5b9cca4f7763e373','682e6ff3d6b2b8a3',
                            '748f82ee5defb2fc','78a5636f43172f60','84c87814a1f0ab72','8cc702081a6439ec',
                            '90befffa23631e28','a4506cebde82bde9','bef9a3f7b2c67915','c67178f2e372532b',
                            'ca273eceea26619c','d186b8c721c0c207','eada7dd6cde0eb1e','f57d4f7fee6ed178',
                            '06f067aa72176fba','0a637dc5a2c898a6','113f9804bef90dae','1b710b35131c471b',
                            '28db77f523047d84','32caab7b40c72493','3c9ebe0a15c9bebc','431d67c49c100d4c',
                            '4cc5d4becb3e42b6','597f299cfc657e2a','5fcb6fab3ad6faec','6c44198c4a475817'
                        ];
                        __sha512K = hex.map(function(h) { return BigInt('0x' + h); });
                        return __sha512K;
                    }
                    function __rotr64(x, n) {
                        var mask = BigInt('0xffffffffffffffff');
                        var bn = BigInt(n);
                        return ((x >> bn) | (x << (BigInt(64) - bn))) & mask;
                    }
                    function __sha512Bytes(data, is384) {
                        var mask = BigInt('0xffffffffffffffff');
                        var K = __getSha512K();
                        var len = data.length;
                        var padLen = ((len + 17 + 127) & ~127);
                        var buf = new Uint8Array(padLen);
                        buf.set(data, 0);
                        buf[len] = 0x80;
                        var view = new DataView(buf.buffer);
                        view.setUint32(padLen - 8, Math.floor((len * 8) / 0x100000000), false);
                        view.setUint32(padLen - 4, (len * 8) >>> 0, false);
                        var H = is384
                            ? ['cbbb9d5dc1059ed8','629a292a367cd507','9159015a3070dd17','152fecd8f70e5939','67332667ffc00b31','8eb44a8768581511','db0c2e0d64f98fa7','47b5481dbefa4fa4'].map(function(h){ return BigInt('0x'+h); })
                            : ['6a09e667f3bcc908','bb67ae8584caa73b','3c6ef372fe94f82b','a54ff53a5f1d36f1','510e527fade682d1','9b05688c2b3e6c1f','1f83d9abfb41bd6b','5be0cd19137e2179'].map(function(h){ return BigInt('0x'+h); });
                        var w = new Array(80);
                        for (var off = 0; off < padLen; off += 128) {
                            for (var i = 0; i < 16; i++) {
                                var hi = BigInt(view.getUint32(off + i * 8, false));
                                var lo = BigInt(view.getUint32(off + i * 8 + 4, false));
                                w[i] = (hi << BigInt(32)) | lo;
                            }
                            for (var j = 16; j < 80; j++) {
                                var x1 = w[j - 15], x2 = w[j - 2];
                                var s0 = __rotr64(x1, 1) ^ __rotr64(x1, 8) ^ (x1 >> BigInt(7));
                                var s1 = __rotr64(x2, 19) ^ __rotr64(x2, 61) ^ (x2 >> BigInt(6));
                                w[j] = (w[j - 16] + s0 + w[j - 7] + s1) & mask;
                            }
                            var a=H[0],b=H[1],c=H[2],d=H[3],e=H[4],f=H[5],g=H[6],h=H[7];
                            for (var t = 0; t < 80; t++) {
                                var S1 = __rotr64(e, 14) ^ __rotr64(e, 18) ^ __rotr64(e, 41);
                                var ch = (e & f) ^ ((~e) & g);
                                var temp1 = (h + S1 + ch + K[t] + w[t]) & mask;
                                var S0 = __rotr64(a, 28) ^ __rotr64(a, 34) ^ __rotr64(a, 39);
                                var maj = (a & b) ^ (a & c) ^ (b & c);
                                var temp2 = (S0 + maj) & mask;
                                h=g; g=f; f=e; e=(d+temp1)&mask; d=c; c=b; b=a; a=(temp1+temp2)&mask;
                            }
                            H[0]=(H[0]+a)&mask; H[1]=(H[1]+b)&mask; H[2]=(H[2]+c)&mask; H[3]=(H[3]+d)&mask;
                            H[4]=(H[4]+e)&mask; H[5]=(H[5]+f)&mask; H[6]=(H[6]+g)&mask; H[7]=(H[7]+h)&mask;
                        }
                        var outWords = is384 ? 6 : 8;
                        var out = new ArrayBuffer(outWords * 8);
                        var ov = new DataView(out);
                        var loMask = BigInt('0xffffffff');
                        for (var x = 0; x < outWords; x++) {
                            ov.setUint32(x * 8, Number((H[x] >> BigInt(32)) & loMask), false);
                            ov.setUint32(x * 8 + 4, Number(H[x] & loMask), false);
                        }
                        return new Uint8Array(out);
                    }
                    function __hashByName(algName, bytes) {
                        var name = String((typeof algName === 'string' ? algName : (algName && algName.name)) || '').toUpperCase();
                        if (name === 'SHA-256') return __sha256Bytes(bytes);
                        if (name === 'SHA-1') return __sha1Bytes(bytes);
                        if (name === 'SHA-384') return __sha512Bytes(bytes, true);
                        if (name === 'SHA-512') return __sha512Bytes(bytes, false);
                        throw new DOMException('Unrecognized digest algorithm: ' + name, 'NotSupportedError');
                    }
                    function __hmacBytes(hashAlg, keyBytes, msgBytes) {
                        var hName = String((typeof hashAlg === 'string' ? hashAlg : (hashAlg && hashAlg.name)) || 'SHA-256').toUpperCase();
                        var blockSize = (hName === 'SHA-384' || hName === 'SHA-512') ? 128 : 64;
                        var k = keyBytes;
                        if (k.length > blockSize) k = __hashByName(hName, k);
                        var ipad = new Uint8Array(blockSize);
                        var opad = new Uint8Array(blockSize);
                        for (var i = 0; i < blockSize; i++) {
                            var kb = i < k.length ? k[i] : 0;
                            ipad[i] = kb ^ 0x36;
                            opad[i] = kb ^ 0x5c;
                        }
                        var inner = new Uint8Array(blockSize + msgBytes.length);
                        inner.set(ipad, 0);
                        inner.set(msgBytes, blockSize);
                        var innerHash = __hashByName(hName, inner);
                        var outer = new Uint8Array(blockSize + innerHash.length);
                        outer.set(opad, 0);
                        outer.set(innerHash, blockSize);
                        return __hashByName(hName, outer);
                    }

                    if (typeof global.crypto === 'undefined') {
                        global.crypto = {};
                    }
                    if (typeof global.crypto.getRandomValues !== 'function') {
                        global.crypto.getRandomValues = function(typedArray) {
                            if (!typedArray || !ArrayBuffer.isView(typedArray)) {
                                throw new TypeError("Failed to execute 'getRandomValues' on 'Crypto': parameter 1 is not of type 'ArrayBufferView'.");
                            }
                            var bytes = new Uint8Array(typedArray.buffer, typedArray.byteOffset, typedArray.byteLength);
                            for (var i = 0; i < bytes.length; i++) {
                                bytes[i] = Math.floor(Math.random() * 256);
                            }
                            return typedArray;
                        };
                    }
                    if (typeof global.crypto.randomUUID !== 'function') {
                        global.crypto.randomUUID = function() {
                            var b = new Uint8Array(16);
                            global.crypto.getRandomValues(b);
                            b[6] = (b[6] & 0x0f) | 0x40;
                            b[8] = (b[8] & 0x3f) | 0x80;
                            var hex = '';
                            for (var i = 0; i < 16; i++) {
                                if (i === 4 || i === 6 || i === 8 || i === 10) hex += '-';
                                hex += ('0' + b[i].toString(16)).slice(-2);
                            }
                            return hex;
                        };
                    }
                    if (typeof global.crypto.subtle === 'undefined') {
                        global.crypto.subtle = {
                            digest: function(algorithm, data) {
                                return new Promise(function(resolve, reject) {
                                    try {
                                        var bytes = __toUint8(data);
                                        resolve(__hashByName(algorithm, bytes).buffer);
                                    } catch (e) {
                                        reject(e);
                                    }
                                });
                            },
                            importKey: function(format, keyData, algorithm, extractable, keyUsages) {
                                return new Promise(function(resolve, reject) {
                                    try {
                                        var raw = (format === 'raw') ? __toUint8(keyData) : new Uint8Array(0);
                                        resolve({
                                            type: 'secret',
                                            extractable: !!extractable,
                                            algorithm: typeof algorithm === 'string' ? { name: algorithm } : Object.assign({}, algorithm),
                                            usages: Array.isArray(keyUsages) ? keyUsages.slice() : [],
                                            _raw: raw
                                        });
                                    } catch (e) { reject(e); }
                                });
                            },
                            sign: function(algorithm, key, data) {
                                return new Promise(function(resolve, reject) {
                                    try {
                                        var algName = String((typeof algorithm === 'string' ? algorithm : (algorithm && algorithm.name)) || '').toUpperCase();
                                        if (algName !== 'HMAC' && !(key && key.algorithm && String(key.algorithm.name).toUpperCase() === 'HMAC')) {
                                            throw new DOMException('Unsupported sign algorithm: ' + algName, 'NotSupportedError');
                                        }
                                        var hashAlg = (key && key.algorithm && key.algorithm.hash) || 'SHA-256';
                                        resolve(__hmacBytes(hashAlg, (key && key._raw) || new Uint8Array(0), __toUint8(data)).buffer);
                                    } catch (e) { reject(e); }
                                });
                            },
                            verify: function(algorithm, key, signature, data) {
                                return global.crypto.subtle.sign(algorithm, key, data).then(function(expectedBuf) {
                                    var expected = new Uint8Array(expectedBuf);
                                    var actual = __toUint8(signature);
                                    if (expected.length !== actual.length) return false;
                                    var diff = 0;
                                    for (var i = 0; i < expected.length; i++) diff |= (expected[i] ^ actual[i]);
                                    return diff === 0;
                                });
                            }
                        };
                    }

                    if (typeof global.structuredClone === 'undefined') {
                        global.structuredClone = function(val) {
                            if (val === undefined || val === null || typeof val !== 'object') return val;
                            if (val instanceof Date) return new Date(val.getTime());
                            if (val instanceof RegExp) return new RegExp(val.source, val.flags);
                            if (val instanceof ArrayBuffer) return val.slice(0);
                            if (ArrayBuffer.isView(val)) return new val.constructor(val.buffer.slice(val.byteOffset, val.byteOffset + val.byteLength));
                            return JSON.parse(JSON.stringify(val));
                        };
                    }
                    if (typeof global.AbortController === 'undefined') {
                        global.AbortSignal = function AbortSignal() {
                            this.aborted = false;
                            this.reason = undefined;
                            this._listeners = [];
                        };
                        global.AbortSignal.prototype.addEventListener = function(t, fn) {
                            if (t === 'abort' && typeof fn === 'function') this._listeners.push(fn);
                        };
                        global.AbortSignal.prototype.removeEventListener = function(t, fn) {
                            if (t === 'abort') this._listeners = this._listeners.filter(function(x) { return x !== fn; });
                        };
                        global.AbortController = function AbortController() {
                            this.signal = new global.AbortSignal();
                        };
                        global.AbortController.prototype.abort = function(reason) {
                            if (this.signal.aborted) return;
                            this.signal.aborted = true;
                            this.signal.reason = reason || new Error('AbortError');
                            this.signal._listeners.slice().forEach(function(fn) { try { fn({ type: 'abort' }); } catch (_) {} });
                        };
                        global.AbortSignal.abort = function(reason) {
                            var s = new global.AbortSignal();
                            s.aborted = true;
                            s.reason = reason || new Error('AbortError');
                            return s;
                        };
                        global.AbortSignal.timeout = function(ms) {
                            var ctrl = new global.AbortController();
                            global.setTimeout(function() {
                                ctrl.abort(new global.DOMException('The operation timed out.', 'TimeoutError'));
                            }, Math.max(0, Number(ms) || 0));
                            return ctrl.signal;
                        };
                        global.AbortSignal.any = function(signals) {
                            var ctrl = new global.AbortController();
                            (signals || []).forEach(function(sig) {
                                if (!sig) return;
                                if (sig.aborted) ctrl.abort(sig.reason);
                                else sig.addEventListener('abort', function() { ctrl.abort(sig.reason); });
                            });
                            return ctrl.signal;
                        };
                    }
                    if (typeof global.URLSearchParams === 'undefined') {
                        global.URLSearchParams = function URLSearchParams(init) {
                            this._entries = [];
                            if (typeof init === 'string') {
                                var q = init.replace(/^\?/, '');
                                if (q) {
                                    q.split('&').forEach(function(pair) {
                                        if (!pair) return;
                                        var eq = pair.indexOf('=');
                                        var k = eq >= 0 ? decodeURIComponent(pair.slice(0, eq).replace(/\+/g, ' ')) : decodeURIComponent(pair.replace(/\+/g, ' '));
                                        var v = eq >= 0 ? decodeURIComponent(pair.slice(eq + 1).replace(/\+/g, ' ')) : '';
                                        this._entries.push([k, v]);
                                    }, this);
                                }
                            } else if (init && typeof init === 'object') {
                                for (var k in init) if (Object.prototype.hasOwnProperty.call(init, k)) this._entries.push([k, String(init[k])]);
                            }
                        };
                        global.URLSearchParams.prototype.get = function(k) {
                            for (var i = 0; i < this._entries.length; i++) if (this._entries[i][0] === k) return this._entries[i][1];
                            return null;
                        };
                        global.URLSearchParams.prototype.has = function(k) { return this.get(k) !== null; };
                        global.URLSearchParams.prototype.set = function(k, v) {
                            this._entries = this._entries.filter(function(e) { return e[0] !== k; });
                            this._entries.push([String(k), String(v)]);
                        };
                        global.URLSearchParams.prototype.append = function(k, v) { this._entries.push([String(k), String(v)]); };
                        global.URLSearchParams.prototype.delete = function(k) { this._entries = this._entries.filter(function(e) { return e[0] !== k; }); };
                        global.URLSearchParams.prototype.forEach = function(fn) { this._entries.forEach(function(e) { fn(e[1], e[0], this); }, this); };
                        global.URLSearchParams.prototype.toString = function() {
                            return this._entries.map(function(e) { return encodeURIComponent(e[0]) + '=' + encodeURIComponent(e[1]); }).join('&');
                        };
                    }
                    if (typeof global.URL === 'undefined') {
                        global.URL = function URL(url, base) {
                            var raw = String(url || '');
                            if (base && !/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//.test(raw)) {
                                var b = new global.URL(String(base));
                                raw = raw.charAt(0) === '/' ? (b.origin + raw) : (b.origin + b.pathname.replace(/[^\/]*$/, '') + raw);
                            }
                            var m = /^([a-zA-Z][a-zA-Z0-9+.-]*:)\/\/([^\/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/.exec(raw);
                            if (!m) throw new TypeError('Invalid URL: ' + raw);
                            this.protocol = m[1].toLowerCase();
                            this.host = m[2] || '';
                            var hp = this.host.split(':');
                            this.hostname = hp[0].toLowerCase();
                            this.port = hp[1] || '';
                            this.origin = this.protocol + '//' + this.host;
                            this.pathname = m[3] || '/';
                            this.search = m[4] || '';
                            this.hash = m[5] || '';
                            this.searchParams = new global.URLSearchParams(this.search);
                            this.href = this.origin + this.pathname + this.search + this.hash;
                        };
                        global.URL.prototype.toString = function() { return this.href; };
                    }

                    // ServiceWorkerGlobalScope & Fetch API primitives required by MV3 adblockers
                    var __swScriptPath = 'background.js';
                    try {
                        var __parsedManifest = JSON.parse(__manifestJson);
                        if (__parsedManifest && __parsedManifest.background && __parsedManifest.background.service_worker) {
                            __swScriptPath = String(__parsedManifest.background.service_worker).replace(/^\/+/, '') || 'background.js';
                        }
                    } catch (_) {}

                    if (typeof global.Event === 'undefined') {
                        global.Event = function Event(type, opts) {
                            this.type = String(type || '');
                            this.bubbles = !!(opts && opts.bubbles);
                            this.cancelable = !!(opts && opts.cancelable);
                            this.defaultPrevented = false;
                            this.timeStamp = Date.now();
                        };
                        global.Event.prototype.preventDefault = function() { if (this.cancelable) this.defaultPrevented = true; };
                        global.Event.prototype.stopPropagation = function() {};
                        global.Event.prototype.stopImmediatePropagation = function() {};
                    }
                    if (typeof global.CustomEvent === 'undefined') {
                        global.CustomEvent = function CustomEvent(type, opts) {
                            global.Event.call(this, type, opts);
                            this.detail = opts && opts.detail !== undefined ? opts.detail : null;
                        };
                        global.CustomEvent.prototype = Object.create(global.Event.prototype);
                        global.CustomEvent.prototype.constructor = global.CustomEvent;
                    }
                    if (typeof global.EventTarget === 'undefined') {
                        global.EventTarget = function EventTarget() {
                            this.__listeners = {};
                        };
                        global.EventTarget.prototype.addEventListener = function(type, fn) {
                            if (typeof fn !== 'function') return;
                            this.__listeners = this.__listeners || {};
                            var list = this.__listeners[type] || (this.__listeners[type] = []);
                            if (list.indexOf(fn) === -1) list.push(fn);
                        };
                        global.EventTarget.prototype.removeEventListener = function(type, fn) {
                            if (!this.__listeners || !this.__listeners[type]) return;
                            var idx = this.__listeners[type].indexOf(fn);
                            if (idx !== -1) this.__listeners[type].splice(idx, 1);
                        };
                        global.EventTarget.prototype.dispatchEvent = function(evt) {
                            if (!evt || !this.__listeners || !this.__listeners[evt.type]) return true;
                            var list = this.__listeners[evt.type].slice();
                            for (var i = 0; i < list.length; i++) {
                                try { list[i].call(this, evt); } catch (_) {}
                            }
                            return !evt.defaultPrevented;
                        };
                    }
                    if (typeof global.DOMException === 'undefined') {
                        global.DOMException = function DOMException(message, name) {
                            this.message = message !== undefined ? String(message) : '';
                            this.name = name !== undefined ? String(name) : 'Error';
                        };
                        global.DOMException.prototype = Object.create(Error.prototype);
                        global.DOMException.prototype.constructor = global.DOMException;
                    }

                    if (typeof global.location === 'undefined') {
                        var __workerHref = 'chrome-extension://' + extId + '/' + __swScriptPath;
                        global.location = {
                            protocol: 'chrome-extension:',
                            host: extId,
                            hostname: extId,
                            port: '',
                            origin: 'chrome-extension://' + extId,
                            pathname: '/' + __swScriptPath,
                            search: '',
                            hash: '',
                            href: __workerHref,
                            toString: function() { return __workerHref; }
                        };
                    }
                    if (typeof global.navigator === 'undefined') {
                        global.navigator = {
                            userAgent: 'Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36',
                            language: 'en-US',
                            languages: ['en-US', 'en'],
                            onLine: true,
                            platform: 'Linux armv8l',
                            hardwareConcurrency: 4,
                            maxTouchPoints: 5,
                            vendor: 'Google Inc.',
                            userAgentData: {
                                brands: [{ brand: 'Chromium', version: '134' }, { brand: 'Google Chrome', version: '134' }],
                                mobile: true,
                                platform: 'Android'
                            }
                        };
                    }
                    if (typeof global.skipWaiting === 'undefined') {
                        global.skipWaiting = function() { return Promise.resolve(); };
                    }
                    if (typeof global.registration === 'undefined') {
                        var __scope = 'chrome-extension://' + extId + '/';
                        global.registration = {
                            scope: __scope,
                            installing: null,
                            waiting: null,
                            active: { state: 'activated', scriptURL: global.location.href },
                            update: function() { return Promise.resolve(); },
                            unregister: function() { return Promise.resolve(true); },
                            addEventListener: function() {},
                            removeEventListener: function() {}
                        };
                    }
                    if (typeof global.clients === 'undefined') {
                        global.clients = {
                            matchAll: function() { return Promise.resolve([]); },
                            get: function() { return Promise.resolve(undefined); },
                            claim: function() { return Promise.resolve(); },
                            openWindow: function(url) { return global.chrome.tabs.create({ url: String(url || '') }); }
                        };
                    }
                    if (typeof global.dispatchEvent === 'undefined') {
                        global.dispatchEvent = function(evt) {
                            if (!evt || !evt.type) return true;
                            var list = (__workerListeners[evt.type] || []).slice();
                            for (var i = 0; i < list.length; i++) {
                                try { list[i](evt); } catch (e) { console.error(e); }
                            }
                            return !evt.defaultPrevented;
                        };
                    }

                    if (typeof global.Headers === 'undefined') {
                        global.Headers = function Headers(init) {
                            this._map = {};
                            if (init instanceof global.Headers) {
                                var selfH = this;
                                init.forEach(function(v, k) { selfH.append(k, v); });
                            } else if (Array.isArray(init)) {
                                for (var i = 0; i < init.length; i++) {
                                    if (init[i] && init[i].length >= 2) this.append(init[i][0], init[i][1]);
                                }
                            } else if (init && typeof init === 'object') {
                                for (var k in init) {
                                    if (Object.prototype.hasOwnProperty.call(init, k)) this.set(k, init[k]);
                                }
                            }
                        };
                        global.Headers.prototype.get = function(name) {
                            var key = String(name).toLowerCase();
                            return Object.prototype.hasOwnProperty.call(this._map, key) ? this._map[key] : null;
                        };
                        global.Headers.prototype.has = function(name) {
                            return Object.prototype.hasOwnProperty.call(this._map, String(name).toLowerCase());
                        };
                        global.Headers.prototype.set = function(name, value) {
                            this._map[String(name).toLowerCase()] = String(value);
                        };
                        global.Headers.prototype.append = function(name, value) {
                            var key = String(name).toLowerCase();
                            this._map[key] = Object.prototype.hasOwnProperty.call(this._map, key) ? (this._map[key] + ', ' + String(value)) : String(value);
                        };
                        global.Headers.prototype.delete = function(name) {
                            delete this._map[String(name).toLowerCase()];
                        };
                        global.Headers.prototype.forEach = function(fn, thisArg) {
                            for (var k in this._map) {
                                if (Object.prototype.hasOwnProperty.call(this._map, k)) fn.call(thisArg, this._map[k], k, this);
                            }
                        };
                        global.Headers.prototype.entries = function() {
                            var arr = [];
                            for (var k in this._map) if (Object.prototype.hasOwnProperty.call(this._map, k)) arr.push([k, this._map[k]]);
                            return arr[Symbol.iterator]();
                        };
                        global.Headers.prototype.keys = function() {
                            return Object.keys(this._map)[Symbol.iterator]();
                        };
                        global.Headers.prototype.values = function() {
                            var arr = [];
                            for (var k in this._map) if (Object.prototype.hasOwnProperty.call(this._map, k)) arr.push(this._map[k]);
                            return arr[Symbol.iterator]();
                        };
                        global.Headers.prototype.getSetCookie = function() {
                            if (Array.isArray(this._setCookies)) return this._setCookies.slice();
                            var v = this.get('set-cookie');
                            return v ? [v] : [];
                        };
                        if (typeof Symbol !== 'undefined' && Symbol.iterator) {
                            global.Headers.prototype[Symbol.iterator] = global.Headers.prototype.entries;
                        }
                    }

                    // Web Streams API (ReadableStream, WritableStream, TransformStream) + Compression
                    if (typeof global.ByteLengthQueuingStrategy === 'undefined') {
                        global.ByteLengthQueuingStrategy = function ByteLengthQueuingStrategy(init) {
                            this.highWaterMark = init && init.highWaterMark !== undefined ? Number(init.highWaterMark) : 0;
                            this.size = function(chunk) { return chunk && chunk.byteLength !== undefined ? chunk.byteLength : 1; };
                        };
                    }
                    if (typeof global.CountQueuingStrategy === 'undefined') {
                        global.CountQueuingStrategy = function CountQueuingStrategy(init) {
                            this.highWaterMark = init && init.highWaterMark !== undefined ? Number(init.highWaterMark) : 0;
                            this.size = function() { return 1; };
                        };
                    }
                    if (typeof global.ReadableStream === 'undefined') {
                        global.ReadableStream = function ReadableStream(underlyingSource) {
                            var src = underlyingSource || {};
                            this._chunks = [];
                            this._readQueue = [];
                            this._closed = false;
                            this._errored = false;
                            this._error = undefined;
                            this._locked = false;
                            this._pull = typeof src.pull === 'function' ? src.pull.bind(src) : null;
                            this._cancel = typeof src.cancel === 'function' ? src.cancel.bind(src) : null;
                            var selfStream = this;
                            var controller = {
                                get desiredSize() { return Math.max(0, 1 - selfStream._chunks.length); },
                                enqueue: function(chunk) {
                                    if (selfStream._closed || selfStream._errored) return;
                                    if (selfStream._readQueue.length > 0) {
                                        var next = selfStream._readQueue.shift();
                                        next.resolve({ value: chunk, done: false });
                                    } else {
                                        selfStream._chunks.push(chunk);
                                    }
                                },
                                close: function() {
                                    if (selfStream._closed) return;
                                    selfStream._closed = true;
                                    while (selfStream._readQueue.length > 0) {
                                        selfStream._readQueue.shift().resolve({ value: undefined, done: true });
                                    }
                                },
                                error: function(e) {
                                    if (selfStream._closed || selfStream._errored) return;
                                    selfStream._errored = true;
                                    selfStream._error = e;
                                    while (selfStream._readQueue.length > 0) {
                                        selfStream._readQueue.shift().reject(e);
                                    }
                                }
                            };
                            this._controller = controller;
                            if (typeof src.start === 'function') {
                                try {
                                    var startRes = src.start(controller);
                                    if (startRes && typeof startRes.then === 'function') {
                                        startRes.then(null, function(err) { controller.error(err); });
                                    }
                                } catch (e) {
                                    controller.error(e);
                                }
                            }
                        };
                        Object.defineProperty(global.ReadableStream.prototype, 'locked', {
                            get: function() { return !!this._locked; }
                        });
                        global.ReadableStream.prototype._readNext = function() {
                            var selfStream = this;
                            if (this._chunks.length > 0) {
                                return Promise.resolve({ value: this._chunks.shift(), done: false });
                            }
                            if (this._errored) return Promise.reject(this._error);
                            if (this._closed) return Promise.resolve({ value: undefined, done: true });
                            var p = new Promise(function(resolve, reject) {
                                selfStream._readQueue.push({ resolve: resolve, reject: reject });
                            });
                            if (this._pull) {
                                Promise.resolve().then(function() {
                                    if (selfStream._closed || selfStream._errored) return;
                                    try {
                                        var r = selfStream._pull(selfStream._controller);
                                        if (r && typeof r.then === 'function') {
                                            r.then(null, function(e) { selfStream._controller.error(e); });
                                        }
                                    } catch (e) {
                                        selfStream._controller.error(e);
                                    }
                                });
                            }
                            return p;
                        };
                        global.ReadableStream.prototype.getReader = function() {
                            if (this._locked) throw new TypeError('ReadableStream is locked');
                            var selfStream = this;
                            this._locked = true;
                            return {
                                read: function() { return selfStream._readNext(); },
                                cancel: function(reason) { return selfStream.cancel(reason); },
                                releaseLock: function() { selfStream._locked = false; },
                                closed: new Promise(function(res, rej) {
                                    var check = function() {
                                        if (selfStream._closed) res();
                                        else if (selfStream._errored) rej(selfStream._error);
                                        else global.setTimeout(check, 5);
                                    };
                                    if (selfStream._closed) res();
                                    else if (selfStream._errored) rej(selfStream._error);
                                    else Promise.resolve().then(function() { if (selfStream._closed) res(); else if (selfStream._errored) rej(selfStream._error); });
                                })
                            };
                        };
                        global.ReadableStream.prototype.cancel = function(reason) {
                            this._closed = true;
                            while (this._readQueue.length > 0) {
                                this._readQueue.shift().resolve({ value: undefined, done: true });
                            }
                            if (this._cancel) {
                                try { return Promise.resolve(this._cancel(reason)); }
                                catch (e) { return Promise.reject(e); }
                            }
                            return Promise.resolve();
                        };
                        global.ReadableStream.prototype.pipeThrough = function(transform) {
                            if (!transform || !transform.writable || !transform.readable) {
                                throw new TypeError('Invalid TransformStream passed to pipeThrough');
                            }
                            this.pipeTo(transform.writable).then(null, function() {});
                            return transform.readable;
                        };
                        global.ReadableStream.prototype.pipeTo = function(dest) {
                            var reader = this.getReader();
                            var writer = dest.getWriter();
                            function pump() {
                                return reader.read().then(function(step) {
                                    if (step.done) {
                                        reader.releaseLock();
                                        return writer.close().then(function() { writer.releaseLock(); });
                                    }
                                    return writer.write(step.value).then(pump);
                                }, function(err) {
                                    reader.releaseLock();
                                    return writer.abort(err).then(function() {
                                        writer.releaseLock();
                                        throw err;
                                    });
                                });
                            }
                            return pump();
                        };
                        global.ReadableStream.prototype.tee = function() {
                            var reader = this.getReader();
                            var c1 = null, c2 = null, reading = false, doneFlag = false;
                            function pullBoth() {
                                if (reading || doneFlag) return;
                                reading = true;
                                reader.read().then(function(res) {
                                    reading = false;
                                    if (res.done) {
                                        doneFlag = true;
                                        if (c1) c1.close();
                                        if (c2) c2.close();
                                        reader.releaseLock();
                                        return;
                                    }
                                    if (c1) c1.enqueue(res.value);
                                    if (c2) c2.enqueue(res.value);
                                }, function(err) {
                                    reading = false;
                                    if (c1) c1.error(err);
                                    if (c2) c2.error(err);
                                    reader.releaseLock();
                                });
                            }
                            return [
                                new global.ReadableStream({ start: function(c) { c1 = c; }, pull: pullBoth }),
                                new global.ReadableStream({ start: function(c) { c2 = c; }, pull: pullBoth })
                            ];
                        };
                        if (typeof Symbol !== 'undefined' && Symbol.asyncIterator) {
                            global.ReadableStream.prototype[Symbol.asyncIterator] = function() {
                                var r = this.getReader();
                                return {
                                    next: function() { return r.read(); },
                                    return: function() { r.releaseLock(); return Promise.resolve({ done: true, value: undefined }); }
                                };
                            };
                        }
                    }

                    if (typeof global.WritableStream === 'undefined') {
                        global.WritableStream = function WritableStream(underlyingSink) {
                            var sink = underlyingSink || {};
                            this._locked = false;
                            this._closed = false;
                            this._write = typeof sink.write === 'function' ? sink.write.bind(sink) : function() {};
                            this._close = typeof sink.close === 'function' ? sink.close.bind(sink) : function() {};
                            this._abort = typeof sink.abort === 'function' ? sink.abort.bind(sink) : function() {};
                            this._controller = { error: function() {} };
                            this._readyPromise = Promise.resolve();
                            if (typeof sink.start === 'function') {
                                this._readyPromise = Promise.resolve(sink.start(this._controller));
                            }
                        };
                        Object.defineProperty(global.WritableStream.prototype, 'locked', { get: function() { return !!this._locked; } });
                        global.WritableStream.prototype.getWriter = function() {
                            if (this._locked) throw new TypeError('WritableStream is locked');
                            var selfSink = this;
                            this._locked = true;
                            return {
                                ready: Promise.resolve(),
                                closed: Promise.resolve(),
                                write: function(chunk) {
                                    if (selfSink._closed) return Promise.reject(new TypeError('WritableStream is closed'));
                                    return selfSink._readyPromise.then(function() { return selfSink._write(chunk, selfSink._controller); });
                                },
                                close: function() {
                                    selfSink._closed = true;
                                    return selfSink._readyPromise.then(function() { return selfSink._close(); });
                                },
                                abort: function(reason) {
                                    selfSink._closed = true;
                                    return Promise.resolve(selfSink._abort(reason));
                                },
                                releaseLock: function() { selfSink._locked = false; }
                            };
                        };
                        global.WritableStream.prototype.close = function() { var w = this.getWriter(); return w.close().then(function(){ w.releaseLock(); }); };
                        global.WritableStream.prototype.abort = function(r) { var w = this.getWriter(); return w.abort(r).then(function(){ w.releaseLock(); }); };
                    }

                    if (typeof global.TransformStream === 'undefined') {
                        global.TransformStream = function TransformStream(transformer) {
                            var tr = transformer || {};
                            var readCtrl = null;
                            var readable = new global.ReadableStream({
                                start: function(c) { readCtrl = c; }
                            });
                            var wrapCtrl = {
                                enqueue: function(chunk) { readCtrl.enqueue(chunk); },
                                terminate: function() { readCtrl.close(); },
                                error: function(e) { readCtrl.error(e); }
                            };
                            var startPromise = typeof tr.start === 'function' ? Promise.resolve(tr.start(wrapCtrl)) : Promise.resolve();
                            var writable = new global.WritableStream({
                                write: function(chunk) {
                                    return startPromise.then(function() {
                                        if (typeof tr.transform === 'function') return tr.transform(chunk, wrapCtrl);
                                        wrapCtrl.enqueue(chunk);
                                    });
                                },
                                close: function() {
                                    return startPromise.then(function() {
                                        if (typeof tr.flush === 'function') return tr.flush(wrapCtrl);
                                    }).then(function() { wrapCtrl.terminate(); });
                                },
                                abort: function(r) { wrapCtrl.error(r); }
                            });
                            this.readable = readable;
                            this.writable = writable;
                        };
                    }

                    if (typeof global.TextEncoderStream === 'undefined') {
                        global.TextEncoderStream = function TextEncoderStream() {
                            var enc = new global.TextEncoder();
                            return new global.TransformStream({
                                transform: function(chunk, controller) {
                                    controller.enqueue(enc.encode(String(chunk)));
                                }
                            });
                        };
                    }
                    if (typeof global.TextDecoderStream === 'undefined') {
                        global.TextDecoderStream = function TextDecoderStream(label, options) {
                            var dec = new global.TextDecoder(label, options);
                            return new global.TransformStream({
                                transform: function(chunk, controller) {
                                    var text = dec.decode(chunk, { stream: true });
                                    if (text) controller.enqueue(text);
                                },
                                flush: function(controller) {
                                    var tail = dec.decode();
                                    if (tail) controller.enqueue(tail);
                                }
                            });
                        };
                    }

                    // Pure-JS RFC 1951 / 1950 / 1952 DEFLATE / ZLIB / GZIP CompressionStream & DecompressionStream
                    function __buildHuffmanTable(lengths, numSyms) {
                        var maxBits = 15;
                        var count = new Int32Array(maxBits + 1);
                        for (var i = 0; i < numSyms; i++) count[lengths[i]]++;
                        var offsets = new Int32Array(maxBits + 1);
                        var left = 1;
                        var firstCode = new Int32Array(maxBits + 1);
                        var firstSym = new Int32Array(maxBits + 1);
                        var total = 0;
                        for (var len = 1; len <= maxBits; len++) {
                            left <<= 1;
                            left -= count[len];
                            if (left < 0) throw new Error('Invalid Huffman tree');
                            firstSym[len] = total;
                            firstCode[len] = (len === 1 ? 0 : (firstCode[len - 1] + count[len - 1]) << 1);
                            offsets[len] = total;
                            total += count[len];
                        }
                        var syms = new Uint16Array(Math.max(total, 1));
                        for (var s = 0; s < numSyms; s++) {
                            var l = lengths[s];
                            if (l !== 0) syms[offsets[l]++] = s;
                        }
                        return { count: count, firstCode: firstCode, firstSym: firstSym, syms: syms, maxBits: maxBits };
                    }
                    var __fixedLitTable = null, __fixedDistTable = null;
                    function __getFixedTables() {
                        if (__fixedLitTable) return;
                        var ll = new Uint8Array(288);
                        var i;
                        for (i = 0; i <= 143; i++) ll[i] = 8;
                        for (i = 144; i <= 255; i++) ll[i] = 9;
                        for (i = 256; i <= 279; i++) ll[i] = 7;
                        for (i = 280; i <= 287; i++) ll[i] = 8;
                        __fixedLitTable = __buildHuffmanTable(ll, 288);
                        var dl = new Uint8Array(32);
                        for (i = 0; i < 32; i++) dl[i] = 5;
                        __fixedDistTable = __buildHuffmanTable(dl, 32);
                    }
                    var __LEN_BASE = [3,4,5,6,7,8,9,10,11,13,15,17,19,23,27,31,35,43,51,59,67,83,99,115,131,163,195,227,258];
                    var __LEN_EXTRA = [0,0,0,0,0,0,0,0,1,1,1,1,2,2,2,2,3,3,3,3,4,4,4,4,5,5,5,5,0];
                    var __DIST_BASE = [1,2,3,4,5,7,9,13,17,25,33,49,65,97,129,193,257,385,513,769,1025,1537,2049,3073,4097,6145,8193,12289,16385,24577];
                    var __DIST_EXTRA = [0,0,0,0,1,1,2,2,3,3,4,4,5,5,6,6,7,7,8,8,9,9,10,10,11,11,12,12,13,13];
                    var __CL_ORDER = [16,17,18,0,8,7,9,6,10,5,11,4,12,3,13,2,14,1,15];
                    function __inflateDeflateRaw(src, startOffset) {
                        var bytePos = startOffset || 0;
                        var bitBuf = 0;
                        var bitCnt = 0;
                        function needBits(n) {
                            while (bitCnt < n) {
                                if (bytePos >= src.length) throw new Error('Unexpected end of compressed data');
                                bitBuf |= (src[bytePos++] << bitCnt);
                                bitCnt += 8;
                            }
                        }
                        function readBits(n) {
                            if (n === 0) return 0;
                            needBits(n);
                            var val = bitBuf & ((1 << n) - 1);
                            bitBuf >>>= n;
                            bitCnt -= n;
                            return val;
                        }
                        function alignByte() {
                            bitBuf = 0;
                            bitCnt = 0;
                        }
                        function decodeSym(tbl) {
                            var code = 0;
                            for (var len = 1; len <= tbl.maxBits; len++) {
                                code = (code << 1) | readBits(1);
                                var cnt = tbl.count[len];
                                if (cnt > 0 && code >= tbl.firstCode[len] && code - tbl.firstCode[len] < cnt) {
                                    return tbl.syms[tbl.firstSym[len] + (code - tbl.firstCode[len])];
                                }
                            }
                            throw new Error('Invalid Huffman symbol in compressed stream');
                        }
                        var out = [];
                        var bfinal = 0;
                        do {
                            bfinal = readBits(1);
                            var btype = readBits(2);
                            if (btype === 0) {
                                alignByte();
                                if (bytePos + 4 > src.length) throw new Error('Truncated stored block');
                                var len = src[bytePos] | (src[bytePos + 1] << 8);
                                var nlen = src[bytePos + 2] | (src[bytePos + 3] << 8);
                                bytePos += 4;
                                if (((len ^ 0xFFFF) & 0xFFFF) !== nlen) throw new Error('Corrupt stored block length');
                                if (bytePos + len > src.length) throw new Error('Truncated stored block data');
                                for (var i = 0; i < len; i++) out.push(src[bytePos++]);
                            } else if (btype === 1 || btype === 2) {
                                var litTbl, distTbl;
                                if (btype === 1) {
                                    __getFixedTables();
                                    litTbl = __fixedLitTable;
                                    distTbl = __fixedDistTable;
                                } else {
                                    var hlit = readBits(5) + 257;
                                    var hdist = readBits(5) + 1;
                                    var hclen = readBits(4) + 4;
                                    var clLengths = new Uint8Array(19);
                                    for (var c = 0; c < hclen; c++) clLengths[__CL_ORDER[c]] = readBits(3);
                                    var clTbl = __buildHuffmanTable(clLengths, 19);
                                    var allLengths = new Uint8Array(hlit + hdist);
                                    var idx = 0;
                                    while (idx < hlit + hdist) {
                                        var sym = decodeSym(clTbl);
                                        if (sym < 16) {
                                            allLengths[idx++] = sym;
                                        } else {
                                            var rep = 0, val = 0;
                                            if (sym === 16) {
                                                if (idx === 0) throw new Error('Invalid repeat code 16');
                                                val = allLengths[idx - 1];
                                                rep = 3 + readBits(2);
                                            } else if (sym === 17) {
                                                val = 0;
                                                rep = 3 + readBits(3);
                                            } else {
                                                val = 0;
                                                rep = 11 + readBits(7);
                                            }
                                            while (rep-- > 0 && idx < allLengths.length) allLengths[idx++] = val;
                                        }
                                    }
                                    litTbl = __buildHuffmanTable(allLengths.subarray(0, hlit), hlit);
                                    distTbl = __buildHuffmanTable(allLengths.subarray(hlit), hdist);
                                }
                                while (true) {
                                    var sym = decodeSym(litTbl);
                                    if (sym < 256) {
                                        out.push(sym);
                                    } else if (sym === 256) {
                                        break;
                                    } else {
                                        var lidx = sym - 257;
                                        if (lidx < 0 || lidx >= __LEN_BASE.length) throw new Error('Invalid length symbol: ' + sym);
                                        var copyLen = __LEN_BASE[lidx] + readBits(__LEN_EXTRA[lidx]);
                                        var dSym = decodeSym(distTbl);
                                        if (dSym >= __DIST_BASE.length) throw new Error('Invalid distance symbol: ' + dSym);
                                        var dist = __DIST_BASE[dSym] + readBits(__DIST_EXTRA[dSym]);
                                        if (dist > out.length) throw new Error('Invalid lookback distance in compressed stream');
                                        for (var k = 0; k < copyLen; k++) {
                                            out.push(out[out.length - dist]);
                                        }
                                    }
                                }
                            } else {
                                throw new Error('Reserved DEFLATE block type 3');
                            }
                        } while (!bfinal);
                        return new Uint8Array(out);
                    }
                    function __decompressBytes(format, input) {
                        var fmt = String(format || '').toLowerCase();
                        var off = 0;
                        if (fmt === 'gzip') {
                            if (input.length < 18 || input[0] !== 0x1F || input[1] !== 0x8B || input[2] !== 0x08) {
                                throw new TypeError('Invalid GZIP header');
                            }
                            var flg = input[3];
                            off = 10;
                            if (flg & 4) {
                                var xlen = input[off] | (input[off + 1] << 8);
                                off += 2 + xlen;
                            }
                            if (flg & 8) { while (off < input.length && input[off++] !== 0) {} }
                            if (flg & 16) { while (off < input.length && input[off++] !== 0) {} }
                            if (flg & 2) { off += 2; }
                        } else if (fmt === 'deflate') {
                            if (input.length < 6) throw new TypeError('Invalid zlib header');
                            var flgByte = input[1];
                            off = 2 + ((flgByte & 0x20) ? 4 : 0);
                        } else if (fmt !== 'deflate-raw') {
                            throw new TypeError('Unsupported compression format: ' + format);
                        }
                        return __inflateDeflateRaw(input, off);
                    }
                    var __crcTable = null;
                    function __crc32(bytes) {
                        if (!__crcTable) {
                            __crcTable = new Uint32Array(256);
                            for (var n = 0; n < 256; n++) {
                                var c = n;
                                for (var k = 0; k < 8; k++) c = (c & 1) ? (0xEDB88320 ^ (c >>> 1)) : (c >>> 1);
                                __crcTable[n] = c >>> 0;
                            }
                        }
                        var crc = 0xFFFFFFFF;
                        for (var i = 0; i < bytes.length; i++) crc = __crcTable[(crc ^ bytes[i]) & 0xFF] ^ (crc >>> 8);
                        return (crc ^ 0xFFFFFFFF) >>> 0;
                    }
                    function __adler32(bytes) {
                        var s1 = 1, s2 = 0;
                        for (var i = 0; i < bytes.length; i++) {
                            s1 = (s1 + bytes[i]) % 65521;
                            s2 = (s2 + s1) % 65521;
                        }
                        return ((s2 << 16) | s1) >>> 0;
                    }
                    function __compressBytes(format, input) {
                        var fmt = String(format || '').toLowerCase();
                        if (fmt !== 'gzip' && fmt !== 'deflate' && fmt !== 'deflate-raw') {
                            throw new TypeError('Unsupported compression format: ' + format);
                        }
                        var blocks = [];
                        var pos = 0;
                        do {
                            var remaining = input.length - pos;
                            var chunkLen = Math.min(remaining, 65535);
                            var isLast = (pos + chunkLen) >= input.length ? 1 : 0;
                            var header = new Uint8Array(5 + chunkLen);
                            header[0] = isLast;
                            header[1] = chunkLen & 0xFF;
                            header[2] = (chunkLen >>> 8) & 0xFF;
                            var nlen = (~chunkLen) & 0xFFFF;
                            header[3] = nlen & 0xFF;
                            header[4] = (nlen >>> 8) & 0xFF;
                            if (chunkLen > 0) header.set(input.subarray(pos, pos + chunkLen), 5);
                            blocks.push(header);
                            pos += chunkLen;
                        } while (pos < input.length);
                        var rawLen = 0;
                        for (var i = 0; i < blocks.length; i++) rawLen += blocks[i].length;
                        var prefix = fmt === 'gzip' ? 10 : (fmt === 'deflate' ? 2 : 0);
                        var suffix = fmt === 'gzip' ? 8 : (fmt === 'deflate' ? 4 : 0);
                        var out = new Uint8Array(prefix + rawLen + suffix);
                        if (fmt === 'gzip') {
                            out[0] = 0x1F; out[1] = 0x8B; out[2] = 0x08; out[9] = 0xFF;
                        } else if (fmt === 'deflate') {
                            out[0] = 0x78; out[1] = 0x9C;
                        }
                        var wp = prefix;
                        for (var j = 0; j < blocks.length; j++) { out.set(blocks[j], wp); wp += blocks[j].length; }
                        var view = new DataView(out.buffer);
                        if (fmt === 'gzip') {
                            view.setUint32(wp, __crc32(input), true);
                            view.setUint32(wp + 4, input.length >>> 0, true);
                        } else if (fmt === 'deflate') {
                            view.setUint32(wp, __adler32(input), false);
                        }
                        return out;
                    }
                    if (typeof global.DecompressionStream === 'undefined') {
                        global.DecompressionStream = function DecompressionStream(format) {
                            var fmt = String(format || '').toLowerCase();
                            if (fmt !== 'gzip' && fmt !== 'deflate' && fmt !== 'deflate-raw') {
                                throw new TypeError('Unsupported compression format: ' + format);
                            }
                            var chunks = [];
                            return new global.TransformStream({
                                transform: function(chunk) { chunks.push(__toUint8(chunk)); },
                                flush: function(controller) {
                                    var total = 0;
                                    for (var i = 0; i < chunks.length; i++) total += chunks[i].length;
                                    var all = new Uint8Array(total);
                                    var off = 0;
                                    for (var i = 0; i < chunks.length; i++) { all.set(chunks[i], off); off += chunks[i].length; }
                                    controller.enqueue(__decompressBytes(fmt, all));
                                }
                            });
                        };
                    }
                    if (typeof global.CompressionStream === 'undefined') {
                        global.CompressionStream = function CompressionStream(format) {
                            var fmt = String(format || '').toLowerCase();
                            if (fmt !== 'gzip' && fmt !== 'deflate' && fmt !== 'deflate-raw') {
                                throw new TypeError('Unsupported compression format: ' + format);
                            }
                            var chunks = [];
                            return new global.TransformStream({
                                transform: function(chunk) { chunks.push(__toUint8(chunk)); },
                                flush: function(controller) {
                                    var total = 0;
                                    for (var i = 0; i < chunks.length; i++) total += chunks[i].length;
                                    var all = new Uint8Array(total);
                                    var off = 0;
                                    for (var i = 0; i < chunks.length; i++) { all.set(chunks[i], off); off += chunks[i].length; }
                                    controller.enqueue(__compressBytes(fmt, all));
                                }
                            });
                        };
                    }

                    var __objectUrls = {};
                    if (global.URL && typeof global.URL.createObjectURL !== 'function') {
                        global.URL.createObjectURL = function(blob) {
                            var url = 'blob:chrome-extension://' + extId + '/' + global.crypto.randomUUID();
                            __objectUrls[url] = blob;
                            return url;
                        };
                        global.URL.revokeObjectURL = function(url) {
                            delete __objectUrls[String(url || '')];
                        };
                    }

                    function __concatUint8(arrays) {
                        var total = 0;
                        for (var i = 0; i < arrays.length; i++) total += arrays[i].length;
                        var out = new Uint8Array(total);
                        var off = 0;
                        for (var i = 0; i < arrays.length; i++) { out.set(arrays[i], off); off += arrays[i].length; }
                        return out;
                    }

                    if (typeof global.Blob === 'undefined') {
                        global.Blob = function Blob(parts, options) {
                            this.type = (options && options.type) ? String(options.type).toLowerCase() : '';
                            var byteParts = [];
                            var enc = new global.TextEncoder();
                            if (parts && typeof parts[Symbol.iterator] === 'function') {
                                var list = Array.isArray(parts) ? parts : Array.from(parts);
                                for (var i = 0; i < list.length; i++) {
                                    var part = list[i];
                                    if (part instanceof global.Blob) byteParts.push(part._bytes ? part._bytes : enc.encode(part._text || ''));
                                    else if (part instanceof Uint8Array) byteParts.push(new Uint8Array(part));
                                    else if (part instanceof ArrayBuffer) byteParts.push(new Uint8Array(part));
                                    else if (ArrayBuffer.isView(part)) byteParts.push(new Uint8Array(part.buffer.slice(part.byteOffset, part.byteOffset + part.byteLength)));
                                    else if (part !== null && part !== undefined) byteParts.push(enc.encode(String(part)));
                                }
                            }
                            this._bytes = __concatUint8(byteParts);
                            this.size = this._bytes.length;
                        };
                        global.Blob.prototype.bytes = function() {
                            return Promise.resolve(new Uint8Array(this._bytes));
                        };
                        global.Blob.prototype.arrayBuffer = function() {
                            return Promise.resolve(this._bytes.slice().buffer);
                        };
                        global.Blob.prototype.text = function() {
                            return Promise.resolve(new global.TextDecoder().decode(this._bytes));
                        };
                        global.Blob.prototype.stream = function() {
                            var data = new Uint8Array(this._bytes);
                            return new global.ReadableStream({
                                start: function(controller) {
                                    if (data.length > 0) controller.enqueue(data);
                                    controller.close();
                                }
                            });
                        };
                        global.Blob.prototype.slice = function(start, end, type) {
                            var s = start === undefined ? 0 : (start < 0 ? Math.max(this.size + start, 0) : Math.min(start, this.size));
                            var e = end === undefined ? this.size : (end < 0 ? Math.max(this.size + end, 0) : Math.min(end, this.size));
                            var sliced = e > s ? this._bytes.subarray(s, e) : new Uint8Array(0);
                            return new global.Blob([sliced], { type: type || '' });
                        };
                    }
                    if (typeof global.File === 'undefined') {
                        global.File = function File(bits, name, options) {
                            global.Blob.call(this, bits, options);
                            this.name = String(name || '');
                            this.lastModified = (options && options.lastModified !== undefined) ? Number(options.lastModified) : Date.now();
                        };
                        global.File.prototype = Object.create(global.Blob.prototype);
                        global.File.prototype.constructor = global.File;
                    }
                    if (typeof global.FormData === 'undefined') {
                        global.FormData = function FormData() { this._entries = []; };
                        global.FormData.prototype.append = function(name, value, filename) {
                            var v = (value instanceof global.Blob && !(value instanceof global.File) && filename)
                                ? new global.File([value], filename, { type: value.type }) : value;
                            this._entries.push([String(name), v instanceof global.Blob ? v : String(v)]);
                        };
                        global.FormData.prototype.set = function(name, value, filename) {
                            var k = String(name);
                            this._entries = this._entries.filter(function(e) { return e[0] !== k; });
                            this.append(k, value, filename);
                        };
                        global.FormData.prototype.delete = function(name) {
                            var k = String(name);
                            this._entries = this._entries.filter(function(e) { return e[0] !== k; });
                        };
                        global.FormData.prototype.get = function(name) {
                            var k = String(name);
                            for (var i = 0; i < this._entries.length; i++) if (this._entries[i][0] === k) return this._entries[i][1];
                            return null;
                        };
                        global.FormData.prototype.getAll = function(name) {
                            var k = String(name);
                            return this._entries.filter(function(e) { return e[0] === k; }).map(function(e) { return e[1]; });
                        };
                        global.FormData.prototype.has = function(name) { return this.get(name) !== null; };
                        global.FormData.prototype.entries = function() { return this._entries.slice()[Symbol.iterator](); };
                        global.FormData.prototype.keys = function() { return this._entries.map(function(e) { return e[0]; })[Symbol.iterator](); };
                        global.FormData.prototype.values = function() { return this._entries.map(function(e) { return e[1]; })[Symbol.iterator](); };
                        global.FormData.prototype.forEach = function(fn, thisArg) { this._entries.forEach(function(e) { fn.call(thisArg, e[1], e[0], this); }, this); };
                        if (typeof Symbol !== 'undefined' && Symbol.iterator) {
                            global.FormData.prototype[Symbol.iterator] = global.FormData.prototype.entries;
                        }
                    }

                    function __drainStreamToBytes(stream) {
                        var reader = stream.getReader();
                        var parts = [];
                        function step() {
                            return reader.read().then(function(res) {
                                if (res.done) {
                                    reader.releaseLock();
                                    return __concatUint8(parts);
                                }
                                parts.push(__toUint8(res.value));
                                return step();
                            });
                        }
                        return step();
                    }

                    if (typeof global.Request === 'undefined') {
                        global.Request = function Request(input, init) {
                            init = init || {};
                            var isReq = input && typeof input === 'object' && typeof input.url === 'string';
                            this.url = isReq ? input.url : String(input || '');
                            this.method = String(init.method || (isReq ? input.method : 'GET') || 'GET').toUpperCase();
                            this.headers = new global.Headers(init.headers || (isReq ? input.headers : undefined));
                            this.body = init.body !== undefined ? init.body : (isReq ? input.body : null);
                            this.bodyUsed = false;
                            this.credentials = init.credentials || (isReq ? input.credentials : 'include') || 'include';
                            this.mode = init.mode || (isReq ? input.mode : 'cors') || 'cors';
                            this.cache = init.cache || (isReq ? input.cache : 'default') || 'default';
                            this.redirect = init.redirect || (isReq ? input.redirect : 'follow') || 'follow';
                            this.signal = init.signal || (isReq ? input.signal : undefined);
                        };
                        global.Request.prototype._readBytes = function() {
                            this.bodyUsed = true;
                            if (this.body === null || this.body === undefined) return Promise.resolve(new Uint8Array(0));
                            if (this.body instanceof global.Blob) return this.body.bytes();
                            if (this.body instanceof global.ReadableStream) return __drainStreamToBytes(this.body);
                            if (this.body instanceof ArrayBuffer || ArrayBuffer.isView(this.body)) return Promise.resolve(__toUint8(this.body).slice());
                            return Promise.resolve(new global.TextEncoder().encode(String(this.body)));
                        };
                        global.Request.prototype.bytes = function() { return this._readBytes(); };
                        global.Request.prototype.arrayBuffer = function() { return this._readBytes().then(function(b) { return b.buffer; }); };
                        global.Request.prototype.text = function() { return this._readBytes().then(function(b) { return new global.TextDecoder().decode(b); }); };
                        global.Request.prototype.json = function() { return this.text().then(function(t) { return JSON.parse(t); }); };
                        global.Request.prototype.blob = function() {
                            var ct = this.headers.get('content-type') || '';
                            return this._readBytes().then(function(b) { return new global.Blob([b], { type: ct }); });
                        };
                        global.Request.prototype.clone = function() {
                            return new global.Request(this.url, {
                                method: this.method,
                                headers: this.headers,
                                body: this.body,
                                credentials: this.credentials,
                                mode: this.mode,
                                cache: this.cache,
                                redirect: this.redirect,
                                signal: this.signal
                            });
                        };
                    }

                    if (typeof global.Response === 'undefined') {
                        global.Response = function Response(body, init) {
                            init = init || {};
                            this.status = init.status !== undefined ? Number(init.status) : 200;
                            this.ok = this.status >= 200 && this.status < 300;
                            this.statusText = init.statusText !== undefined ? String(init.statusText) : (this.ok ? 'OK' : '');
                            this.url = String(init.url || '');
                            this.type = init.type || 'basic';
                            this.redirected = !!init.redirected;
                            this.bodyUsed = false;
                            this.headers = new global.Headers(init.headers || {});
                            this._bodyStream = null;
                            this._bodyBytes = null;
                            this._bodyText = '';
                            this._bodyBase64 = (init._bodyBase64 !== undefined && init._bodyBase64 !== null && init._bodyBase64 !== '') ? String(init._bodyBase64) : null;

                            if (body instanceof global.ReadableStream) {
                                this._bodyStream = body;
                            } else if (body instanceof global.Blob) {
                                this._bodyBytes = new Uint8Array(body._bytes);
                                if (!this.headers.has('content-type') && body.type) this.headers.set('content-type', body.type);
                            } else if (body instanceof ArrayBuffer || ArrayBuffer.isView(body)) {
                                this._bodyBytes = new Uint8Array(__toUint8(body));
                            } else if (body instanceof global.URLSearchParams) {
                                this._bodyText = body.toString();
                                if (!this.headers.has('content-type')) this.headers.set('content-type', 'application/x-www-form-urlencoded;charset=UTF-8');
                            } else if (body !== undefined && body !== null) {
                                this._bodyText = String(body);
                            }
                        };
                        global.Response.prototype._resolveBytes = function() {
                            if (this.bodyUsed) return Promise.reject(new TypeError('Response body has already been consumed'));
                            this.bodyUsed = true;
                            if (this._bodyStream) return __drainStreamToBytes(this._bodyStream);
                            if (this._bodyBytes !== null) return Promise.resolve(new Uint8Array(this._bodyBytes));
                            if (this._bodyBase64 !== null) {
                                this._bodyBytes = __base64ToUint8(this._bodyBase64);
                                return Promise.resolve(new Uint8Array(this._bodyBytes));
                            }
                            this._bodyBytes = new global.TextEncoder().encode(this._bodyText || '');
                            return Promise.resolve(new Uint8Array(this._bodyBytes));
                        };
                        Object.defineProperty(global.Response.prototype, 'body', {
                            get: function() {
                                if (this._bodyStream) return this._bodyStream;
                                if (this.status === 204 || this.status === 205 || this.status === 304) return null;
                                var selfResp = this;
                                this._bodyStream = new global.ReadableStream({
                                    start: function(controller) {
                                        var bytes = selfResp._bodyBytes !== null
                                            ? selfResp._bodyBytes
                                            : (selfResp._bodyBase64 !== null
                                                ? __base64ToUint8(selfResp._bodyBase64)
                                                : new global.TextEncoder().encode(selfResp._bodyText || ''));
                                        if (bytes && bytes.length > 0) controller.enqueue(bytes);
                                        controller.close();
                                    }
                                });
                                return this._bodyStream;
                            }
                        });
                        global.Response.prototype.bytes = function() { return this._resolveBytes(); };
                        global.Response.prototype.arrayBuffer = function() {
                            return this._resolveBytes().then(function(b) { return b.buffer; });
                        };
                        global.Response.prototype.text = function() {
                            if (!this._bodyStream && this._bodyBase64 === null && this._bodyBytes === null) {
                                if (this.bodyUsed) return Promise.reject(new TypeError('Response body has already been consumed'));
                                this.bodyUsed = true;
                                return Promise.resolve(this._bodyText || '');
                            }
                            return this._resolveBytes().then(function(b) { return new global.TextDecoder().decode(b); });
                        };
                        global.Response.prototype.json = function() {
                            return this.text().then(function(t) { return JSON.parse(t || 'null'); });
                        };
                        global.Response.prototype.blob = function() {
                            var ct = this.headers.get('content-type') || '';
                            return this._resolveBytes().then(function(b) { return new global.Blob([b], { type: ct }); });
                        };
                        global.Response.prototype.clone = function() {
                            if (this._bodyStream) {
                                var teed = this._bodyStream.tee();
                                this._bodyStream = teed[0];
                                return new global.Response(teed[1], {
                                    status: this.status,
                                    statusText: this.statusText,
                                    url: this.url,
                                    type: this.type,
                                    redirected: this.redirected,
                                    headers: this.headers
                                });
                            }
                            var bodyArg = this._bodyBytes !== null ? new Uint8Array(this._bodyBytes) : this._bodyText;
                            return new global.Response(bodyArg, {
                                status: this.status,
                                statusText: this.statusText,
                                url: this.url,
                                type: this.type,
                                redirected: this.redirected,
                                headers: this.headers,
                                _bodyBase64: this._bodyBase64
                            });
                        };
                        global.Response.json = function(data, init) {
                            var opts = Object.assign({}, init || {});
                            var headers = new global.Headers(opts.headers || {});
                            if (!headers.has('content-type')) headers.set('content-type', 'application/json');
                            opts.headers = headers;
                            return new global.Response(JSON.stringify(data), opts);
                        };
                        global.Response.error = function() {
                            return new global.Response(null, { status: 0, statusText: '', type: 'error' });
                        };
                        global.Response.redirect = function(url, status) {
                            return new global.Response(null, { status: status || 302, headers: { location: String(url || '') } });
                        };
                    }

                    function __resolveFetchUrl(raw) {
                        var str = String(raw || '').trim();
                        if (!str) return str;
                        if (/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(str)) return str;
                        try {
                            return new global.URL(str, global.location.href).href;
                        } catch (_) {
                            return 'chrome-extension://' + extId + '/' + str.replace(/^\/+/, '');
                        }
                    }

                    global.fetch = function(input, init) {
                        var isReq = input && typeof input === 'object' && typeof input.url === 'string';
                        var rawUrl = (typeof input === 'string') ? input : (isReq ? input.url : String(input));
                        var url = __resolveFetchUrl(rawUrl);
                        init = init || {};
                        var signal = init.signal || (isReq ? input.signal : undefined);
                        if (signal && signal.aborted) {
                            return Promise.reject(signal.reason || new global.DOMException('The operation was aborted.', 'AbortError'));
                        }
                        if (url.indexOf('blob:') === 0 && __objectUrls[url]) {
                            var blob = __objectUrls[url];
                            return Promise.resolve(new global.Response(blob, {
                                status: 200,
                                statusText: 'OK',
                                url: url,
                                headers: { 'content-type': blob.type || 'application/octet-stream', 'content-length': String(blob.size) }
                            }));
                        }
                        var headers = {};
                        var h = init.headers || (isReq ? input.headers : null) || {};
                        if (typeof h.forEach === 'function') h.forEach(function(v, k) { headers[k] = v; });
                        else for (var hk in h) if (Object.prototype.hasOwnProperty.call(h, hk)) headers[hk] = h[hk];
                        var rawBody = init.body !== undefined ? init.body : (isReq ? input.body : null);
                        var body = null;
                        var bodyBase64 = null;
                        if (rawBody !== undefined && rawBody !== null) {
                            if (rawBody instanceof ArrayBuffer || ArrayBuffer.isView(rawBody)) {
                                bodyBase64 = __uint8ToBase64(__toUint8(rawBody));
                            } else if (rawBody instanceof global.Blob) {
                                bodyBase64 = __uint8ToBase64(rawBody._bytes);
                            } else if (rawBody instanceof global.URLSearchParams) {
                                body = rawBody.toString();
                            } else {
                                body = String(rawBody);
                            }
                        }
                        var method = String(init.method || (isReq ? input.method : 'GET') || 'GET').toUpperCase();
                        var credentials = init.credentials || (isReq ? input.credentials : 'include') || 'include';
                        return new Promise(function(resolve, reject) {
                            var settled = false;
                            if (signal) {
                                signal.addEventListener('abort', function() {
                                    if (!settled) {
                                        settled = true;
                                        reject(signal.reason || new global.DOMException('The operation was aborted.', 'AbortError'));
                                    }
                                });
                            }
                            __callHost('runtime.fetch', [{
                                url: url,
                                method: method,
                                headers: headers,
                                body: body,
                                bodyBase64: bodyBase64,
                                credentials: credentials
                            }]).then(function(raw) {
                                if (settled) return;
                                settled = true;
                                raw = raw || {};
                                var b64 = (raw.bodyBase64 && String(raw.bodyBase64).length > 0) ? String(raw.bodyBase64) : null;
                                var initialBody = b64 !== null ? null : (raw.body || '');
                                resolve(new global.Response(initialBody, {
                                    status: Number(raw.status || 0),
                                    statusText: String(raw.statusText || ''),
                                    url: String(raw.url || url),
                                    headers: raw.headers || {},
                                    _bodyBase64: b64
                                }));
                            }, function(err) {
                                if (!settled) { settled = true; reject(err); }
                            });
                        });
                    };

                    if (typeof global.WebAssembly === 'object' && global.WebAssembly !== null) {
                        if (typeof global.WebAssembly.compileStreaming !== 'function') {
                            global.WebAssembly.compileStreaming = function(sourcePromise) {
                                return Promise.resolve(sourcePromise)
                                    .then(function(resp) { return resp.arrayBuffer(); })
                                    .then(function(buf) { return global.WebAssembly.compile(buf); });
                            };
                        }
                        if (typeof global.WebAssembly.instantiateStreaming !== 'function') {
                            global.WebAssembly.instantiateStreaming = function(sourcePromise, importObject) {
                                return Promise.resolve(sourcePromise)
                                    .then(function(resp) { return resp.arrayBuffer(); })
                                    .then(function(buf) { return global.WebAssembly.instantiate(buf, importObject); });
                            };
                        }
                    }

                    // Worker concurrency & messaging primitives (BroadcastChannel, MessageChannel, navigator.locks)
                    if (typeof global.MessageChannel === 'undefined') {
                        global.MessagePort = function MessagePort() {
                            global.EventTarget.call(this);
                            this.onmessage = null;
                            this.onmessageerror = null;
                            this._peer = null;
                            this._started = false;
                        };
                        global.MessagePort.prototype = Object.create(global.EventTarget.prototype);
                        global.MessagePort.prototype.constructor = global.MessagePort;
                        global.MessagePort.prototype.start = function() { this._started = true; };
                        global.MessagePort.prototype.close = function() { this._peer = null; };
                        global.MessagePort.prototype.postMessage = function(data) {
                            var peer = this._peer;
                            if (!peer) return;
                            Promise.resolve().then(function() {
                                var evt = { type: 'message', data: data, target: peer, currentTarget: peer };
                                if (typeof peer.onmessage === 'function') peer.onmessage(evt);
                                peer.dispatchEvent(evt);
                            });
                        };
                        global.MessageChannel = function MessageChannel() {
                            this.port1 = new global.MessagePort();
                            this.port2 = new global.MessagePort();
                            this.port1._peer = this.port2;
                            this.port2._peer = this.port1;
                        };
                    }

                    if (typeof global.BroadcastChannel === 'undefined') {
                        var __bcRegistry = {};
                        global.BroadcastChannel = function BroadcastChannel(name) {
                            global.EventTarget.call(this);
                            this.name = String(name || '');
                            this.onmessage = null;
                            this.onmessageerror = null;
                            this._closed = false;
                            var list = __bcRegistry[this.name] || (__bcRegistry[this.name] = []);
                            list.push(this);
                        };
                        global.BroadcastChannel.prototype = Object.create(global.EventTarget.prototype);
                        global.BroadcastChannel.prototype.constructor = global.BroadcastChannel;
                        global.BroadcastChannel.prototype.postMessage = function(data) {
                            if (this._closed) throw new global.DOMException('Channel is closed', 'InvalidStateError');
                            var selfBc = this;
                            var list = (__bcRegistry[this.name] || []).slice();
                            Promise.resolve().then(function() {
                                list.forEach(function(peer) {
                                    if (peer === selfBc || peer._closed) return;
                                    var evt = { type: 'message', data: data, origin: global.location ? global.location.origin : '', target: peer };
                                    if (typeof peer.onmessage === 'function') { try { peer.onmessage(evt); } catch (_) {} }
                                    peer.dispatchEvent(evt);
                                });
                            });
                        };
                        global.BroadcastChannel.prototype.close = function() {
                            this._closed = true;
                            var list = __bcRegistry[this.name];
                            if (list) {
                                var idx = list.indexOf(this);
                                if (idx !== -1) list.splice(idx, 1);
                            }
                        };
                    }

                    if (global.navigator && typeof global.navigator.locks === 'undefined') {
                        var __lockQueues = {};
                        global.navigator.locks = {
                            request: function(name, optionsOrCallback, callbackArg) {
                                var key = String(name || '');
                                var opts = typeof optionsOrCallback === 'function' ? {} : (optionsOrCallback || {});
                                var cb = typeof optionsOrCallback === 'function' ? optionsOrCallback : callbackArg;
                                if (typeof cb !== 'function') return Promise.reject(new TypeError('Lock callback required'));
                                var mode = opts.mode || 'exclusive';
                                var prev = __lockQueues[key] || Promise.resolve();
                                var runLock = prev.then(function() {
                                    return Promise.resolve(cb({ name: key, mode: mode }));
                                }, function() {
                                    return Promise.resolve(cb({ name: key, mode: mode }));
                                });
                                __lockQueues[key] = runLock.then(function() {}, function() {});
                                return runLock;
                            },
                            query: function() {
                                return Promise.resolve({ held: [], pending: [] });
                            }
                        };
                    }

                    // Worker CacheStorage & Cache API
                    if (typeof global.caches === 'undefined') {
                        function __createCacheInstance() {
                            var entries = [];
                            function matchReq(reqInput, entryUrl) {
                                var u = (reqInput && typeof reqInput === 'object' && reqInput.url) ? reqInput.url : String(reqInput || '');
                                return __resolveFetchUrl(u) === __resolveFetchUrl(entryUrl);
                            }
                            return {
                                match: function(request) {
                                    for (var i = 0; i < entries.length; i++) {
                                        if (matchReq(request, entries[i].url)) return Promise.resolve(entries[i].response.clone());
                                    }
                                    return Promise.resolve(undefined);
                                },
                                matchAll: function(request) {
                                    var res = [];
                                    for (var i = 0; i < entries.length; i++) {
                                        if (!request || matchReq(request, entries[i].url)) res.push(entries[i].response.clone());
                                    }
                                    return Promise.resolve(res);
                                },
                                put: function(request, response) {
                                    var url = (request && typeof request === 'object' && request.url) ? request.url : String(request || '');
                                    var resolved = __resolveFetchUrl(url);
                                    var cloned = response.clone();
                                    entries = entries.filter(function(e) { return __resolveFetchUrl(e.url) !== resolved; });
                                    entries.push({ url: resolved, request: new global.Request(resolved), response: cloned });
                                    return Promise.resolve();
                                },
                                add: function(request) {
                                    var selfCache = this;
                                    return global.fetch(request).then(function(resp) {
                                        if (!resp.ok) throw new TypeError('Cache.add failed with status ' + resp.status);
                                        return selfCache.put(request, resp);
                                    });
                                },
                                addAll: function(requests) {
                                    var selfCache = this;
                                    return Promise.all((requests || []).map(function(r) { return selfCache.add(r); })).then(function() {});
                                },
                                delete: function(request) {
                                    var before = entries.length;
                                    entries = entries.filter(function(e) { return !matchReq(request, e.url); });
                                    return Promise.resolve(entries.length !== before);
                                },
                                keys: function() {
                                    return Promise.resolve(entries.map(function(e) { return e.request.clone(); }));
                                }
                            };
                        }
                        var __cacheStore = {};
                        var __cacheHydratePromise = null;
                        var __cachePersistTimer = null;
                        function __hydrateCaches() {
                            if (__cacheHydratePromise) return __cacheHydratePromise;
                            __cacheHydratePromise = __callHost('storage.local.get', [['__orion_cache_v1']]).then(function(res) {
                                var saved = res && res.__orion_cache_v1;
                                if (saved && typeof saved === 'object') {
                                    Object.keys(saved).forEach(function(cName) {
                                        var inst = __createCacheInstance();
                                        var list = Array.isArray(saved[cName]) ? saved[cName] : [];
                                        list.forEach(function(item) {
                                            if (item && item.url) {
                                                inst.put(item.url, new global.Response(item.body || '', {
                                                    status: item.status || 200,
                                                    statusText: item.statusText || 'OK',
                                                    headers: item.headers || {}
                                                }));
                                            }
                                        });
                                        __cacheStore[cName] = inst;
                                    });
                                }
                            }).catch(function() {});
                            return __cacheHydratePromise;
                        }
                        function __scheduleCachePersist() {
                            if (__cachePersistTimer) return;
                            __cachePersistTimer = global.setTimeout(function() {
                                __cachePersistTimer = null;
                                var dump = {};
                                var names = Object.keys(__cacheStore);
                                Promise.all(names.map(function(cName) {
                                    return __cacheStore[cName].keys().then(function(reqs) {
                                        return Promise.all(reqs.map(function(r) {
                                            return __cacheStore[cName].match(r).then(function(resp) {
                                                if (!resp) return null;
                                                return resp.clone().text().then(function(bodyText) {
                                                    var hdrs = {};
                                                    if (resp.headers && typeof resp.headers.forEach === 'function') {
                                                        resp.headers.forEach(function(v, k) { hdrs[k] = v; });
                                                    }
                                                    return { url: r.url, status: resp.status, statusText: resp.statusText, headers: hdrs, body: bodyText };
                                                });
                                            });
                                        })).then(function(items) {
                                            dump[cName] = items.filter(Boolean);
                                        });
                                    });
                                })).then(function() {
                                    __callHost('storage.local.set', [{ __orion_cache_v1: dump }]).catch(function() {});
                                }).catch(function() {});
                            }, 250);
                        }
                        global.caches = {
                            open: function(cacheName) {
                                var k = String(cacheName || '');
                                return __hydrateCaches().then(function() {
                                    if (!__cacheStore[k]) {
                                        var raw = __createCacheInstance();
                                        var origPut = raw.put;
                                        var origDel = raw.delete;
                                        raw.put = function(req, resp) { return origPut.call(raw, req, resp).then(function(v) { __scheduleCachePersist(); return v; }); };
                                        raw.delete = function(req) { return origDel.call(raw, req).then(function(v) { __scheduleCachePersist(); return v; }); };
                                        __cacheStore[k] = raw;
                                    }
                                    return __cacheStore[k];
                                });
                            },
                            has: function(cacheName) {
                                return __hydrateCaches().then(function() {
                                    return Object.prototype.hasOwnProperty.call(__cacheStore, String(cacheName || ''));
                                });
                            },
                            keys: function() {
                                return __hydrateCaches().then(function() {
                                    return Object.keys(__cacheStore);
                                });
                            },
                            delete: function(cacheName) {
                                var k = String(cacheName || '');
                                return __hydrateCaches().then(function() {
                                    var existed = Object.prototype.hasOwnProperty.call(__cacheStore, k);
                                    delete __cacheStore[k];
                                    if (existed) __scheduleCachePersist();
                                    return existed;
                                });
                            },
                            match: function(request, options) {
                                return __hydrateCaches().then(function() {
                                    var names = options && options.cacheName ? [String(options.cacheName)] : Object.keys(__cacheStore);
                                    function next(i) {
                                        if (i >= names.length) return Promise.resolve(undefined);
                                        var c = __cacheStore[names[i]];
                                        if (!c) return next(i + 1);
                                        return c.match(request, options).then(function(hit) { return hit !== undefined ? hit : next(i + 1); });
                                    }
                                    return next(0);
                                });
                            }
                        };
                    }

                    // Worker IndexedDB shim (IDBFactory, IDBKeyRange, object stores, indexes, cursors)
                    if (typeof global.indexedDB === 'undefined') {
                        function __idbCmp(a, b) {
                            if (a === b) return 0;
                            function typeRank(v) {
                                if (typeof v === 'number') return 1;
                                if (v instanceof Date) return 2;
                                if (typeof v === 'string') return 3;
                                if (v instanceof ArrayBuffer || ArrayBuffer.isView(v)) return 4;
                                if (Array.isArray(v)) return 5;
                                return 0;
                            }
                            var ra = typeRank(a), rb = typeRank(b);
                            if (ra !== rb) return ra < rb ? -1 : 1;
                            if (a instanceof Date) return a.getTime() < b.getTime() ? -1 : 1;
                            if (Array.isArray(a)) {
                                var min = Math.min(a.length, b.length);
                                for (var i = 0; i < min; i++) {
                                    var c = __idbCmp(a[i], b[i]);
                                    if (c !== 0) return c;
                                }
                                return a.length < b.length ? -1 : (a.length > b.length ? 1 : 0);
                            }
                            return a < b ? -1 : 1;
                        }
                        global.IDBKeyRange = {
                            only: function(v) { return { lower: v, upper: v, lowerOpen: false, upperOpen: false, includes: function(k) { return __idbCmp(k, v) === 0; } }; },
                            lowerBound: function(l, open) { return { lower: l, upper: undefined, lowerOpen: !!open, upperOpen: false, includes: function(k) { var c = __idbCmp(k, l); return open ? c > 0 : c >= 0; } }; },
                            upperBound: function(u, open) { return { lower: undefined, upper: u, lowerOpen: false, upperOpen: !!open, includes: function(k) { var c = __idbCmp(k, u); return open ? c < 0 : c <= 0; } }; },
                            bound: function(l, u, lOpen, uOpen) {
                                return {
                                    lower: l, upper: u, lowerOpen: !!lOpen, upperOpen: !!uOpen,
                                    includes: function(k) {
                                        var cl = __idbCmp(k, l);
                                        var cu = __idbCmp(k, u);
                                        return (lOpen ? cl > 0 : cl >= 0) && (uOpen ? cu < 0 : cu <= 0);
                                    }
                                };
                            }
                        };
                        function __extractPath(obj, keyPath) {
                            if (!obj || typeof obj !== 'object' || !keyPath) return undefined;
                            var parts = String(keyPath).split('.');
                            var cur = obj;
                            for (var i = 0; i < parts.length; i++) {
                                if (cur == null) return undefined;
                                cur = cur[parts[i]];
                            }
                            return cur;
                        }
                        function __setPath(obj, keyPath, val) {
                            if (!obj || typeof obj !== 'object' || !keyPath) return;
                            var parts = String(keyPath).split('.');
                            var cur = obj;
                            for (var i = 0; i < parts.length - 1; i++) {
                                if (typeof cur[parts[i]] !== 'object' || cur[parts[i]] === null) cur[parts[i]] = {};
                                cur = cur[parts[i]];
                            }
                            cur[parts[parts.length - 1]] = val;
                        }
                        function __idbReq(exec) {
                            var req = { result: undefined, error: null, readyState: 'pending', onsuccess: null, onerror: null, source: null, transaction: null };
                            Promise.resolve().then(function() {
                                try {
                                    req.result = exec(req);
                                    req.readyState = 'done';
                                    if (typeof req.onsuccess === 'function') req.onsuccess({ type: 'success', target: req });
                                } catch (e) {
                                    req.error = e;
                                    req.readyState = 'done';
                                    if (typeof req.onerror === 'function') req.onerror({ type: 'error', target: req });
                                }
                            });
                            return req;
                        }
                        function __makeStoreWrapper(storeDef) {
                            function keyMatch(query, k) {
                                if (query === undefined || query === null) return true;
                                if (query && typeof query.includes === 'function') return query.includes(k);
                                return __idbCmp(k, query) === 0;
                            }
                            function wrapIndex(idxDef) {
                                return {
                                    name: idxDef.name,
                                    keyPath: idxDef.keyPath,
                                    get: function(key) {
                                        return __idbReq(function() {
                                            for (var i = 0; i < storeDef.records.length; i++) {
                                                var iv = __extractPath(storeDef.records[i].value, idxDef.keyPath);
                                                if (keyMatch(key, iv)) return global.structuredClone(storeDef.records[i].value);
                                            }
                                            return undefined;
                                        });
                                    },
                                    getAll: function(query, count) {
                                        return __idbReq(function() {
                                            var out = [];
                                            for (var i = 0; i < storeDef.records.length; i++) {
                                                var iv = __extractPath(storeDef.records[i].value, idxDef.keyPath);
                                                if (keyMatch(query, iv)) {
                                                    out.push(global.structuredClone(storeDef.records[i].value));
                                                    if (count && out.length >= count) break;
                                                }
                                            }
                                            return out;
                                        });
                                    },
                                    getAllKeys: function(query, count) {
                                        return __idbReq(function() {
                                            var out = [];
                                            for (var i = 0; i < storeDef.records.length; i++) {
                                                var iv = __extractPath(storeDef.records[i].value, idxDef.keyPath);
                                                if (keyMatch(query, iv)) {
                                                    out.push(storeDef.records[i].key);
                                                    if (count && out.length >= count) break;
                                                }
                                            }
                                            return out;
                                        });
                                    }
                                };
                            }
                            return {
                                name: storeDef.name,
                                keyPath: storeDef.keyPath,
                                autoIncrement: storeDef.autoIncrement,
                                indexNames: Object.keys(storeDef.indexes),
                                createIndex: function(name, keyPath, opts) {
                                    storeDef.indexes[name] = { name: name, keyPath: keyPath, unique: !!(opts && opts.unique) };
                                    return wrapIndex(storeDef.indexes[name]);
                                },
                                deleteIndex: function(name) { delete storeDef.indexes[name]; },
                                index: function(name) {
                                    var def = storeDef.indexes[name];
                                    if (!def) throw new global.DOMException('Index not found: ' + name, 'NotFoundError');
                                    return wrapIndex(def);
                                },
                                put: function(value, explicitKey) {
                                    return __idbReq(function() {
                                        var copy = global.structuredClone(value);
                                        var k = explicitKey !== undefined ? explicitKey : (storeDef.keyPath ? __extractPath(copy, storeDef.keyPath) : undefined);
                                        if (k === undefined && storeDef.autoIncrement) {
                                            k = ++storeDef.nextId;
                                            if (storeDef.keyPath && copy && typeof copy === 'object') __setPath(copy, storeDef.keyPath, k);
                                        }
                                        for (var i = 0; i < storeDef.records.length; i++) {
                                            if (__idbCmp(storeDef.records[i].key, k) === 0) {
                                                storeDef.records[i].value = copy;
                                                return k;
                                            }
                                        }
                                        storeDef.records.push({ key: k, value: copy });
                                        return k;
                                    });
                                },
                                add: function(value, explicitKey) { return this.put(value, explicitKey); },
                                get: function(key) {
                                    return __idbReq(function() {
                                        for (var i = 0; i < storeDef.records.length; i++) {
                                            if (keyMatch(key, storeDef.records[i].key)) return global.structuredClone(storeDef.records[i].value);
                                        }
                                        return undefined;
                                    });
                                },
                                getKey: function(key) {
                                    return __idbReq(function() {
                                        for (var i = 0; i < storeDef.records.length; i++) {
                                            if (keyMatch(key, storeDef.records[i].key)) return storeDef.records[i].key;
                                        }
                                        return undefined;
                                    });
                                },
                                getAll: function(query, count) {
                                    return __idbReq(function() {
                                        var out = [];
                                        for (var i = 0; i < storeDef.records.length; i++) {
                                            if (keyMatch(query, storeDef.records[i].key)) {
                                                out.push(global.structuredClone(storeDef.records[i].value));
                                                if (count && out.length >= count) break;
                                            }
                                        }
                                        return out;
                                    });
                                },
                                getAllKeys: function(query, count) {
                                    return __idbReq(function() {
                                        var out = [];
                                        for (var i = 0; i < storeDef.records.length; i++) {
                                            if (keyMatch(query, storeDef.records[i].key)) {
                                                out.push(storeDef.records[i].key);
                                                if (count && out.length >= count) break;
                                            }
                                        }
                                        return out;
                                    });
                                },
                                count: function(query) {
                                    return __idbReq(function() {
                                        var c = 0;
                                        for (var i = 0; i < storeDef.records.length; i++) if (keyMatch(query, storeDef.records[i].key)) c++;
                                        return c;
                                    });
                                },
                                delete: function(key) {
                                    return __idbReq(function() {
                                        storeDef.records = storeDef.records.filter(function(r) { return !keyMatch(key, r.key); });
                                    });
                                },
                                clear: function() {
                                    return __idbReq(function() { storeDef.records = []; });
                                },
                                openCursor: function(query, direction) {
                                    var matches = storeDef.records.filter(function(r) { return keyMatch(query, r.key); });
                                    if (direction === 'prev' || direction === 'prevunique') matches.reverse();
                                    var idx = 0;
                                    var req = { result: null, onsuccess: null, onerror: null };
                                    function emitNext() {
                                        Promise.resolve().then(function() {
                                            if (idx >= matches.length) {
                                                req.result = null;
                                            } else {
                                                var rec = matches[idx];
                                                req.result = {
                                                    key: rec.key,
                                                    primaryKey: rec.key,
                                                    value: global.structuredClone(rec.value),
                                                    continue: function() { idx++; emitNext(); }
                                                };
                                            }
                                            if (typeof req.onsuccess === 'function') req.onsuccess({ type: 'success', target: req });
                                        });
                                    }
                                    emitNext();
                                    return req;
                                }
                            };
                        }
                        var __idbDatabases = {};
                        var __idbHydratePromise = null;
                        var __idbPersistTimer = null;
                        function __hydrateIdb() {
                            if (__idbHydratePromise) return __idbHydratePromise;
                            __idbHydratePromise = __callHost('storage.local.get', [['__orion_idb_v1']]).then(function(res) {
                                var saved = res && res.__orion_idb_v1;
                                if (saved && typeof saved === 'object') {
                                    Object.keys(saved).forEach(function(n) {
                                        if (!__idbDatabases[n]) __idbDatabases[n] = saved[n];
                                    });
                                }
                            }).catch(function() {});
                            return __idbHydratePromise;
                        }
                        function __scheduleIdbPersist() {
                            if (__idbPersistTimer) return;
                            __idbPersistTimer = global.setTimeout(function() {
                                __idbPersistTimer = null;
                                __callHost('storage.local.set', [{ __orion_idb_v1: __idbDatabases }]).catch(function() {});
                            }, 250);
                        }
                        global.indexedDB = {
                            cmp: __idbCmp,
                            databases: function() {
                                return __hydrateIdb().then(function() {
                                    return Object.keys(__idbDatabases).map(function(n) {
                                        return { name: n, version: __idbDatabases[n].version };
                                    });
                                });
                            },
                            deleteDatabase: function(name) {
                                var k = String(name || '');
                                return __idbReq(function() {
                                    delete __idbDatabases[k];
                                    __scheduleIdbPersist();
                                });
                            },
                            open: function(name, version) {
                                var dbName = String(name || '');
                                var reqVer = version !== undefined ? Number(version) : undefined;
                                var req = { result: null, error: null, onupgradeneeded: null, onsuccess: null, onerror: null, onblocked: null, transaction: null };
                                __hydrateIdb().then(function() {
                                    try {
                                        var existing = __idbDatabases[dbName];
                                        var oldVer = existing ? existing.version : 0;
                                        var targetVer = reqVer !== undefined ? reqVer : (existing ? existing.version : 1);
                                        var dbState = existing || { name: dbName, version: targetVer, stores: {} };
                                        var dbObj = {
                                            name: dbName,
                                            version: targetVer,
                                            get objectStoreNames() { return Object.keys(dbState.stores); },
                                            createObjectStore: function(sName, opts) {
                                                var def = {
                                                    name: String(sName),
                                                    keyPath: opts && opts.keyPath ? opts.keyPath : null,
                                                    autoIncrement: !!(opts && opts.autoIncrement),
                                                    nextId: 0,
                                                    indexes: {},
                                                    records: []
                                                };
                                                dbState.stores[def.name] = def;
                                                return __makeStoreWrapper(def);
                                            },
                                            deleteObjectStore: function(sName) { delete dbState.stores[String(sName)]; },
                                            transaction: function(storeNames, mode) {
                                                var names = Array.isArray(storeNames) ? storeNames : [storeNames];
                                                var tx = {
                                                    mode: mode || 'readonly',
                                                    db: dbObj,
                                                    objectStoreNames: names,
                                                    oncomplete: null,
                                                    onerror: null,
                                                    onabort: null,
                                                    abort: function() { if (typeof tx.onabort === 'function') tx.onabort({ type: 'abort', target: tx }); },
                                                    objectStore: function(sName) {
                                                        var def = dbState.stores[String(sName)];
                                                        if (!def) throw new global.DOMException('ObjectStore not found: ' + sName, 'NotFoundError');
                                                        return __makeStoreWrapper(def);
                                                    }
                                                };
                                                global.setTimeout(function() {
                                                    if ((mode || 'readonly') !== 'readonly') __scheduleIdbPersist();
                                                    if (typeof tx.oncomplete === 'function') tx.oncomplete({ type: 'complete', target: tx });
                                                }, 0);
                                                return tx;
                                            },
                                            close: function() {}
                                        };
                                        dbState.version = targetVer;
                                        __idbDatabases[dbName] = dbState;
                                        req.result = dbObj;
                                        if (targetVer > oldVer && typeof req.onupgradeneeded === 'function') {
                                            req.transaction = dbObj.transaction(Object.keys(dbState.stores), 'versionchange');
                                            req.onupgradeneeded({ type: 'upgradeneeded', target: req, oldVersion: oldVer, newVersion: targetVer });
                                        }
                                        if (typeof req.onsuccess === 'function') req.onsuccess({ type: 'success', target: req });
                                    } catch (e) {
                                        req.error = e;
                                        if (typeof req.onerror === 'function') req.onerror({ type: 'error', target: req });
                                    }
                                });
                                return req;
                            }
                        };
                    }

                    // 9b. Forward-compatible namespace shim. Explicitly implemented APIs
                    // remain authoritative; unknown Chrome namespaces/methods are routed
                    // to the host instead of failing with 'undefined is not a function'.
                    // Events are registered lazily with the same host event registry used
                    // by the explicit namespace definitions above.
                    function __dynamicNamespace(path) {
                        var callable = function() {
                            return __callHost(path, Array.prototype.slice.call(arguments));
                        };
                        if (typeof Proxy !== 'undefined') {
                            return new Proxy(callable, {
                                get: function(target, prop) {
                                    if (prop === 'then' || prop === 'catch' || prop === 'finally') return undefined;
                                    if (typeof prop !== 'string') return target[prop];
                                    if (/^on[A-Z]/.test(prop)) return __createEvent(path + '.' + prop);
                                    return __dynamicNamespace(path + '.' + prop);
                                },
                                apply: function(target, thisArg, args) {
                                    return __callHost(path, args);
                                }
                            });
                        }
                        return callable;
                    }
                    if (typeof Proxy !== 'undefined') {
                        global.chrome = new Proxy(global.chrome, {
                            get: function(target, prop) {
                                if (prop in target || typeof prop !== 'string') return target[prop];
                                if (/^on[A-Z]/.test(prop)) return __createEvent(prop);
                                return __dynamicNamespace(prop);
                            }
                        });
                        global.browser = global.chrome;
                    }

                    // 10. importScripts implementation
                    // This primitive is synchronous by design. The native callback evaluates each
                    // script in-order in the same isolate/context before returning to JavaScript.
                    global.importScripts = function() {
                        return __orionNativeImportScripts.apply(global, arguments);
                    };

                    // 11. Event Dispatcher
                    global.__orionDispatchEvent = function(eventName, payloadJson) {
                        var payload = null;
                        if (typeof payloadJson === 'string') {
                            if (payloadJson.length > 0) {
                                try { payload = JSON.parse(payloadJson); } catch (e) { payload = payloadJson; }
                            }
                        } else if (payloadJson !== undefined && payloadJson !== null) {
                            payload = payloadJson;
                        }

                        if (eventName === 'runtime.onMessage' || eventName === 'onMessage') {
                            var message = (payload && payload.message !== undefined) ? payload.message : payload;
                            var sender = (payload && payload.sender) ? payload.sender : { id: global.chrome.runtime.id };
                            var callbackId = (payload && payload.callbackId) ? payload.callbackId : (payload ? payload.messageId : null);
                            var keepaliveHandle = callbackId || ('msg_' + Date.now());
                            var responseSent = false;
                            var sendResponse = function(response) {
                                if (responseSent) return;
                                responseSent = true;
                                __callHost('runtime.sendResponse', [payload ? payload.messageId : null, callbackId, response]);
                                __callHost('runtime.keepalive', ['endMessageResponse', keepaliveHandle]);
                            };

                            var asyncExpected = global.chrome.runtime.onMessage._dispatch(message, sender, sendResponse);
                            if (asyncExpected) {
                                __callHost('runtime.keepalive', ['startMessageResponse', keepaliveHandle, 'onMessageAsync']);
                            } else if (callbackId && !responseSent && global.chrome.runtime.onMessage.hasListeners()) {
                                sendResponse(null);
                            }
                            return asyncExpected;
                        }

                        if (eventName === 'runtime.onConnect' || eventName === 'onConnect') {
                            var channelId = (payload && payload.channelId) ? payload.channelId : ('ch_' + Date.now());
                            var portName = (payload && payload.name) ? payload.name : '';
                            var sender = (payload && payload.sender) ? payload.sender : { id: global.chrome.runtime.id };
                            var port = new Port(channelId, portName, sender);
                            __activePorts[channelId] = port;
                            return global.chrome.runtime.onConnect._dispatch(port);
                        }

                        if (eventName === 'port.onMessage') {
                            var chId = payload ? payload.channelId : null;
                            var port = chId ? __activePorts[chId] : null;
                            if (port) {
                                var msg = (payload && payload.message !== undefined) ? payload.message : payload;
                                return port.onMessage._dispatch(msg, port);
                            }
                            return false;
                        }

                        if (eventName === 'port.onDisconnect') {
                            var chId = payload ? payload.channelId : null;
                            var port = chId ? __activePorts[chId] : null;
                            if (port) {
                                delete __activePorts[chId];
                                return port.onDisconnect._dispatch(port);
                            }
                            return false;
                        }

                        if (eventName === 'install') {
                            var installEvt = new ExtendableEvent('install');
                            var installListeners = __workerListeners['install'] || [];
                            var installHandled = false;
                            for (var ii = 0; ii < installListeners.length; ii++) {
                                try { installListeners[ii](installEvt); installHandled = true; } catch (e) { console.error(e); }
                            }
                            return installHandled;
                        }

                        if (eventName === 'runtime.onInstalled' || eventName === 'onInstalled') {
                            var details = payload || { reason: 'install' };
                            if (typeof details === 'object' && !details.waitUntil) {
                                var extEvt = new ExtendableEvent('runtime.onInstalled');
                                details.waitUntil = extEvt.waitUntil;
                            }
                            return global.chrome.runtime.onInstalled._dispatch(details);
                        }

                        if (eventName === 'activate') {
                            var activateEvt = new ExtendableEvent('activate');
                            var activateListeners = __workerListeners['activate'] || [];
                            var activateHandled = false;
                            for (var ai = 0; ai < activateListeners.length; ai++) {
                                try { activateListeners[ai](activateEvt); activateHandled = true; } catch (e) { console.error(e); }
                            }
                            return activateHandled;
                        }

                        if (eventName === 'runtime.onStartup' || eventName === 'onStartup') {
                            return global.chrome.runtime.onStartup._dispatch();
                        }

                        if (eventName === 'runtime.onSuspend') {
                            return global.chrome.runtime.onSuspend._dispatch();
                        }

                        if (eventName === 'runtime.onSuspendCanceled') {
                            return global.chrome.runtime.onSuspendCanceled._dispatch();
                        }

                        if (eventName === 'storage.onChanged' || eventName === 'onChanged') {
                            var changes = payload ? (payload.changes || payload) : {};
                            var areaName = payload ? (payload.areaName || 'local') : 'local';
                            var areaHandled = false;
                            var areaObj = global.chrome && global.chrome.storage && global.chrome.storage[areaName];
                            if (areaObj && areaObj.onChanged) {
                                areaHandled = areaObj.onChanged._dispatch(changes) || areaHandled;
                            }
                            return global.chrome.storage.onChanged._dispatch(changes, areaName) || areaHandled;
                        }

                        if (eventName === 'alarms.onAlarm' || eventName === 'onAlarm') {
                            if (payload && typeof payload === 'object' && !payload.waitUntil) {
                                var extEvt = new ExtendableEvent('onAlarm');
                                payload.waitUntil = extEvt.waitUntil;
                            }
                            return global.chrome.alarms.onAlarm._dispatch(payload || {});
                        }

                        if (eventName === 'tabs.onUpdated') {
                            return global.chrome.tabs.onUpdated._dispatch(payload ? payload.tabId : 0, payload ? payload.changeInfo : {}, payload ? payload.tab : {});
                        }

                        if (eventName === 'tabs.onCreated') {
                            return global.chrome.tabs.onCreated._dispatch(payload ? payload.tab : {});
                        }

                        if (eventName === 'tabs.onRemoved') {
                            return global.chrome.tabs.onRemoved._dispatch(payload ? payload.tabId : 0, payload ? payload.removeInfo : {});
                        }

                        if (eventName === 'tabs.onActivated') {
                            return global.chrome.tabs.onActivated._dispatch(payload || {});
                        }

                        if (eventName === 'action.onClicked') {
                            return global.chrome.action.onClicked._dispatch(payload ? payload.tab : {});
                        }

                        // Generic Chrome event objects (history, downloads, bookmarks,
                        // permissions, webRequest, notifications, commands, etc.). Each
                        // dynamically created event is cached by its full API path, so the
                        // object received by addListener() is the same object dispatched here.
                        var dynamicEvent = __eventObjects[eventName];
                        if (dynamicEvent) {
                            var dynamicPayload = payload || {};
                            if (dynamicPayload && Array.isArray(dynamicPayload.args)) {
                                return dynamicEvent._dispatch.apply(null, dynamicPayload.args);
                            }
                            // Match the most common WebExtension event signatures while
                            // retaining a safe generic fallback for forward-compatible APIs.
                            if (eventName === 'history.onVisited') {
                                return dynamicEvent._dispatch(dynamicPayload.historyItem || dynamicPayload);
                            }
                            if (eventName === 'history.onVisitRemoved') {
                                return dynamicEvent._dispatch(dynamicPayload.removed || dynamicPayload);
                            }
                            if (eventName === 'downloads.onCreated' || eventName === 'downloads.onChanged' || eventName === 'downloads.onErased') {
                                return dynamicEvent._dispatch(dynamicPayload.downloadItem || dynamicPayload.downloadDelta || dynamicPayload.downloadId || dynamicPayload);
                            }
                            if (eventName.indexOf('bookmarks.') === 0) {
                                return dynamicEvent._dispatch(dynamicPayload.bookmark || dynamicPayload);
                            }
                            if (eventName.indexOf('permissions.') === 0) {
                                return dynamicEvent._dispatch(dynamicPayload.permissions || dynamicPayload);
                            }
                            if (eventName.indexOf('webRequest.') === 0 || eventName.indexOf('webNavigation.') === 0) {
                                return dynamicEvent._dispatch(dynamicPayload.details || dynamicPayload);
                            }
                            if (eventName === 'commands.onCommand') {
                                return dynamicEvent._dispatch(dynamicPayload.command || dynamicPayload.name || dynamicPayload);
                            }
                            return dynamicEvent._dispatch(dynamicPayload);
                        }

                        // Generic DOM / worker event listeners fallback
                        if (__workerListeners[eventName] && __workerListeners[eventName].length > 0) {
                            var evt = new ExtendableEvent(eventName);
                            var listeners = __workerListeners[eventName];
                            for (var i = 0; i < listeners.length; i++) {
                                try { listeners[i](evt); } catch (e) { console.error(e); }
                            }
                            return true;
                        }

                        return false;
                    };
                })(this);
            """.trimIndent()
        }
}
