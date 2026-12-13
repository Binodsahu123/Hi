package com.swift.browser.vpnengine.data.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OvpnConfigSanitizerTest {

    @Test
    fun `strips dangerous shell and external management directives while keeping PEM blocks`() {
        val raw = """
            client
            dev tun
            proto tcp-client
            remote 192.0.2.8 443
            script-security 2
            up /data/local/tmp/payload.sh
            down /data/local/tmp/cleanup.sh
            plugin /tmp/evil.so
            management 0.0.0.0 9999
            cipher AES-256-GCM
            <ca>
            -----BEGIN CERTIFICATE-----
            up /not/a/directive/inside/cert
            -----END CERTIFICATE-----
            </ca>
        """.trimIndent()

        val result = OvpnConfigSanitizer.sanitize(raw, requireInlineCa = true)

        assertTrue(result.isValid)
        assertEquals("192.0.2.8", result.remoteHost)
        assertEquals(443, result.remotePort)
        assertEquals("TCP", result.transportProto)
        assertTrue(result.strippedDirectives.containsAll(listOf("script-security", "up", "down", "plugin", "management")))
        assertFalse(result.sanitizedConfig.contains("payload.sh"))
        assertTrue(result.sanitizedConfig.contains("cipher AES-256-GCM"))
        assertTrue(result.sanitizedConfig.contains("up /not/a/directive/inside/cert"))
    }

    @Test
    fun `reports validation errors when remote or CA is absent`() {
        val broken = """
            client
            dev tun
            proto udp
        """.trimIndent()

        val result = OvpnConfigSanitizer.sanitize(broken, requireInlineCa = true)

        assertFalse(result.isValid)
        assertEquals(2, result.errors.size)
    }
}
