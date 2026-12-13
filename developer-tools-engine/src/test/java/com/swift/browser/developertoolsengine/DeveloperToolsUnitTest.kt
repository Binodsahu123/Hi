package com.swift.browser.developertoolsengine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeveloperToolsUnitTest {

    @Test
    fun `sanitizeAssetPath blocks directory traversal and normalizes devtools bundled prefix`() {
        assertNull(DevToolsServer.sanitizeAssetPath("/../secret.txt"))
        assertNull(DevToolsServer.sanitizeAssetPath("/%2e%2e/AndroidManifest.xml"))
        assertNull(DevToolsServer.sanitizeAssetPath("/foo\\bar"))
        assertEquals("/devtools_app.html", DevToolsServer.sanitizeAssetPath("/"))
        assertEquals(
            "/entrypoints/devtools_app/devtools_app.js",
            DevToolsServer.sanitizeAssetPath("/bundled/entrypoints/devtools_app/devtools_app.js?v=1")
        )
        assertEquals(
            "/core/sdk/sdk.js",
            DevToolsServer.sanitizeAssetPath("/core/sdk/sdk.js")
        )
    }

    @Test
    fun `mimeType maps js css html and images accurately`() {
        assertEquals("text/html; charset=utf-8", DevToolsServer.mimeType("/devtools_app.html"))
        assertEquals("application/javascript; charset=utf-8", DevToolsServer.mimeType("/core/sdk/sdk.js"))
        assertEquals("application/javascript; charset=utf-8", DevToolsServer.mimeType("/mod.mjs"))
        assertEquals("text/css; charset=utf-8", DevToolsServer.mimeType("/design_system_tokens.css"))
        assertEquals("image/svg+xml", DevToolsServer.mimeType("/Images/icon.svg"))
        assertEquals("application/wasm", DevToolsServer.mimeType("/module.wasm"))
    }

    @Test
    fun `CDPBridge supports standard Unix Shells ws path and strips Origin header`() {
        val bridge = CDPBridge(authToken = "secret123")
        assertTrue(bridge.isAuthorized("GET /devtools/page/target-42 HTTP/1.1", isLoopbackClient = true))
        assertTrue(bridge.isAuthorized("GET /devtools/token/secret123/page/target-42 HTTP/1.1", isLoopbackClient = true))
        assertTrue(bridge.isAuthorized("GET /json?swiftToken=secret123 HTTP/1.1", isLoopbackClient = true))

        assertEquals("/devtools/page/target-42", bridge.stripAuthFromTarget("/devtools/page/target-42"))
        assertEquals("/devtools/page/target-42", bridge.stripAuthFromTarget("/devtools/token/secret123/page/target-42"))
        assertEquals("/json", bridge.stripAuthFromTarget("/json?swiftToken=secret123"))

        val rawUpgrade = "GET /devtools/page/target-42 HTTP/1.1\r\n" +
            "Host: 127.0.0.1:9223\r\n" +
            "Upgrade: websocket\r\n" +
            "Origin: http://127.0.0.1:9224\r\n" +
            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n"
        val sanitized = bridge.sanitizeHeader(rawUpgrade, stripOrigin = true)
        assertTrue(!sanitized.contains("Origin:", ignoreCase = true))
        assertTrue(sanitized.startsWith("GET /devtools/page/target-42 HTTP/1.1\r\n"))
    }
}
