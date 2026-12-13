package com.swift.browser.vpnengine.data.parser

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.swift.browser.vpnengine.data.local.VpnConfigStorageManager
import com.swift.browser.vpnengine.data.model.ProbeStatus
import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnProvider
import com.swift.browser.vpnengine.data.model.VpnServer
import com.swift.browser.vpnengine.data.provider.ServerProviderLayer
import com.swift.browser.vpnengine.domain.VpnServerManager
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class VpnGateJsonAndHtmlParserTest {

    private fun sampleOvpn(ip: String, port: Int, proto: String, extraUnsafeLine: String? = null): String {
        val sb = StringBuilder()
        sb.appendLine("client")
        sb.appendLine("dev tun")
        sb.appendLine("proto ${proto.lowercase()}")
        sb.appendLine("remote $ip $port")
        sb.appendLine("cipher AES-128-CBC")
        if (!extraUnsafeLine.isNullOrBlank()) {
            sb.appendLine(extraUnsafeLine)
        }
        sb.appendLine("<ca>")
        sb.appendLine("-----BEGIN CERTIFICATE-----")
        sb.appendLine("MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAw")
        sb.appendLine("-----END CERTIFICATE-----")
        sb.appendLine("</ca>")
        return sb.toString()
    }

    @Test
    fun `json exportSnapshotJson and parse preserve live dead counts and sanitized ovpn`() {
        val jpB64 = VpnGateCsvParser.encodeBase64(sampleOvpn("203.0.113.10", 443, "TCP", "script-security 2").toByteArray(Charsets.UTF_8))
        val usB64 = VpnGateCsvParser.encodeBase64(sampleOvpn("198.51.100.20", 1194, "UDP").toByteArray(Charsets.UTF_8))

        val jpLive = VpnServer(
            id = "203.0.113.10_443_tcp",
            name = "public-vpn-jp",
            country = "Japan",
            city = "Tokyo",
            protocol = VpnProtocol.OPENVPN,
            ping = 28,
            load = 14,
            speed = 180,
            isFree = true,
            providerName = "VPN Gate",
            qualityScore = 88f,
            openVpnConfigBase64 = jpB64,
            remoteIp = "203.0.113.10",
            remotePort = 443,
            transportProto = "TCP",
            countryShort = "JP",
            uptimeSeconds = 72_500L,
            verifiedPingMs = 31,
            smartScore = 91f,
            probeStatus = ProbeStatus.LIVE
        )

        val usDead = VpnServer(
            id = "198.51.100.20_1194_udp",
            name = "public-vpn-us",
            country = "United States",
            city = "Los Angeles",
            protocol = VpnProtocol.OPENVPN,
            ping = 120,
            load = 40,
            speed = 65,
            isFree = true,
            providerName = "VPN Gate",
            qualityScore = 40f,
            openVpnConfigBase64 = usB64,
            remoteIp = "198.51.100.20",
            remotePort = 1194,
            transportProto = "UDP",
            countryShort = "US",
            uptimeSeconds = 3_600L,
            verifiedPingMs = null,
            smartScore = 30f,
            cooldownUntilMs = System.currentTimeMillis() + 60_000L,
            probeStatus = ProbeStatus.DEAD
        )

        val jsonText = VpnGateJsonParser.exportSnapshotJson(listOf(jpLive, usDead), fetchedAtMs = 1_700_000_000_000L)
        val root = JSONObject(jsonText)
        assertEquals("vpngate.net", root.getString("source"))
        assertEquals(2, root.getInt("totalCount"))
        assertEquals(1, root.getInt("liveCount"))
        assertEquals(1, root.getInt("deadCount"))

        val parsed = VpnGateJsonParser.parse(jsonText)
        assertEquals(2, parsed.size)

        val reparsedJp = parsed.first { it.remoteIp == "203.0.113.10" }
        assertEquals("Japan", reparsedJp.country)
        assertEquals("JP", reparsedJp.countryShort)
        assertEquals(443, reparsedJp.remotePort)
        assertEquals("TCP", reparsedJp.transportProto)
        assertEquals(31, reparsedJp.verifiedPingMs)
        assertEquals(ProbeStatus.LIVE, reparsedJp.probeStatus)
        assertEquals(72_500L, reparsedJp.uptimeSeconds)

        val decodedOvpn = VpnGateCsvParser.decodeBase64(reparsedJp.openVpnConfigBase64!!)?.toString(Charsets.UTF_8).orEmpty()
        assertFalse(decodedOvpn.contains("script-security"))
        assertTrue(decodedOvpn.contains("remote 203.0.113.10 443"))
    }

    @Test
    fun `html parser extracts relay ip ports country hints and download links from vpngate page`() {
        val sampleHtml = """
            <table>
              <tr>
                <td>United States</td>
                <td>203.0.113.55 42 ms 125.4 Mbps 18 sessions</td>
                <td><a href="do_openvpn.aspx?fqdn=vpn123.opengw.net&amp;ip=203.0.113.55&amp;tcp=443&amp;udp=0&amp;sid=111&amp;hid=222">OpenVPN</a></td>
              </tr>
              <tr>
                <td>Japan</td>
                <td>198.51.100.77 15 ms 210 Mbps 9 sessions</td>
                <td><a href="/en/do_openvpn.aspx?fqdn=vpn456.opengw.net&amp;ip=198.51.100.77&amp;udp=1195&amp;sid=333&amp;hid=444">OpenVPN</a></td>
              </tr>
            </table>
        """.trimIndent()

        val candidates = VpnGateHtmlParser.extractCandidates(sampleHtml)
        assertEquals(2, candidates.size)

        val first = candidates[0]
        assertEquals("203.0.113.55", first.ip)
        assertEquals(443, first.tcpPort)
        assertEquals("United States", first.countryHint)
        assertEquals("US", first.countryShort)
        assertEquals(42, first.pingMs)
        assertEquals(125, first.speedMbps)
        assertEquals(18, first.sessions)
        assertTrue(first.downloadConfigUrl.contains("openvpn_download.aspx"))
        assertTrue(first.downloadConfigUrl.contains("tcp=443"))

        val second = candidates[1]
        assertEquals("198.51.100.77", second.ip)
        assertEquals(1195, second.udpPort)
        assertEquals("Japan", second.countryHint)
        assertEquals("JP", second.countryShort)
        assertEquals(15, second.pingMs)
        assertEquals(210, second.speedMbps)
        assertEquals(9, second.sessions)
        assertTrue(second.downloadConfigUrl.contains("udp=1195"))
    }

    @Test
    fun `config storage manager writes json snapshot and individual ovpn files cleanly`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = VpnConfigStorageManager(context)
        val b64 = VpnGateCsvParser.encodeBase64(sampleOvpn("203.0.113.99", 443, "TCP").toByteArray(Charsets.UTF_8))

        val server = VpnServer(
            id = "203.0.113.99_443_tcp",
            name = "jp-relay-99",
            country = "Japan",
            city = "Osaka",
            protocol = VpnProtocol.OPENVPN,
            ping = 22,
            load = 8,
            speed = 240,
            isFree = true,
            providerName = "VPN Gate",
            qualityScore = 90f,
            openVpnConfigBase64 = b64,
            remoteIp = "203.0.113.99",
            remotePort = 443,
            transportProto = "TCP",
            countryShort = "JP",
            probeStatus = ProbeStatus.LIVE
        )

        val jsonFile = storage.saveLiveCatalogFiles(listOf(server), fetchedAtMs = 1_700_000_000_000L)
        assertTrue(jsonFile.exists())
        val parsed = VpnGateJsonParser.parse(jsonFile.readText())
        assertEquals(1, parsed.size)

        val ovpnFile = storage.getOvpnFile(server.id)
        assertTrue(ovpnFile.exists())
        assertTrue(ovpnFile.readText().contains("remote 203.0.113.99 443"))
    }

    @Test
    fun `server manager separates dead servers from live pool until recovered`() = runTest {
        val liveSrv = VpnServer(
            id = "203.0.113.10_443_tcp",
            name = "jp-live",
            country = "Japan",
            city = "Tokyo",
            protocol = VpnProtocol.OPENVPN,
            ping = 25,
            load = 10,
            speed = 150,
            isFree = true,
            providerName = "VPN Gate",
            qualityScore = 85f,
            remoteIp = "203.0.113.10",
            remotePort = 443,
            transportProto = "TCP",
            countryShort = "JP"
        )
        val deadCandidate = liveSrv.copy(
            id = "198.51.100.44_1194_udp",
            name = "us-dead",
            country = "United States",
            countryShort = "US",
            remoteIp = "198.51.100.44",
            remotePort = 1194,
            transportProto = "UDP"
        )

        val manager = VpnServerManager(object : ServerProviderLayer {
            override suspend fun fetchProviders(): List<VpnProvider> {
                return listOf(VpnProvider("vpngate", "VPN Gate", listOf(liveSrv, deadCandidate)))
            }
        })
        manager.refreshServers(hasInternet = true, force = true)
        manager.recordConnectionFailure(deadCandidate.id, nowMs = System.currentTimeMillis())

        val liveResults = manager.searchServers(query = "", includeDead = false)
        assertEquals(1, liveResults.size)
        assertEquals(liveSrv.id, liveResults.first().id)

        val deadResults = manager.getDeadServers()
        assertEquals(1, deadResults.size)
        assertEquals(deadCandidate.id, deadResults.first().id)
        assertNotNull(deadResults.first())
    }
}
