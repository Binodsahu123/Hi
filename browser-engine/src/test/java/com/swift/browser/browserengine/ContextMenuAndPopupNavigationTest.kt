package com.swift.browser.browserengine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.webkit.WebView
import com.swift.browser.adblockrustengine.BraveAdBlockEngine
import com.swift.browser.browserengine.ui.shouldShowNewTabHomeScreen
import com.swift.browser.data.BrowserDatabase
import com.swift.browser.data.BrowserRepository
import com.swift.browser.databasecore.PreferenceManager
import com.swift.browser.tabengine.model.TabModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class ContextMenuAndPopupNavigationTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
    }

    @Test
    fun contextMenuState_prioritizesLinkUrlOverPageUrl() {
        val state = ContextMenuState(
            show = true,
            pageUrl = "https://news.example.com/feed",
            linkUrl = "https://target.example.org/story/42",
            isLink = true,
            tabId = "tab_1"
        )

        assertEquals("https://target.example.org/story/42", state.url)
        assertEquals("https://target.example.org/story/42", state.resolvedLinkUrl())
    }

    @Test
    fun contextMenuState_imageOnlyResolvesSrcUrlWithoutFalseLink() {
        val imageState = ContextMenuState(
            show = true,
            pageUrl = "https://gallery.example.com",
            linkUrl = null,
            srcUrl = "https://cdn.example.com/photo.jpg",
            isImage = true,
            isLink = false,
            tabId = "tab_1"
        )
        assertEquals("https://cdn.example.com/photo.jpg", imageState.url)
        assertEquals("https://cdn.example.com/photo.jpg", imageState.imageUrl)
        assertNull(imageState.resolvedLinkUrl())
    }

    @Test
    fun browserViewModel_addNewTabInheritsIncognitoAndSetsTargetLinkUrl() {
        val db = BrowserDatabase.getDatabase(context)
        val repo = BrowserRepository(db)
        val prefs = PreferenceManager.getInstance(context)
        val viewModel = BrowserViewModel(
            application = RuntimeEnvironment.getApplication(),
            repository = repo,
            preferenceManager = prefs
        )

        val normalParent = viewModel.tabEngine.createTab("https://parent.example.com", "Parent", isIncognito = false)
        viewModel.tabEngine.switchTab(normalParent.id)

        // Long-press "Open in new tab" on normal tab
        viewModel.addNewTab("https://linked.example.org/docs", parentTabId = normalParent.id)
        val spawnedNormal = viewModel.tabEngine.getActiveTab()
        assertNotNull(spawnedNormal)
        assertEquals("https://linked.example.org/docs", spawnedNormal!!.url)
        assertFalse(spawnedNormal.isIncognito)
        assertEquals(normalParent.id, spawnedNormal.parentTabId)

        // Long-press "Open in new tab" inside Incognito tab must inherit Incognito
        val incognitoParent = viewModel.tabEngine.createTab("https://private-parent.example.com", "Private", isIncognito = true)
        viewModel.tabEngine.switchTab(incognitoParent.id)
        viewModel.addNewTab("https://private-child.example.org/page", parentTabId = incognitoParent.id)
        val spawnedPrivate = viewModel.tabEngine.getActiveTab()
        assertNotNull(spawnedPrivate)
        assertEquals("https://private-child.example.org/page", spawnedPrivate!!.url)
        assertTrue(spawnedPrivate.isIncognito)
        assertEquals(incognitoParent.id, spawnedPrivate.parentTabId)
    }

    @Test
    fun onCreateWindow_withUserGesture_createsWebViewTransportAndNeverBlocksLegitimateLink() {
        BraveAdBlockEngine.getInstance(context).setGlobalEnabled(true)
        val parentWebView = object : BrowserWebView(context, tabId = "opener-tab-1") {
            override fun getUrl(): String = "https://example.com/search"
        }
        val popupWebView = BrowserWebView(context, tabId = "actual-popup-tab-99")
        val transport = parentWebView.WebViewTransport()

        var delivered = false
        val targetHandler = Handler(Looper.getMainLooper()) {
            delivered = true
            true
        }
        val msg = Message.obtain(targetHandler).apply {
            obj = transport
        }

        var blockedCount = 0
        val callbackEngine = WebViewCoreCallbackEngine.getInstance()
        val handled = callbackEngine.onCreateWindow(
            view = parentWebView,
            isDialog = false,
            isUserGesture = true,
            resultMsg = msg,
            tabId = "opener-tab-1",
            isIncognito = false,
            createAndAddTabWebView = { _, _ -> popupWebView },
            onPopupBlocked = { blockedCount++ },
            fallbackUrl = "https://example.com/search"
        )

        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("User-initiated target=_blank / window.open must return true", handled)
        assertEquals(0, blockedCount)
        assertTrue("WebViewTransport Message must be sent to target", delivered)
        assertSame("WebViewTransport must receive live non-null BrowserWebView", popupWebView, transport.webView)
    }

    @Test
    fun onCreateWindow_withoutUserGesture_blocksUnsolicitedPopupWhenShieldUp() {
        val engine = BraveAdBlockEngine.getInstance(context)
        engine.setGlobalEnabled(true)
        engine.setSiteShieldEnabled("example.com", true)

        val parentWebView = object : BrowserWebView(context, tabId = "opener-tab-unsolicited") {
            override fun getUrl(): String = "https://example.com/article"
        }
        val transport = parentWebView.WebViewTransport()
        val msg = Message.obtain(Handler(Looper.getMainLooper())).apply {
            obj = transport
        }

        var blockedCount = 0
        var createCalled = false
        val handled = WebViewCoreCallbackEngine.getInstance().onCreateWindow(
            view = parentWebView,
            isDialog = false,
            isUserGesture = false,
            resultMsg = msg,
            tabId = "opener-tab-unsolicited",
            isIncognito = false,
            createAndAddTabWebView = { _, _ ->
                createCalled = true
                BrowserWebView(context, tabId = "unused")
            },
            onPopupBlocked = { blockedCount++ },
            fallbackUrl = "https://example.com/article"
        )

        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(handled)
        assertFalse(createCalled)
        assertEquals(1, blockedCount)
        assertNull(transport.webView)
    }

    @Test
    fun onPageStarted_keepsAboutBlankForPopupChildAndConvertsNormalTab() {
        val callbackEngine = WebViewCoreCallbackEngine.getInstance()
        var popupTab = TabModel(
            id = "popup-tab",
            url = "about:blank",
            title = "Loading...",
            parentTabId = "opener-tab"
        )
        callbackEngine.onPageStarted(
            context = context,
            view = null,
            url = "about:blank",
            favicon = null,
            tabId = popupTab.id,
            getTab = { popupTab },
            updateTabModel = { _, updater -> popupTab = updater(popupTab) },
            triggerTabUpdatedEvent = { _, _ -> }
        )
        assertEquals("about:blank", popupTab.url)

        var normalTab = TabModel(
            id = "normal-tab",
            url = "about:blank",
            title = "New Tab",
            parentTabId = null
        )
        callbackEngine.onPageStarted(
            context = context,
            view = null,
            url = "about:blank",
            favicon = null,
            tabId = normalTab.id,
            getTab = { normalTab },
            updateTabModel = { _, updater -> normalTab = updater(normalTab) },
            triggerTabUpdatedEvent = { _, _ -> }
        )
        assertEquals("swift://newtab", normalTab.url)
    }

    @Test
    fun shouldShowNewTabHomeScreen_neverReplacesPopupTabWithHomeScreen() {
        val popupTab = TabModel(
            id = "popup-1",
            url = "about:blank",
            title = "Loading...",
            parentTabId = "parent-1"
        )
        assertFalse(shouldShowNewTabHomeScreen(popupTab, hasAttachedWebView = true))
        assertFalse(shouldShowNewTabHomeScreen(popupTab, hasAttachedWebView = false))

        val loadedPopupTab = popupTab.copy(url = "https://target.example.com")
        assertFalse(shouldShowNewTabHomeScreen(loadedPopupTab, hasAttachedWebView = true))

        val normalNewTab = TabModel(id = "new-1", url = "swift://newtab", parentTabId = null)
        assertTrue(shouldShowNewTabHomeScreen(normalNewTab, hasAttachedWebView = false))

        val incognitoNewTab = TabModel(id = "inc-1", url = "swift://newtab-incognito", isIncognito = true)
        assertTrue(shouldShowNewTabHomeScreen(incognitoNewTab, hasAttachedWebView = false))
    }

    @Test
    fun toolbarAdBlockButtonRemoved_whileOverflowMenuAndBottomSheetRetained() {
        val file = listOf(
            File("src/main/java/com/swift/browser/browserengine/ui/BrowserScreen.kt"),
            File("browser-engine/src/main/java/com/swift/browser/browserengine/ui/BrowserScreen.kt")
        ).first { it.exists() }
        val text = file.readText()

        assertFalse("Top toolbar AdBlock Shield button must be removed", text.contains("brave_adblock_shield_btn"))
        assertTrue("Overflow menu AdBlock option must remain", text.contains("Brave AdBlock (\${cnt} blocked)"))
        assertTrue("NewTab menu AdBlock dashboard trigger must remain", text.contains("Brave AdBlock Rust (\${adBlockUiState.totalLifetimeBlocked})"))
        assertTrue("AdBlockShieldBottomSheet must remain integrated", text.contains("AdBlockShieldBottomSheet("))
    }
}
