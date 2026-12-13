package com.swift.browser.vpnengine.service

import com.swift.browser.vpnengine.data.provider.PsiphonProviderAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit

sealed class PsiphonStartOutcome {
    data class Running(
        val session: PsiphonProxySession,
        val verifiedExitIp: String?,
        val rttMs: Int
    ) : PsiphonStartOutcome()
    data class Failed(val reason: String) : PsiphonStartOutcome()
}

/**
 * Verifies and manages a Psiphon Browser Proxy session (`VpnIntegrationType.BROWSER_PROXY`).
 *
 * Crucial Technical Distinction:
 * - Following the official Psiphon TunneledWebView architecture, Browser Proxy mode routes
 *   Swift Browser HTTP/HTTPS traffic through a verified local Psiphon HTTP proxy endpoint.
 * - Never claims full-device TUN VPN protection, DNS leak protection, or IPv6 leak protection.
 * - Activates WebRTC non-proxied UDP blocking (`shouldBlockWebRtcNonProxiedUdp()`) while connected.
 */
object PsiphonProxyBackend {

    suspend fun verifyAndStartBrowserProxy(rawConfigData: String): PsiphonStartOutcome = withContext(Dispatchers.IO) {
        val (proxyHost, proxyPort) = PsiphonProviderAdapter.extractProxyEndpoint(rawConfigData)

        // 1. Verify the local Psiphon HTTP proxy listener is genuinely reachable
        val tcpReachable = runCatching {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(proxyHost, proxyPort), 2500)
                true
            }
        }.getOrDefault(false)

        if (!tcpReachable) {
            return@withContext PsiphonStartOutcome.Failed(
                "Psiphon local HTTP proxy ($proxyHost:$proxyPort) is not listening. " +
                    "Start Psiphon tunnel-core or launch the Psiphon app first."
            )
        }

        // 2. Verify real HTTP 204 & public Exit-IP egress through the Psiphon HTTP proxy
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyHost, proxyPort))
        val client = OkHttpClient.Builder()
            .proxy(proxy)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()

        val startNs = System.nanoTime()
        val ok204 = runCatching {
            val req = Request.Builder()
                .url("https://connectivitycheck.gstatic.com/generate_204")
                .header("Connection", "close")
                .build()
            client.newCall(req).execute().use { resp ->
                resp.code == 204 || resp.isSuccessful
            }
        }.getOrDefault(false)

        val rttMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
        if (!ok204) {
            return@withContext PsiphonStartOutcome.Failed(
                "Psiphon proxy ($proxyHost:$proxyPort) accepted socket but failed HTTPS 204 tunnel verification."
            )
        }

        val exitIp = runCatching {
            val req = Request.Builder().url("https://api.ipify.org").build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string()?.trim()?.takeIf { it.length in 7..45 } else null
            }
        }.getOrNull()

        PsiphonStartOutcome.Running(
            session = PsiphonProxySession(proxyHost = proxyHost, proxyPort = proxyPort, proxyClient = client),
            verifiedExitIp = exitIp,
            rttMs = rttMs
        )
    }
}

class PsiphonProxySession(
    val proxyHost: String,
    val proxyPort: Int,
    private val proxyClient: OkHttpClient
) {
    @Volatile
    var isStopped: Boolean = false
        private set

    val proxyAddressString: String
        get() = "$proxyHost:$proxyPort"

    fun checkLiveness204(): Pair<Boolean, Int> {
        if (isStopped) return false to 0
        val startNs = System.nanoTime()
        val ok = runCatching {
            val req = Request.Builder()
                .url("https://connectivitycheck.gstatic.com/generate_204")
                .header("Connection", "close")
                .build()
            proxyClient.newCall(req).execute().use { resp ->
                resp.code == 204 || resp.isSuccessful
            }
        }.getOrDefault(false)
        val rtt = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
        return ok to rtt
    }

    fun stop() {
        isStopped = true
    }
}
