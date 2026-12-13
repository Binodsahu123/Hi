# Swift Browser — Cross-Module Regression & Verification Plan

---

## 1. Automated Module Unit & Robolectric Tests

All automated verification executes offline via Gradle in the Ubuntu PRoot toolchain (`ANDROID_HOME=/opt/android-sdk`).

### A. Bug A Automated Test Suite (`browser-engine`)
- **`ContextMenuAndPopupNavigationTest.kt`** (Robolectric + JUnit4):
  1. `ContextMenuState` resolution when both `pageUrl` and `linkUrl` are provided: `url` resolves strictly to `linkUrl`, NOT `pageUrl`.
  2. Legacy `showContextMenu(url, isImage, ...)` preserves supplied URL when `linkUrl` is null.
  3. Incognito propagation: `BrowserViewModel.addNewTab(linkUrl)` when active tab is Incognito opens the new tab in Incognito mode with `parentTabId` linked; normal active tab opens normal tab.
  4. `openInNewTabInGroup(linkUrl, parentTabId)` attaches the new tab to parent's group (or creates group) with target `linkUrl`.
  5. Anchor DOM extraction JS snippet validates nested `<span>`/`<img>` inside `<a href>` resolves absolute `.href`.

### B. Bug B Automated Test Suite (`browser-engine`, `tab-engine`, `adblock-rust-engine`)
- **`TabEngineTest.kt` / `PrivateTabEngineTest.kt` (`tab-engine`)**:
  1. `createTab(..., parentTabId = openerId)` persists `parentTabId`, preserves Incognito isolation, updates `activeTabId`, and `closeTab` switches back cleanly.
- **`AdBlockEngineTest.kt` (`adblock-rust-engine`)**:
  1. `AdBlockWebViewHook.registerOpenerUrl` associates real tab ID with opener domain.
  2. `AdBlockDomScripts.buildDocumentStartGuardScript` includes trusted click capture + `window.open` guard + preserves existing scriptlet checks.
- **`ContextMenuAndPopupNavigationTest.kt` (`browser-engine`)**:
  1. `WebViewCoreCallbackEngine.onCreateWindow` with `isUserGesture = true` and `WebView.HitTestResult.UNKNOWN_TYPE` (simulating nested `<a target="_blank"><span>` or `<form target="_blank">`) is **not** falsely blocked and creates a non-null `WebView` assigned to `WebViewTransport` + registers opener URL under the actual new `tabId`.
  2. Unsolicited popup (`isUserGesture = false`) while Shield active IS blocked and increments blocked count.
  3. `WebViewCoreCallbackEngine.onPageStarted` receiving `"about:blank"` for a popup tab (`parentTabId != null`) keeps `"about:blank"` and does **not** rewrite URL to `"swift://newtab"`.
  4. Popup UI helper (`shouldRenderNewTabScreen(tab, hasWebView)`): returns `false` for popup tabs (`parentTabId != null` or attached WebView at `"about:blank"`) and `true` for normal/incognito `"swift://newtab"` tabs.

### C. Bug C Automated Verification (`browser-engine`, `adblock-rust-engine`, `settings-engine`)
  1. Verify Top Toolbar test tag `"brave_adblock_shield_btn"` is completely removed from `BrowserScreen.kt` toolbar composition.
  2. Verify Overflow Menu `"Brave AdBlock (${cnt} blocked)"` item and `AdBlockShieldBottomSheet` + `BraveAdBlockEngine` tab counter flow remain active and tested.

### D. Track 1 Audio Focus & Background Media Tests (Preserved & Re-Verified)
- `AudioFocusCoordinatorTest` (`:audio-engine:testDebugUnitTest`)
- `VideoAudioFocusTest` (`:video-engine:testDebugUnitTest`)
- `BackgroundAudioFocusJsTest` (`:browser-engine:testDebugUnitTest`)

---

## 2. Ten-Area Cross-Module Regression Checklist

| # | Area / Module | Regression Verification | Verification Method |
|---|---|---|---|
| 1 | Download Engine (`:download-engine`, `:download-ui-engine`) | "Download link" from long-press passes resolved `linkUrl` (not `pageUrl`) to `viewModel.downloadActiveFile(url)`. | Source audit + `:download-engine:testDebugUnitTest` + compilation check |
| 2 | Video Engine (`:video-engine`) | Fullscreen custom view callbacks & local/web video audio focus unaffected. | `:video-engine:testDebugUnitTest` |
| 3 | History Engine (`:history-engine`) | Normal new tabs & popups record visited URL; Incognito new/popup tabs bypass history. | `:history-engine:testDebugUnitTest` + `BrowserEnginePrivateModeTest` |
| 4 | Bookmark Engine (`:bookmark-engine`) | Bookmark star toggle in toolbar & bookmarks overlay unaffected by toolbar shield removal. | Source audit + `:browser-engine:compileDebugKotlin` |
| 5 | Extension Engine (`:extension-engine`) | `onCreatedNavigationTarget`, `notifyTabCreated`, `notifyTabActivated`, and extension context menu actions receive accurate `actualNewTabId` and `linkUrl`. | `:extension-engine:testDebugUnitTest` |
| 6 | Private / Incognito Mode (`:private-mode-engine`, `:cookie-engine`) | Long-press "Open in new tab" & `target="_blank"` inside Incognito create isolated Incognito WebView profiles. | `:tab-engine` `PrivateTabEngineTest` + `BrowserEnginePrivateModeTest` |
| 7 | Tab Grouping & Session Restore (`:tab-engine`) | `parentTabId` addition maintains JSON session save/restore & group membership without normal/private leakage. | `:tab-engine:testDebugUnitTest` |
| 8 | Brave AdBlock Rust Engine (`:adblock-rust-engine`) | Blocking (`shouldInterceptRequest`, `shouldBlockPopupOrRedirect`), per-tab counters, Overflow Menu entry, and Settings launch remain 100% functional. | `:adblock-rust-engine:testDebugUnitTest` + `:settings-engine:compileDebugKotlin` |
| 9 | Notifications & Audio Playback (`:notification-engine`, `:audio-engine`) | Audio focus coordination, pause/resume on external app focus steal, user pause guard remain green. | `:audio-engine:testDebugUnitTest` + `:notification-engine:testDebugUnitTest` |
| 10 | Full Application Build (`:app`) | Zero missing resources, ProGuard/R8/manifest issues, or cross-module binary mismatches across all 41 modules. | `:app:testDebugUnitTest` + `:app:assembleDebug` |

---

## 3. Environment Limitation Statement
This sandbox has no physical Android device or emulator (`adb` is unavailable). Therefore:
- Live on-device touch/Chromium visual testing of real web pages (Instagram/YouTube audio handoff, real DOM long-press rendering, real multi-window popup rendering) **cannot be executed here** and will be explicitly reported as manual device verification steps rather than claimed passed.
- Every compile target, unit test, and Robolectric WebView/Tab/Audio/AdBlock integration test run will be reported strictly with exact observed Gradle pass/fail counts after the final edit.
