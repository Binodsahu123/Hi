package com.swift.browser.vpnengine.domain

import com.swift.browser.vpnengine.data.model.ProbeErrorCategory
import com.swift.browser.vpnengine.data.model.ProbeStatus
import com.swift.browser.vpnengine.data.model.ServerHealthState
import com.swift.browser.vpnengine.data.model.VpnIntegrationType
import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnProvider
import com.swift.browser.vpnengine.data.model.VpnServer
import com.swift.browser.vpnengine.data.provider.ExternalVpnAppProvider
import com.swift.browser.vpnengine.data.provider.OpenVpnAdapter
import com.swift.browser.vpnengine.data.provider.PsiphonProviderAdapter
import com.swift.browser.vpnengine.data.provider.ServerProviderLayer
import com.swift.browser.vpnengine.data.provider.VpnGateProber
import com.swift.browser.vpnengine.data.provider.VpnGateProvider
import com.swift.browser.vpnengine.data.provider.WireGuardAdapter
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiProviderVpnUpgradeTest {

    @Test
    fun `VpnGateProber strictly validates OpenVPN UDP control packet opcodes and rejects arbitrary 9-byte UDP responses`() {
        val prober = VpnGateProber()
        val clientSession = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte())

        // 9-byte arbitrary UDP packet that previously passed the old >= 9 byte heuristic must be rejected
        val arbitraryNineBytes = ByteArray(9) { 0x41 }
        assertFalse(
            prober.isValidOpenVpnControlResponse(
                buffer = arbitraryNineBytes,
                length = arbitraryNineBytes.size,
                expectedClientSessionId = clientSession
            )
        )

        // Valid OpenVPN P_CONTROL_HARD_RESET_SERVER_V2 (opcode 8 -> 0x40), 26 bytes with echoed client session ID at offset 14..21
        val validServerHardReset = ByteArray(26)
        validServerHardReset[0] = (8 shl 3).toByte() // opcode=8, keyId=0
        for (i in 1..8) validServerHardReset[i] = (0xA0 + i).toByte()
        validServerHardReset[9] = 1 // ack array len = 1
        // ack packet ID = 0 (bytes 10..13), remote session ID = clientSession (bytes 14..21)
        System.arraycopy(clientSession, 0, validServerHardReset, 14, 8)

        assertTrue(
            prober.isValidOpenVpnControlResponse(
                buffer = validServerHardReset,
                length = validServerHardReset.size,
                expectedClientSessionId = clientSession
            )
        )

        // Mismatched client session ID in ACK must be rejected
        val wrongSessionAck = validServerHardReset.clone()
        wrongSessionAck[15] = 0x99.toByte()
        assertFalse(
            prober.isValidOpenVpnControlResponse(
                buffer = wrongSessionAck,
                length = wrongSessionAck.size,
                expectedClientSessionId = clientSession
            )
        )
    }

    @Test
    fun `VpnGateProvider enforces HTTPS-only endpoints and rejects insecure HTTP mirror registration`() {
        val provider = VpnGateProvider(primaryEndpoints = VpnGateProvider.DEFAULT_ENDPOINTS)
        assertTrue(VpnGateProvider.DEFAULT_ENDPOINTS.all { it.startsWith("https://") })
        assertFalse(provider.registerMirrorEndpoint("http://www.vpngate.net/api/iphone/"))
        assertTrue(provider.registerMirrorEndpoint("https://mirror.example.org/api/iphone/"))
    }

    @Test
    fun `WireGuardAdapter and VpnProfileValidator validate real Curve25519 config and redact private keys`() {
        val validPrivateKey = "YAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk="
        val validPublicKey = "xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg="

        val validConfig = """
            [Interface]
            PrivateKey = $validPrivateKey
            Address = 10.66.66.2/32
            DNS = 1.1.1.1

            [Peer]
            PublicKey = $validPublicKey
            Endpoint = 198.51.100.42:51820
            AllowedIPs = 0.0.0.0/0, ::/0
        """.trimIndent()

        val validator = VpnProfileValidator()
        val result = validator.validateWireGuardContent(validConfig)
        assertTrue("Expected valid WireGuard config, errors=${result.errors}", result.isValid)
        assertEquals("WIREGUARD", result.protocol)

        val metadata = WireGuardAdapter.parseWireGuardMetadata(validConfig)
        assertNotNull(metadata)
        assertEquals("198.51.100.42", metadata!!.endpointHost)
        assertEquals(51820, metadata.endpointPort)
        assertTrue(metadata.interfaceAddresses.any { it.startsWith("10.66.66.2") })

        val redacted = WireGuardAdapter.redactWireGuardConfig(validConfig)
        assertFalse(redacted.contains(validPrivateKey))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun `ProviderManager registers Built-in VPN, Browser Proxy, and External VPN App providers with truthful integration types`() {
        val pm = ProviderManager().apply {
            registerProvider(OpenVpnAdapter())
            registerProvider(WireGuardAdapter())
            registerProvider(PsiphonProviderAdapter())
            ExternalVpnAppProvider.defaultExternalProviders().forEach { registerProvider(it) }
        }

        val descriptors = pm.providerDescriptors.value
        val openVpn = descriptors.find { it.id == "openvpn" }
        val wireGuard = descriptors.find { it.id == "wireguard" }
        val psiphon = descriptors.find { it.id == "psiphon" }
        val proton = descriptors.find { it.id == "protonvpn" }
        val windscribe = descriptors.find { it.id == "windscribe" }
        val riseup = descriptors.find { it.id == "riseup" }

        assertNotNull(openVpn)
        assertEquals(VpnIntegrationType.BUILT_IN_VPN, openVpn!!.integrationType)

        assertNotNull(wireGuard)
        assertEquals(VpnIntegrationType.BUILT_IN_VPN, wireGuard!!.integrationType)

        assertNotNull(psiphon)
        assertEquals(VpnIntegrationType.BROWSER_PROXY, psiphon!!.integrationType)

        assertNotNull(proton)
        assertEquals(VpnIntegrationType.EXTERNAL_VPN_APP, proton!!.integrationType)

        assertNotNull(windscribe)
        assertEquals(VpnIntegrationType.EXTERNAL_VPN_APP, windscribe!!.integrationType)

        assertNotNull(riseup)
        assertEquals(VpnIntegrationType.EXTERNAL_VPN_APP, riseup!!.integrationType)
    }

    @Test
    fun `VpnServerManager tracks layered health states and error categories`() = runTest {
        val sampleServer = VpnServer(
            id = "srv_1",
            name = "relay1",
            country = "Japan",
            countryShort = "JP",
            city = "Tokyo",
            protocol = VpnProtocol.OPENVPN,
            ping = 30,
            load = 5,
            speed = 100,
            isFree = true,
            providerName = "VPN Gate",
            qualityScore = 80f,
            remoteIp = "198.51.100.10",
            remotePort = 443,
            transportProto = "TCP"
        )
        val fakeLayer = object : ServerProviderLayer {
            override suspend fun fetchProviders(): List<VpnProvider> =
                listOf(VpnProvider("vpngate", "VPN Gate", listOf(sampleServer)))
        }
        val manager = VpnServerManager(fakeLayer)
        manager.refreshServers(hasInternet = true, force = true)

        manager.markServerVerified("srv_1", rttMs = 45, tunnelVerified = true, exitIpVerified = true)
        val verified = manager.getServerById("srv_1")!!
        assertEquals(ServerHealthState.EXIT_IP_VERIFIED, verified.healthState)
        assertEquals(ProbeStatus.LIVE, verified.probeStatus)
        assertTrue(verified.lastTunnelVerifiedAtMs > 0L)

        manager.recordConnectionFailure("srv_1", errorCategory = ProbeErrorCategory.TUNNEL_ESTABLISHMENT_FAILED)
        val failedOnce = manager.getServerById("srv_1")!!
        assertEquals(1, failedOnce.consecutiveFailures)
        assertEquals(ProbeErrorCategory.TUNNEL_ESTABLISHMENT_FAILED, failedOnce.lastErrorCategory)
    }

    @Test
    fun `VpnStateManager redacts private keys and sensitive material from logs`() {
        val stateManager = VpnStateManager()
        val sensitiveLine = "PrivateKey = YAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk= and -----BEGIN PRIVATE KEY-----SECRET_PEM_KEY-----END PRIVATE KEY-----"
        stateManager.addLog(sensitiveLine, "INFO")

        val logged = stateManager.logs.value.first().message
        assertFalse(logged.contains("YAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk="))
        assertFalse(logged.contains("SECRET_PEM_KEY"))
        assertTrue(logged.contains("[REDACTED]") || logged.contains("[PEM_BLOCK_REDACTED]"))
    }

    @Test
    fun `OpenVpnManagementSession parses ics-openvpn unquoted MSG payloads for IFCONFIG ROUTE and DNSSERVER`() = runTest {
        val dummyProcess = ProcessBuilder("sh", "-c", "true").start()
        val dummySocketFile = java.io.File.createTempFile("ovpn_test", ".sock")
        val dummyListener = object : com.swift.browser.vpnengine.service.OpenVpnEventListener {
            override fun onStateChanged(stateName: String, localIp: String?) {}
            override fun onByteCount(bytesIn: Long, bytesOut: Long) {}
            override fun onLog(message: String, level: String) {}
            override fun onProtectFd(fd: java.io.FileDescriptor): Boolean = true
            override fun onTunRequested(
                localAddress: String,
                prefixLength: Int,
                mtu: Int,
                routes: List<Pair<String, Int>>,
                pushedDns: List<String>,
                localIpv6: String?,
                prefixLength6: Int,
                routes6: List<Pair<String, Int>>
            ): android.os.ParcelFileDescriptor? = null
            override fun onProcessExited(exitCode: Int) {}
        }

        // Verify parseTunParameterHint handles exact ics-openvpn libopenvpn.so MSG: payloads
        // (>NEED-OK:Need 'IFCONFIG' confirmation MSG:10.211.1.6 255.255.255.252 1500 top)
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val fakeServerSocket = allocateInstance.invoke(theUnsafe, android.net.LocalServerSocket::class.java) as android.net.LocalServerSocket

        val session = com.swift.browser.vpnengine.service.OpenVpnManagementSession(
            process = dummyProcess,
            serverSocket = fakeServerSocket,
            socketFile = dummySocketFile,
            scope = this,
            listener = dummyListener
        )

        session.parseTunParameterHint("IFCONFIG", "10.211.1.6 255.255.255.252 1500 top")
        assertEquals("10.211.1.6", session.negotiatedIp)
        assertEquals(30, session.negotiatedPrefix)
        assertEquals(1500, session.negotiatedMtu)

        session.parseTunParameterHint("ROUTE", "0.0.0.0 0.0.0.0 10.211.1.5")
        assertTrue(session.negotiatedRoutes.contains("0.0.0.0" to 0))

        // Bypass routes for net_gateway / remote_host must not be added to TUN routes
        session.parseTunParameterHint("ROUTE", "219.100.37.14 255.255.255.255 net_gateway")
        assertFalse(session.negotiatedRoutes.any { it.first == "219.100.37.14" })

        session.parseTunParameterHint("DNSSERVER", "10.211.254.254")
        assertEquals(listOf("10.211.254.254"), session.activeDnsServers)

        dummySocketFile.delete()
    }
}

