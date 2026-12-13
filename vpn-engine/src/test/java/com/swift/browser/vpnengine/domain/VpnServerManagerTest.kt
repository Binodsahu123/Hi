package com.swift.browser.vpnengine.domain

import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnProvider
import com.swift.browser.vpnengine.data.model.VpnServer
import com.swift.browser.vpnengine.data.provider.ServerProviderLayer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnServerManagerTest {

    private class FakeProvider(private val list: List<VpnServer>) : ServerProviderLayer {
        override suspend fun fetchProviders(): List<VpnProvider> {
            return listOf(VpnProvider("vpngate", "Fake", list))
        }
    }

    private fun server(
        id: String,
        ping: Int,
        speed: Int = 50,
        ip: String = "198.51.100.1",
        port: Int = 1194,
        proto: String = "UDP",
        country: String = "Japan"
    ): VpnServer {
        return VpnServer(
            id = id,
            name = id,
            country = country,
            city = country,
            protocol = VpnProtocol.OPENVPN,
            ping = ping,
            load = 10,
            speed = speed,
            isFree = true,
            providerName = "VPN Gate",
            qualityScore = 50f,
            remoteIp = ip,
            remotePort = port,
            transportProto = proto,
            uptimeSeconds = 50_000L
        )
    }

    @Test
    fun `getFastestServer skips minus one ping and selects lowest positive latency`() = runTest {
        val manager = VpnServerManager(
            FakeProvider(
                listOf(
                    server("broken_ping", ping = -1, speed = 200, ip = "198.51.100.1"),
                    server("slow_srv", ping = 210, speed = 80, ip = "198.51.100.2"),
                    server("fast_srv", ping = 42, speed = 70, ip = "198.51.100.3")
                )
            )
        )

        manager.refreshServers(hasInternet = true, force = true)
        val fastest = manager.getFastestServer()

        assertEquals("fast_srv", fastest?.id)
    }

    @Test
    fun `exponential backoff blacklists failed node and excludes it from candidate queue`() = runTest {
        val manager = VpnServerManager(
            FakeProvider(
                listOf(
                    server("srv_a", ping = 20, ip = "198.51.10.1"),
                    server("srv_b", ping = 35, ip = "203.0.113.2"),
                    server("srv_c", ping = 50, ip = "192.0.2.3")
                )
            )
        )
        manager.refreshServers(hasInternet = true, force = true)

        val now = 1_000_000L
        assertEquals(5 * 60_000L, manager.recordConnectionFailure("srv_a", nowMs = now))
        assertEquals(20 * 60_000L, manager.recordConnectionFailure("srv_a", nowMs = now + 1000))
        assertEquals(120 * 60_000L, manager.recordConnectionFailure("srv_a", nowMs = now + 2000))

        val srvA = manager.getServerById("srv_a")!!
        assertTrue(srvA.isBlacklisted(now + 3000))

        val queue = manager.buildCandidateQueue("srv_a", maxCandidates = 3, nowMs = now + 3000)
        assertFalse(queue.any { it.id == "srv_a" })
        assertEquals(2, queue.size)
        assertNotEquals("srv_a", queue.first().id)
    }

    @Test
    fun `country summaries group active non-blacklisted servers cleanly`() = runTest {
        val manager = VpnServerManager(
            FakeProvider(
                listOf(
                    server("jp_1", ping = 40, ip = "198.51.10.1", country = "Japan").copy(countryShort = "JP"),
                    server("jp_2", ping = 75, ip = "198.51.10.2", country = "Japan").copy(countryShort = "JP"),
                    server("us_1", ping = 120, ip = "203.0.113.5", country = "United States").copy(countryShort = "US")
                )
            )
        )
        manager.refreshServers(hasInternet = true, force = true)
        manager.recordConnectionFailure("jp_2", nowMs = 1_000_000L)

        val summaries = manager.getCountrySummaries(nowMs = 1_001_000L)
        assertEquals(2, summaries.size)
        val japan = summaries.first { it.country == "Japan" }
        assertEquals(1, japan.availableCount)
        assertEquals("JP", japan.countryShort)
        assertEquals("jp_1", japan.bestServerId)
    }
}
