package com.swift.browser.vpnengine.data.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnGateCsvParserTest {

    private fun sampleOvpn(remoteIp: String, port: Int, proto: String): String {
        return """
            client
            dev tun
            proto $proto
            remote $remoteIp $port
            script-security 2
            up /tmp/evil.sh
            <ca>
            -----BEGIN CERTIFICATE-----
            MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAw
            -----END CERTIFICATE-----
            </ca>
        """.trimIndent()
    }

    @Test
    fun `parses quoted comma country without shifting base64 column and produces deterministic id`() {
        val ovpnB64 = VpnGateCsvParser.encodeBase64(
            sampleOvpn("203.0.113.45", 443, "tcp").toByteArray(Charsets.UTF_8)
        )
        val csv = """
            *vpn_servers
            #HostName,IP,Score,Ping,Speed,CountryLong,CountryShort,NumVpnSessions,Uptime,TotalUsers,TotalTraffic,LogType,Operator,Message,OpenVPN_ConfigData_Base64
            vpn-kr-01,203.0.113.45,1500000,38,85000000,"Korea, Republic of",KR,19,86400,5000,100000,2weeks,UniversityNet,,$ovpnB64
            *
        """.trimIndent()

        val firstRun = VpnGateCsvParser.parse(csv)
        val secondRun = VpnGateCsvParser.parse(csv)

        assertEquals(1, firstRun.servers.size)
        assertEquals(0, firstRun.skippedMalformedRows)
        assertTrue(firstRun.sanitizedDirectiveCount >= 2)

        val server = firstRun.servers.first()
        assertEquals("203.0.113.45_443_tcp", server.id)
        assertEquals(server.id, secondRun.servers.first().id)
        assertEquals("Korea, Republic of", server.country)
        assertEquals("KR", server.countryShort)
        assertEquals("203.0.113.45", server.remoteIp)
        assertEquals(443, server.remotePort)
        assertEquals("TCP", server.transportProto)
        assertEquals(38, server.ping)
        assertEquals(85, server.speed)
        assertNotEquals(server.remoteIp, server.city)

        val decodedSanitized = VpnGateCsvParser.decodeBase64(server.openVpnConfigBase64!!)!!
            .toString(Charsets.UTF_8)
        assertFalse(decodedSanitized.contains("script-security"))
        assertFalse(decodedSanitized.contains("/tmp/evil.sh"))
        assertTrue(decodedSanitized.contains("<ca>"))
    }

    @Test
    fun `maps invalid dash ping to minus one and skips malformed rows`() {
        val ovpnB64 = VpnGateCsvParser.encodeBase64(
            sampleOvpn("198.51.100.10", 1194, "udp").toByteArray(Charsets.UTF_8)
        )
        val csv = """
            #HostName,IP,Score,Ping,Speed,CountryLong,CountryShort,NumVpnSessions,Uptime,TotalUsers,TotalTraffic,LogType,Operator,Message,OpenVPN_ConfigData_Base64
            broken,short,row
            vpn-jp-01,198.51.100.10,900000,-,42000000,Japan,JP,12,12000,900,50000,2weeks,Tsukuba,,$ovpnB64
        """.trimIndent()

        val result = VpnGateCsvParser.parse(csv)

        assertEquals(1, result.servers.size)
        assertEquals(1, result.skippedMalformedRows)
        val server = result.servers.first()
        assertEquals(-1, server.ping)
        assertEquals(null, server.effectivePing)
        assertEquals("198.51.100.10_1194_udp", server.id)
    }
}
