# Swift Browser — Cross-Module Navigation, Link Handling & AdBlock Flow Audit

This document traces the real execution paths observed directly in source code across `:browser-engine`, `:tab-engine`, `:adblock-rust-engine`, `:search-engine`, `:extension-engine`, `:private-mode-engine`, and `:settings-engine`.

---

## Flow 1 — Long-Press Context Menu -> "Open in new tab" / Group / Incognito (Bug A)

```
User Long-Press in BrowserWebView
 └─> BrowserWebViewController.kt (onLongClickListener)
       ├─ hitResult = view.hitTestResult (type, extra)
       ├─ view.requestFocusNodeHref(msg)
       │    └─ handleMessage(msg):
       │         href = msg.data.getString("url")
       │         src  = msg.data.getString("src")
       │         realLinkUrl = href ?: extra (if link)
       │         realSrcUrl  = src  ?: extra (if image)
       └─ evaluateJavascript("window.getSelection().toString()")
            └─ Constructs ContextMenuState(
                   pageUrl = currentPageUrl,
                   linkUrl = realLinkUrl,
                   srcUrl  = realSrcUrl,
                   tabId   = tabId,
                   isLink  = isLink,
                   ...
                   // BUG A1: default param `url = pageUrl.ifBlank { linkUrl ?: "" }`
               )
            └─ uiCallbacks.onContextMenuRequested(..., contextMenuState = menuState)
                 └─ BrowserScreen.kt -> viewModel.showContextMenuState(contextMenuState)
                      └─ WebContextMenuBottomSheet(state = contextMenuState)
                           ├─ Line 100/129: Preview loads `state.url`
                           ├─ Line 249: Open in new tab -> onOpenInNewTab(state.url) -> viewModel.addNewTab(url)
                           ├─ Line 258: Open in new tab in group -> onOpenInNewTabGroup(state.url) -> viewModel.openInNewTabInGroup(url, tabId)
                           ├─ Line 267: Open in Incognito -> onOpenInIncognito(state.url) -> tabEngine.createTab(url, url, isIncognito=true)
                           ├─ Line 278: Copy link -> Clipboard(state.url)
                           ├─ Line 289: Download -> downloadActiveFile(state.url)
                           └─ Line 326/335/346: Image+Link actions -> state.url
```

### Cross-Module Observations on Flow 1:
1. `ContextMenuState.kt:20` initializes `val url: String = pageUrl.ifBlank { linkUrl ?: "" }`. Whenever `currentPageUrl` is non-blank (which is true on every loaded webpage), `state.url` silently evaluates to **`pageUrl`** rather than **`linkUrl`**.
2. `BrowserScreen.kt:2255-2257` forwards `onOpenInNewTab = { url -> viewModel.addNewTab(url) }`. `BrowserModels.kt:824-830` (`addNewTab`) creates the tab with `isIncognito` defaulting to `false`, breaking incognito propagation when long-pressing inside an Incognito tab.
3. `BrowserScreen.kt:2261-2264` (`onOpenInIncognito`) calls `tabEngine.createTab(...)` directly without notifying `extensionApi?.notifyTabCreated` / `notifyTabActivated` or setting `parentTabId`.
4. `BrowserWebViewController.kt:260-326` relies solely on `hitTestResult` + `requestFocusNodeHref`; complex nested DOM (`<a href="..."><span>...</span></a>` or custom touch elements) can omit `href`, and `WebContextMenuBottomSheet.kt:241` shows `"Open in new tab"` even when `isLink == false && linkUrl == null` (`url == pageUrl`).

---

## Flow 2 — Website `target="_blank"` & `window.open()` Navigation (Bug B)

```
Web Page Click (<a href="..." target="_blank"> or window.open(url, "_blank"))
 ├─ JS layer (only when Brave Shield active on page):
 │    AdBlockDomScripts.kt:571-591 wraps window.open:
 │      - Calls window.__swiftAdBlockBridge.shouldBlockPopup(targetUrlStr, location.href)
 │      - Calls window.__swiftAdBlockBridge.noteAllowedWindowOpen(location.href)
 │      - Calls origWindowOpen.apply(...)
 │    (NOTE: <a target="_blank"> and <form target="_blank"> do NOT invoke window.open!)
 └─ Chromium WebView layer:
      WebChromeClient.onCreateWindow(view, isDialog, isUserGesture, resultMsg)
        └─ BrowserWebViewController.kt:720-741
             └─ WebViewCoreCallbackEngine.onCreateWindow(...)
                  ├─ 1. Popup guard (lines 515-549):
                  │     - Blocks if !isUserGesture
                  │     - Blocks if hitUrl != null matches Brave $popup rule
                  │     - BUG B4: Blocks if !hasAnchorHit && !recentAllowedJsPopup && !isDialog
                  │       (falsely blocks nested <a target="_blank"><span>..., <form target="_blank">,
                  │        cross-origin iframes, or WebView hitTestResult=UNKNOWN_TYPE)
                  ├─ 2. Posted on mainHandler (lines 569-597):
                  │     - BUG B3: Generates random `newTabId = UUID()` NOT linked to TabEngine tab ID
                  │     - Registers AdBlockWebViewHook.registerOpenerUrl(newTabId, mainUrl)
                  │     - Calls createAndAddTabWebView(context, newTabId)
                  │         └─ uiCallbacks.onNewTabRequested("about:blank", isTabIncognito)
                  │             └─ BrowserScreen.kt:1197-1201:
                  │                  val nTab = tabEngine.createTab("about:blank", "about:blank", isIncognito)
                  │                  tabEngine.switchTab(nTab.id)
                  │                  return tabEngine.getWebView(nTab.id)  <-- BUG B1: ALWAYS RETURNS NULL!
                  │     - `newWebView != null` fails -> logs POPUP_TAB_CREATION_FAILED
                  │     - `transport.webView` & `resultMsg.sendToTarget()` NEVER RUN!
                  └─ 3. Compose UI Layer (BrowserScreen.kt):
                        - activeTabId switched to nTab (url = "about:blank")
                        - BUG B2: Line 262: `isNewTab = url.startsWith("swift://newtab") || url.isEmpty() || url == "about:blank"`
                        - Line 785: `if (isNewTab)` mounts NewTabScreen (Home Screen), NEVER AndroidView!
                        - BUG B5: WebViewCoreCallbackEngine.onPageStarted (line 104-106) rewrites `about:blank` -> `swift://newtab`!
```

---

## Flow 3 — AdBlock Top Toolbar Removal & Overflow/Settings Preservation (Bug C)

```
BraveAdBlockEngine (:adblock-rust-engine)
 ├─ Live network interception:
 │    BrowserWebViewController.shouldInterceptRequest
 │     -> WebViewCoreCallbackEngine.shouldInterceptRequest
 │     -> WebResourceInterceptionCoordinator.shouldInterceptRequest
 │     -> AdBlockWebViewHook.interceptRequest
 │     -> BraveAdBlockEngine (increments tabStats + uiState.totalLifetimeBlocked + tabBlockCountVersion)
 ├─ Main-frame navigation & bounce/tracking cleaner:
 │    BrowserWebViewController.shouldOverrideUrlLoading
 │     -> WebResourceInterceptionCoordinator.resolveMainFrameNavigationDecision
 │     -> AdBlockWebViewHook.evaluateMainFrameNavigation
 ├─ Surface 1 (TO REMOVE — Bug C):
 │    BrowserScreen.kt:1460-1499: Top Toolbar Shield IconButton (`testTag("brave_adblock_shield_btn")`) + badge
 ├─ Surface 2 (KEEP):
 │    BrowserScreen.kt:1873-1882: Web Toolbar Overflow DropdownMenuItem ("Brave AdBlock (${cnt} blocked)")
 │     -> sets showAdBlockShieldSheet = true -> AdBlockShieldBottomSheet(...)
 ├─ Surface 3 (KEEP):
 │    BrowserScreen.kt:898-905: NewTabScreen Overflow DropdownMenuItem ("Brave AdBlock Rust (${totalLifetimeBlocked})")
 │     -> sets showAdBlockDashboard = true -> AdBlockDashboardScreen(...)
 └─ Surface 4 (KEEP):
      settings-engine/AdvancedSettingsScreens.kt:522-534: "Brave AdBlock Rust Engine" -> launches AdBlockShieldActivity
```
