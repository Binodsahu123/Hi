# Swift Browser — Multi-Module Root Cause Report (Bugs A, B, C)

---

## BUG A — Long Press "Open in new tab" Opens Wrong URL (Current Page Instead of Link) & Drops Incognito Context

### Symptoms
- Long-pressing any link (`<a href="...">`) and tapping **"Open in new tab"**, **"Open in new tab in group"**, **"Open in Incognito tab"**, **"Copy link address"**, **"Download link"**, or **"Share link"** frequently opens/acts on the **currently open page URL** rather than the target link URL.
- Long-pressing inside an **Incognito tab** and selecting **"Open in new tab"** opens a normal non-incognito tab.
- Nested elements inside anchors (`<a><span>Text</span></a>` or touch offset mismatches) can leave `linkUrl` empty if only `hitTestResult`/`requestFocusNodeHref` is inspected.

### Verified Root Causes
1. **Inverted Precedence in `ContextMenuState` (`browser-engine/.../ContextMenuState.kt:20`)**:
   ```kotlin
   val url: String = pageUrl.ifBlank { linkUrl ?: "" }
   ```
   `BrowserWebViewController.kt:297-312` passes both `pageUrl = currentPageUrl` and `linkUrl = realLinkUrl` without passing `url` explicitly. Because `pageUrl` is non-blank on every loaded webpage, `state.url` evaluates to `pageUrl`, discarding `linkUrl`.
2. **UI Sheet Consumes `state.url` Instead of `linkUrl` (`browser-engine/.../ui/WebContextMenuBottomSheet.kt`)**:
   Lines 100, 129, 229, 249 (`onOpenInNewTab`), 258 (`onOpenInNewTabGroup`), 267 (`onOpenInIncognito`), 278 (clipboard), 289 (`onDownloadLink`), 298 (`onAddToReadingList`), 310 (`Share`), 326, 335, and 346 all read `state.url` instead of prioritizing `state.linkUrl`. Additionally, line 241 checks `!state.isImage && !state.isImageLink` without verifying a link exists (`state.isLink || !state.linkUrl.isNullOrBlank()`).
3. **Missing DOM `<a href>` Fallback & Non-Incognito Inheritance**:
   - `BrowserWebViewController.kt:247-327` relies solely on `hitTestResult` + `requestFocusNodeHref` with no DOM fallback when Chromium fails to populate `msg.data["url"]` on nested child nodes.
   - `BrowserScreen.kt:2255-2257` calls `viewModel.addNewTab(url)`, and `BrowserModels.kt:824-830` creates the new tab without inheriting the parent/active tab's `isIncognito` state or setting `parentTabId`.

---

## BUG B — Website `target="_blank"` & `window.open()` Fail or Render Home Screen (`NewTabScreen`)

### Symptoms
- Tapping `<a href="..." target="_blank">`, `<form target="_blank">`, or JS `window.open(...)` links either does nothing or switches to a new tab showing the **Home Screen (`NewTabScreen`)** / blank screen instead of loading the target website.

### Verified Root Causes (5 Interlocked Failures Across `:browser-engine`, `:tab-engine`, and `:adblock-rust-engine`)
1. **`onNewTabRequested` Returns `null` WebView (`BrowserScreen.kt:1197-1201`)**:
   `WebViewCoreCallbackEngine.onCreateWindow` requires a newly allocated, attached `WebView` synchronously on the main handler to assign `transport.webView = newWebView` and invoke `resultMsg.sendToTarget()`. However, `BrowserScreen.kt:1197-1201` creates the `TabModel` and immediately calls `tabEngine.getWebView(nTab.id)` before any Compose `AndroidView` factory has run, returning **`null`**. Consequently, `WebViewCoreCallbackEngine.kt:591` logs `POPUP_TAB_CREATION_FAILED (null webview)` and Chromium never receives a `WebViewTransport` target.
2. **`isNewTab` Hijacks `"about:blank"` Popup Tabs (`BrowserScreen.kt:262, 785`)**:
   Because the newly created tab starts with `url = "about:blank"`, `val isNewTab = activeTab.url.startsWith("swift://newtab") || activeTab.url.isEmpty() || activeTab.url == "about:blank"` evaluates to **`true`**, causing `BrowserScreen` to mount **`NewTabScreen` (Home Screen)** instead of the `AndroidView` WebView host.
3. **`onPageStarted` Rewrites Popup `"about:blank"` to `"swift://newtab"` (`WebViewCoreCallbackEngine.kt:103-114`)**:
   During `WebViewTransport` handoff, Chromium emits `onPageStarted("about:blank")` prior to navigating to the target URL. Lines 104-106 coerce `url == "about:blank"` when `currentUrl == "about:blank"` into `"swift://newtab"` / `"swift://newtab-incognito"`, kicking the active tab back into `NewTabScreen` even if a `WebView` existed.
4. **False-Positive Blocking on User-Initiated `<a target="_blank">` / `window.open` (`WebViewCoreCallbackEngine.kt:541-548` & `AdBlockDomScripts.kt:570-592`)**:
   When a user taps a nested element inside `<a target="_blank"><span>...</span></a>`, submits `<form target="_blank">`, clicks inside an iframe, or triggers `window.open` in scenarios where `WebView.hitTestResult.type` is `UNKNOWN_TYPE` or `IMAGE_TYPE` and `noteAllowedWindowOpen` wasn't recorded in `AdBlockWebViewHook`, `!hasAnchorHit && !recentAllowedJsPopup && !isDialog` falsely classifies a genuine user gesture (`isUserGesture == true`) as `"stealth_click_popup_hijack"` and returns `false`.
5. **Opener `tabId` Mismatch in `AdBlockWebViewHook` (`WebViewCoreCallbackEngine.kt:573-588`)**:
   `WebViewCoreCallbackEngine.onCreateWindow` invents a random `newTabId` for `AdBlockWebViewHook.registerOpenerUrl(newTabId, mainUrl)` and `ExtensionEngineApi.onCreatedNavigationTarget`, which never matches the actual `TabModel.id` generated inside `TabEngine.createTab`. As a result, first-load redirect/popup attribution in `tabOpenerUrls` fails for the real popup tab.
6. **Missing `onCloseWindow` & `parentTabId` Linkage (`BrowserWebViewController.kt`, `TabEngineApi.kt`)**:
   `TabEngine.createTab` lacked `parentTabId` propagation and `BrowserWebViewController`'s `WebChromeClient` lacked `onCloseWindow` handling for `window.close()` popups.

---

## BUG C — AdBlock Shield Icon Still Shown in Top Toolbar

### Symptoms
- The Brave AdBlock Rust Shield icon button with the live numeric counter pill is rendered directly inside the Top Toolbar next to the URL input bar, even though AdBlock controls should live in the Overflow Menu and Settings.

### Verified Root Cause
1. **Top Toolbar Pill in `BrowserScreen.kt:1460-1499`**:
   `BrowserScreen.kt` renders a `Box` + `IconButton(modifier = Modifier.size(36.dp).testTag("brave_adblock_shield_btn"))` and counter badge inside the main toolbar `Row` right before the AI button (`ai_star_btn`).
2. **Alternative Entry Points Already Exist & Must Remain Intact**:
   - Web page Overflow Menu (`BrowserScreen.kt:1873-1882`): `"Brave AdBlock (${cnt} blocked)"` opening `showAdBlockShieldSheet = true` (`AdBlockShieldBottomSheet`).
   - NewTabScreen Overflow Menu (`BrowserScreen.kt:898-905`): `"Brave AdBlock Rust (${adBlockUiState.totalLifetimeBlocked})"` opening `showAdBlockDashboard = true` (`AdBlockDashboardScreen`).
   - Settings (`settings-engine/.../AdvancedSettingsScreens.kt:522-534`): `"Brave AdBlock Rust Engine"` launching `AdBlockShieldActivity`.
   - Core Engine (`BraveAdBlockEngine`, `AdBlockWebViewHook`, `tabBlockCountVersion`, `getBlockedCountForTab`) runs inside `BrowserWebViewController` + `WebResourceInterceptionCoordinator` independently of the toolbar button.
