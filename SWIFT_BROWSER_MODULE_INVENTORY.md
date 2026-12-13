# Swift Browser — Complete Multi-Module Inventory

**Project Root:** `/data/user/0/ai.antigem/files/home/.gemini/antigravity-cli/scratch/Devtool` (`rootProject.name = "SwiftBrowser"`)  
**Total Verified Gradle Modules:** **41** (verified directly from `settings.gradle.kts` and all `*/build.gradle.kts`)

---

## 1. Gradle Module Registry (41 Modules)

| # | Gradle Module | Android Namespace / Package | Source Files (`src/main`) | Unit/Test Files (`src/test*`) | Real Verified Ownership & Purpose |
|---|---|---|---|---|---|
| 1 | `:app` | `com.swift.browser` (`applicationId = "com.swift.browser"`) | 13 | 6 | Application shell (`BrowserApplication`), `MainActivity`, native C++ bridge (`NativeCompatibilityScorer.cpp`, `NativeDesktopModeEngine.cpp`, `NativeUrlRewriteEngine.cpp`, `NativeViewportEngine.cpp`, `native-media-bridge.cpp`, `native_hardware_core.cpp`), splash orchestration, permission/MediaProjection launcher hooks, app theme, and manifest wiring all 40 library modules. |
| 2 | `:browser-engine` | `com.swift.browser.browserengine` (+ `com.swift.browser.data`) | 86 | 14 | Primary browser UI & WebView runtime host (`BrowserScreen.kt`, `NewTabScreen.kt`, `WebContextMenuBottomSheet.kt`, `BrowserDialogs.kt`), ViewModel (`BrowserViewModel` in `BrowserModels.kt`), WebView creation/client host (`BrowserWebView.kt`, `BrowserWebViewController.kt`, `BrowserWebViewSettings.kt`, `WebViewConfigurator.kt`, `WebViewCoreCallbackEngine.kt`, `WebResourceInterceptionCoordinator.kt`), compatibility/navigation (`BrowserNavigationApi`/`BrowserNavigationEngine`, `SwiftCompatibilityEngine`), pooling (`WebViewPool`, `TabPoolManager`, `TabMemoryManager`), Room DB (`BrowserDatabase`), and micro-kernel wrapper facades (`BrowserCoreManager`, `BrowserEngine`). |
| 3 | `:tab-engine` | `com.swift.browser.tabengine` | 32 | 3 | Authoritative tab state & WebView lifetime owner (`TabEngineApi`, `TabEngineProvider`, `TabEngine`, `TabGroupEngine`, `TabModel`, `TabGroupModel`, `TabRepository`, `SessionRestoreManager`, `SessionManager`, `TabSnapshotEngine`, `TabFreezeManager`, `TabResumeManager`, `CrashRecoveryManager`, `MemoryManager`, `ScrollChromeController`, `WebViewStateManager`, tab switcher UI). |
| 4 | `:adblock-rust-engine` | `com.swift.browser.adblockrustengine` | 10 | 1 | Production ad/tracker/popup/scriptlet/cosmetic Shield engine (`BraveAdBlockEngine`, Rust JNI bridge `BraveAdBlockNativeBridge`, `AdBlockWebViewHook`, `AdBlockDomScripts`, `BraveUrlPrivacyCleaner`, `FilterListRegistry`, `AdBlockShieldBottomSheet`, `AdBlockDashboardScreen`, `AdBlockShieldActivity`, plus `scriptlets_bundle.js` + EasyList/uBO/Brave filter assets). |
| 5 | `:search-engine` | `com.swift.browser.searchengine` | 8 | 1 | Omnibox URL parsing & search query formulation (`SearchEngine`, `SearchEngineImpl`, `SearchSuggestionsProvider`), voice search (`VoiceAssistantEngine`, `SpeechRecognitionManager`), and `SearchFocusedOverlay`. |
| 6 | `:ui-core` | `com.swift.browser.uicore` | 2 | 0 | Thin UI theme/header component wrapper (`ThemeMode.kt`, `UiCoreComponents.kt`) depending on `:browser-engine`. |
| 7 | `:database-core` | `com.swift.browser.databasecore` | 2 | 0 | Shared singleton `PreferenceManager` (`SharedPreferences` + reactive theme/biometric StateFlows) and `DatabaseCore`. |
| 8 | `:network-core` | `com.swift.browser.networkcore` | 2 | 0 | Low-level shared `NetworkCore` HTTP utilities & `WebRtcNetworkMonitor`. |
| 9 | `:analytics-core` | `com.swift.browser.analyticscore` | 14 | 2 | Navigation timing, diagnostic trace logging, startup stage tracking (`StartupTracker`), and private-aware `AnalyticsCore`. |
| 10 | `:network-stats-engine` | `com.swift.browser.networkstatsengine` | 4 | 0 | Engine trace store (`TraceRepository`, `TraceModels`), WebRTC diagnostics, and `NetworkStatsEngineActivity`. |
| 11 | `:security-engine` | `com.swift.browser.securityengine` | 24 | 1 | HTTPS/SSL warning state & whitelist (`SwiftSecurityEngine`, `SslWarningState`), SafeBrowsing/Threat/Malware scan engines, subresource safety policy (`SecurityEngineProvider`), and `SecurityCenterScreen`. |
| 12 | `:permission-engine` | `com.swift.browser.permissionengine` | 62 | 1 | Centralized website permission, geolocation, fullscreen, WebRTC camera/mic, and Android runtime permission broker (`PermissionEngineApi`, `AndroidRuntimePermissionManager`, `CapabilityBroker`, `PermissionPromptDialog`). |
| 13 | `:privacy-shield-engine` | `com.swift.browser.privacyshieldengine` | 1 | 0 | Minimal activity stub (`PrivacyShieldEngineActivity`) — actual Shield blocking, per-site toggles, and UI sheets live in `:adblock-rust-engine` and `:security-engine`. |
| 14 | `:private-mode-engine` | `com.swift.browser.privatemode` | 13 | 0 | Multi-session Incognito profile/cookie/storage isolation (`PrivateModeEngineApi`, `PrivateModeEngineImpl`, `PrivateModeEngineProvider`), biometric lock (`PrivateBiometricAuthManager`), and WebView private profile configuration. |
| 15 | `:private-storage-engine` | `com.swift.browser.privatestorage` | 2 | 1 | Ephemeral private WebView profile & storage helpers (`PrivateStorageEngine`, `PrivateStorageProfileProvider`). |
| 16 | `:cookie-engine` | `com.swift.browser.cookieengine` | 2 | 1 | CookieManager setup, third-party cookie policy enforcement, flush/cleanup (`CookieEngine`, `CookieEngineApi`). |
| 17 | `:desktop-engine` | `com.swift.browser.desktopengine` | 35 | 1 | Per-domain Desktop/Mobile User-Agent, viewport injection, C++ native policy/state (`DesktopEngineProvider`, `WebViewDesktopBridge`). |
| 18 | `:developer-tools-engine` | `com.swift.browser.developertoolsengine` | 5 | 0 | Opt-in CDP debugging bridge & docked/fullscreen DevTools UI (`DeveloperToolsEngine`, `DeveloperToolsPanel`, `CDPBridge`, `DevToolsServer`). |
| 19 | `:extension-engine` | `com.swift.browser.extensionengine` | 217 | 38 | Chromium-compatible extension runtime: MV2/MV3 manifest loader, CRX3 verifier, WebRequest/DNR interception, tabs/windows/tabGroups/contextMenus/omnibox/cookies/scripting/service-worker adapters, extension UI dialogs/side panel/store. |
| 20 | `:extension-v8-runtime` | `com.swift.browser.extensionv8` | 144 | 3 | C++/V8/Chromium isolate headers & native runtime wrapper backing extension service workers. |
| 21 | `:download-engine` | `com.swift.browser.downloadengine` | 12 | 1 | Multi-threaded HTTP downloader, queue/worker/scheduler, Room `DownloadDatabase`, and `nativedownloadengine` package (`NativeDownloadEngine.kt`). |
| 22 | `:download-ui-engine` | `com.swift.browser.downloaduiengine` | 7 | 0 | Downloads manager & built-in file viewers (PDF, archive, image, text). |
| 23 | `:bookmark-engine` | `com.swift.browser.bookmarkengine` | 4 | 0 | Room `BookmarkDatabase`, `BookmarkEngine`, `BookmarkEngineApi`, and `BookmarksOverlay`. |
| 24 | `:history-engine` | `com.swift.browser.historyengine` | 3 | 1 | Private-context-aware Room history DB (`HistoryEngine`, `HistoryRepository`) and `HistoryOverlay`. |
| 25 | `:reader-engine` | `com.swift.browser.readerengine` | 5 | 0 | Article DOM extraction & customized reader UI (`ReaderEngine`, `ReaderModeScreen`). |
| 26 | `:translate-engine` | `com.swift.browser.translateengine` | 33 | 1 | In-page DOM translation extractor/replacer + `GoogleTranslateBridge`. |
| 27 | `:ai-engine` | `com.swift.browser.aiengine` | 22 | 0 | Multi-provider AI assistant, page summarizer, model router, and local cache DB. |
| 28 | `:news-engine` | `com.swift.browser.newsengine` | 8 | 1 | RSS feed parser & NTP Discover news feed UI (`NewsEngine`, `NewsUiState`, `NewsSection`). |
| 29 | `:audio-engine` | `com.swift.browser.audioengine` | 29 | 2 | Offline music player, online WebView music player (`OnlineMusicWebViewManager`), WebView background media controller (`WebMediaPlaybackController`), OS AudioFocus coordinator (`AudioSessionEngine`), and `AudioPlaybackService`. |
| 30 | `:video-engine` | `com.swift.browser.videoengine` | 68 | 2 | Local video player (`LocalVideoEngine`, `VideoPlayerEngine`), fullscreen `WebChromeClient` custom view manager (`VideoEngineApi`, `FullscreenVideoManager`), HLS/extraction, and watch history. |
| 31 | `:image-engine` | `com.swift.browser.imageengine` | 3 | 0 | Standalone image viewer activity & component. |
| 32 | `:notification-engine` | `com.swift.browser.notificationengine` | 23 | 1 | Web Notification JS polyfill/bridge (`AndroidNotificationBridge`), notification channels, media controls notification integration (`NotificationEngine`), and foreground services. |
| 33 | `:password-engine` | `com.swift.browser.passwordengine` | 16 | 1 | Encrypted credential storage, Room `PasswordDatabase`, autofill engine, and `PasswordManagerScreen`. |
| 34 | `:settings-engine` | `com.swift.browser.settingsengine` | 4 | 0 | Settings persistence (`SettingsEngine`) & Jetpack Compose settings UI (`AdvancedSettingsScreens`, including link to `AdBlockShieldActivity`), `AdvancedSettingsActivity`. |
| 35 | `:vpn-engine` | `com.swift.browser.vpnengine` | 30 | 0 | Built-in VPN adapters (WireGuard/OpenVPN/provider abstractions), state & UI (`VpnEngineProvider`, `VpnEngineActivity`). |
| 36 | `:web-studio` | `com.swift.browser.webstudio` | 29 | 0 | Built-in mobile code editor / web IDE (`WebStudioEngineApi`, `WebStudioScreen`, `TabStateManager`). |
| 37 | `:backup-engine` | `com.swift.browser.backupengine` | 1 | 0 | Backup/restore helper (`BackupEngine`). |
| 38 | `:antivirus-engine` | `com.swift.browser.antivirusengine` | 1 | 0 | Stub activity (`AntivirusActivity`). |
| 39 | `:battery-saver-engine` | `com.swift.browser.batterysaverengine` | 1 | 0 | Stub activity (`BatterySaverEngineActivity`). |
| 40 | `:data-saver-engine` | `com.swift.browser.datasaverengine` | 1 | 0 | Stub activity (`DataSaverActivity`). |
| 41 | `:weather-engine` | `com.swift.browser.weatherengine` | 1 | 0 | Stub activity (`WeatherActivity`). |

---

## 2. Prompt Hint Reconciliation, Legacy Facades & Duplicate Implementations

1. **Hint-to-Actual Module Mapping**:
   - Prompt hint `adblock-engine` -> actual Gradle module is `:adblock-rust-engine` (Rust-backed native engine + UI).
   - Prompt hint `native-network-engine` -> does **not** exist as a Gradle module; native components reside in `:app` (`app/src/main/cpp/`), `:adblock-rust-engine`, `:desktop-engine`, `:extension-engine`, and `:extension-v8-runtime`.
   - Prompt hint `native-download-engine` -> package `com.swift.browser.nativedownloadengine` inside `:download-engine`, not a separate Gradle module.
   - Prompt hint `media-engine` -> split across `:audio-engine`, `:video-engine`, and `:image-engine`.
   - Prompt hint `privacy-shield-engine` -> exists only as a 15-line stub (`PrivacyShieldEngineActivity.kt`); real shield state, per-site toggles, counters, and bottom sheet live inside `:adblock-rust-engine` (`BraveAdBlockEngine`, `AdBlockShieldBottomSheet`).
2. **Legacy / Wrapper Overlap Identified Inside `:browser-engine` vs `:tab-engine`**:
   - **Tab creation & WebView tracking duplication**: `:browser-engine` contains legacy micro-kernel objects (`BrowserCoreManager`, `BrowserEngine`, `TabPoolManager`, `WebViewPool`) alongside the real production state holder `:tab-engine`'s `TabEngine`. `TabEngine` holds the canonical `StateFlow<List<TabGroupModel>>`, `activeTabId`, and `webViewMap`; `BrowserCoreManager.createTab` only records telemetry in `TraceRepository` and is **not** connected to `TabEngine` tabs.
   - **Context menu & legacy overload overlap**: `BrowserModels.kt` retains both `showContextMenu(url, isImage, ...)` (writing into `ContextMenuState.url`) and `showContextMenuState(state: ContextMenuState)`. `ContextMenuState` in `browser-engine/ContextMenuState.kt` attempted backwards compatibility by defining `val url: String = pageUrl.ifBlank { linkUrl ?: "" }`, which inverted precedence and caused page URLs to shadow clicked `linkUrl`s.
   - **AdBlock UI overlap**: Top toolbar in `BrowserScreen.kt` rendered `brave_adblock_shield_btn`, duplicating the Overflow Menu entry `"Brave AdBlock (...)"`, `NewTabScreen` menu `"Brave AdBlock Rust (...)"`, and Settings -> Privacy & Security -> `"Brave AdBlock Rust Engine"`.
   - **WebView configuration duplication**: Both `WebViewConfigurator.configure` (`javaScriptCanOpenWindowsAutomatically = true`) and `BrowserWebViewSettings.applySettings` (`javaScriptCanOpenWindowsAutomatically = false`, `setSupportMultipleWindows(true)`) write overlapping WebSettings inside `:browser-engine` in sequence (`BrowserWebViewSettings` calls `WebViewConfigurator.configure` first, then overrides settings).
   - **Editor tab collision**: `:web-studio` defines `TabStateManager.createTab` independently for code editor tabs — unrelated to browser navigation tabs in `:tab-engine`.
