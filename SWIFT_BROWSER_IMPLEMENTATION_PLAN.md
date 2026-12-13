# Swift Browser — Multi-Module Implementation Plan (Bugs A, B, C)

All edits obey the verified 41-module DAG (`SWIFT_BROWSER_MODULE_DEPENDENCY_GRAPH.md`), preserving existing Audio Focus / Background Media fixes (Track 1) and adding zero circular Gradle dependencies.

---

## 1. `:tab-engine` Changes (Owner of `TabModel`, `TabEngineApi`, `TabEngine`)
**Files:**
- `tab-engine/src/main/java/com/swift/browser/tabengine/api/TabEngineApi.kt`
- `tab-engine/src/main/java/com/swift/browser/tabengine/engine/TabEngine.kt`

**Exact Design:**
1. Extend `TabEngineApi.createTab(...)` with an optional backwards-compatible default parameter:
   ```kotlin
   fun createTab(
       url: String,
       title: String,
       isIncognito: Boolean = false,
       groupId: String? = null,
       parentTabId: String? = null
   ): TabModel
   ```
2. Update `TabEngine.createTab(...)` to pass `parentTabId = parentTabId` into `TabModel(...)`.
   - All existing 2/3/4-argument callers across `:browser-engine`, `:extension-engine`, and `:tab-engine` remain source- and runtime-compatible without changes.
   - Popup and link-spawned tabs cleanly carry `parentTabId` for opener attribution, `NewTabScreen` vs `WebView` separation, and Chrome-like Back/Close return behavior.

---

## 2. `:adblock-rust-engine` Changes (Owner of JS Popup Wrapper & Trusted Interaction Hooks)
**Files:**
- `adblock-rust-engine/src/main/java/com/swift/browser/adblockrustengine/scriptlet/AdBlockDomScripts.kt`
- `adblock-rust-engine/src/main/java/com/swift/browser/adblockrustengine/webview/AdBlockWebViewHook.kt`

**Exact Design:**
1. In `AdBlockDomScripts.buildDocumentStartGuardScript(...)`:
   - Keep `window.open` popup filtering (`shouldBlockPopup` + `__swiftForceBlockPopups`) intact.
   - Add a lightweight capture-phase listener on `document` for `click` / `pointerdown` / `submit`: when `event.isTrusted === true` inside an anchor/area/form/button (`<a href>`, `<area>`, `<form>`, `button`, `[role="link"]`, `[role="button"]`), call `window.__swiftAdBlockBridge.noteAllowedWindowOpen(location.href)` so legitimate nested clicks (`<a><span>...</span></a>`), `<form target="_blank">`, and button-triggered popups are explicitly distinguished from synthetic `.click()` script hijacks!
   - Expose a clean synthetic hijack detector: if JS programmatically calls `HTMLAnchorElement.prototype.click()` when no trusted pointer interaction is active and targets `_blank`, tag/track or let `AdBlockWebViewHook.shouldBlockPopupOrRedirect` inspect the URL cleanly.
2. In `AdBlockWebViewHook.kt`:
   - Ensure `consumeRecentAllowedWindowOpen` also supports non-destructive peek or extended 2500ms gesture window so slightly delayed mainHandler `onCreateWindow` delivery doesn't miss the token.
   - Keep `registerOpenerUrl(tabId, openerUrl)` keyed strictly by the **actual** `TabEngine` tab UUID (coordinated from `WebViewCoreCallbackEngine`).

---

## 3. `:browser-engine` Changes (ContextMenu + WebView/Popup Lifecycle + Toolbar UI Cleanup)
**Files:**
- `browser-engine/src/main/java/com/swift/browser/browserengine/BrowserWebView.kt`
- `browser-engine/src/main/java/com/swift/browser/browserengine/ContextMenuState.kt`
- `browser-engine/src/main/java/com/swift/browser/browserengine/BrowserWebViewController.kt`
- `browser-engine/src/main/java/com/swift/browser/browserengine/ui/WebContextMenuBottomSheet.kt`
- `browser-engine/src/main/java/com/swift/browser/browserengine/WebViewCoreCallbackEngine.kt`
- `browser-engine/src/main/java/com/swift/browser/browserengine/BrowserModels.kt`
- `browser-engine/src/main/java/com/swift/browser/browserengine/ui/BrowserScreen.kt`

### Bug A Implementation (`ContextMenuState` + `BrowserWebViewController` + `WebContextMenuBottomSheet` + `BrowserModels` + `BrowserScreen`)
1. `ContextMenuState.kt`:
   - Fix precedence:
     `val url: String = linkUrl?.takeIf { it.isNotBlank() } ?: srcUrl?.takeIf { it.isNotBlank() && isImage } ?: pageUrl`
     and add helper `val resolvedLinkUrl: String? get() = linkUrl?.takeIf { it.isNotBlank() } ?: url.takeIf { isLink && it.isNotBlank() && it != pageUrl }`.
2. `BrowserWebView.kt` & `BrowserWebViewController.kt`:
   - Expose last touch CSS coordinates (`lastTouchCssX`, `lastTouchCssY`) captured during `MotionEvent.ACTION_DOWN` in `BrowserWebView`.
   - In `setOnLongClickListener`: after `requestFocusNodeHref`, if `realLinkUrl` is still blank or `isLink` was missed on nested DOM (`<a><span>...</span></a>`), run a safe single JS DOM lookup at `(lastTouchCssX, lastTouchCssY)` (`document.elementFromPoint(x, y)?.closest('a[href]')?.href`) alongside `window.getSelection().toString()` to extract any ancestor `<a href>` and resolve `realSrcUrl` (`closest('img')?.currentSrc`).
3. `WebContextMenuBottomSheet.kt`:
   - Derive `val targetLinkUrl = remember(state.linkUrl, state.url) { state.linkUrl?.takeIf { it.isNotBlank() } ?: state.url.takeIf { it.isNotBlank() } ?: "" }`.
   - Use `targetLinkUrl` (never `pageUrl` when `linkUrl` exists) across `Preview Page`, header display text, `Open in new tab`, `Open in new tab in group`, `Open in Incognito tab`, `Copy link address`, `Download link`, `Add to reading list`, `Share link`, and `IMAGE + LINK` actions.
   - Guard the normal-link section so link-specific options only display when `state.isLink || !state.linkUrl.isNullOrBlank() || (state.pageUrl.isBlank() && state.url.isNotBlank())`, preventing blank whitespace presses from pretending empty page URLs are links while preserving legacy callers of `showContextMenu(url, ...)`.
4. `BrowserModels.kt` & `BrowserScreen.kt`:
   - Update `BrowserViewModel.addNewTab(url: String, isIncognito: Boolean? = null, parentTabId: String? = null)` so when `isIncognito == null`, it inherits the active/parent tab's `isIncognito` state instead of leaking Incognito long-press links into normal tabs!
   - Update `BrowserScreen.kt` `WebContextMenuBottomSheet` callbacks:
     - `onOpenInNewTab`: passes parent tab's `isIncognito` & `parentTabId = contextMenuState.tabId ?: activeTab?.id`.
     - `onOpenInIncognito`: creates tab with `parentTabId` and notifies `extensionApi?.notifyTabCreated` / `notifyTabActivated`.

### Bug B Implementation (`WebViewCoreCallbackEngine` + `BrowserWebViewController` + `BrowserScreen`)
1. **Eager Popup WebView Allocation (`BrowserScreen.kt` & `BrowserWebViewController.kt`)**:
   - Extract a single helper `createConfiguredTabWebView(tabId, isIncognito, isDesktopMode)` inside `BrowserScreen.kt` (used by both `AndroidView(factory = ...)` and `onNewTabRequested`).
   - Update `WebViewUiCallbacks.onNewTabRequested` / `BrowserScreen.kt` implementation:
     - Creates `nTab = viewModel.tabEngine.createTab(url = url, title = "Loading...", isIncognito = isIncognito, groupId = openerGroupId, parentTabId = openerTabId)`.
     - Eagerly creates `popupWebView = createConfiguredTabWebView(nTab.id, isIncognito, isDesktopMode)` on Main thread BEFORE returning.
     - Attaches `(popupWebView)` immediately via `viewModel.tabEngine.putWebView(nTab.id, popupWebView)`.
     - Calls `viewModel.tabEngine.switchTab(nTab.id)` and notifies `extensionApi?.notifyTabCreated` & `notifyTabActivated`.
     - Returns `popupWebView` (guaranteed non-null!) so `WebViewCoreCallbackEngine.onCreateWindow` immediately assigns `transport.webView = newWebView` and invokes `resultMsg.sendToTarget()`.
2. **Preserve Opener Attribution Using Real `nTab.id` (`WebViewCoreCallbackEngine.kt:569-596`)**:
   - After `createAndAddTabWebView(contextLocal, placeholderId)` returns `newWebView`, resolve `val actualNewTabId = (newWebView as? BrowserWebView)?.tabId?.takeIf { it.isNotBlank() } ?: placeholderId`.
   - Call `AdBlockWebViewHook.registerOpenerUrl(actualNewTabId, mainUrl)` **before** `transport.webView = newWebView; resultMsg.sendToTarget()` so the popup WebView's very first request carries opener provenance into Brave AdBlock's redirect/popup check!
   - Also notify `ExtensionEngineApi.onCreatedNavigationTarget(sourceTabId = tabId, newTabId = actualNewTabId, ...)`.
3. **Prevent `isNewTab` & `onPageStarted` from Hijacking Popup `"about:blank"` (`BrowserScreen.kt` + `WebViewCoreCallbackEngine.kt`)**:
   - In `WebViewCoreCallbackEngine.onPageStarted`: if `url == "about:blank"` and `currentTabModel?.parentTabId != null`, keep `finalUrl = "about:blank"` (do **not** rewrite it to `"swift://newtab"` / `"swift://newtab-incognito"`!).
   - In `BrowserScreen.kt:262`: track `val hasAttachedWebView = remember(activeTab.id, activeTab.url, totalTabsCount) { viewModel.tabEngine.getWebView(activeTab.id) != null }`, and compute:
     `val isNewTab = activeTab.url.startsWith("swift://newtab") || activeTab.url.isEmpty() || (activeTab.url == "about:blank" && activeTab.parentTabId == null && !hasAttachedWebView)`
     Result: newly opened popup tabs render directly in `AndroidView`, never replaced by `NewTabScreen`.
   - In `BrowserScreen.kt` `AndroidView(factory = ...)`: if reusing `existing` from `tabEngine.getWebView(activeTab.id)`, safely detach `(existing.parent as? ViewGroup)?.removeView(existing)` before returning it, and do not re-trigger `BrowserNavigationApi.navigate("about:blank")` for pending popup tabs.
4. **Eliminate False-Positive Popup Blocking (`WebViewCoreCallbackEngine.kt:541-549`)**:
   - On `isUserGesture == true`: still strictly check `AdBlockWebViewHook.shouldBlockNavigationOrPopup(...)` when `hitUrl != null` (blocking known ad/popup domains), and enforce `!isUserGesture` block (unsolicited popups), AND only enforce the click-hijack heuristic if an explicit untrusted programmatic hijack was detected — never blocking genuine `isUserGesture == true` clicks with `UNKNOWN_TYPE` / `IMAGE_TYPE` hitTestResults (nested spans inside `<a target="_blank">`, `<form target="_blank">`, iframes, or sites where AdBlock was disabled).
5. **Popup Lifecycle Completeness (`BrowserWebViewController.kt` & `BrowserScreen.kt`)**:
   - Override `WebChromeClient.onCloseWindow(window: WebView?)` in `BrowserWebViewController.kt` forwarding to `uiCallbacks.onCloseWindowRequested(tabId)` so `window.close()` popups close cleanly and switch back to `parentTabId`.
   - In `BrowserScreen.kt` `BackHandler`: when at the root of a popup tab (`!canGoBackInWebView && activeTab.parentTabId != null`), if `parentTabId` still exists in `tabEngine`, closing the popup returns cleanly to the opener tab (or falls back to newtab if opener was already closed).

### Bug C Implementation (Remove Toolbar Shield UI Only — `BrowserScreen.kt`)
1. Remove the Brave AdBlock Shield icon + counter badge `Box`/`IconButton` (`testTag("brave_adblock_shield_btn")`) from the Top Toolbar `Row` in `BrowserScreen.kt:1460-1499`.
2. Preserve intact:
   - Overflow Menu `"Brave AdBlock (${cnt} blocked)"` item (`BrowserScreen.kt:1873-1882`) launching `showAdBlockShieldSheet = true`.
   - NewTabScreen Overflow Menu `"Brave AdBlock Rust (${adBlockUiState.totalLifetimeBlocked})"` (`BrowserScreen.kt:898-905`) launching `showAdBlockDashboard = true`.
   - `AdBlockShieldBottomSheet` and `AdBlockDashboardScreen` hosts (`BrowserScreen.kt:2383-2404`).
   - Settings entry `"Brave AdBlock Rust Engine"` -> `AdBlockShieldActivity` (`settings-engine/.../AdvancedSettingsScreens.kt:522-534`).
   - Live `BraveAdBlockEngine` / `AdBlockWebViewHook` blocking, per-tab stats (`tabBlockCountVersion`), and network/cosmetic interception.
