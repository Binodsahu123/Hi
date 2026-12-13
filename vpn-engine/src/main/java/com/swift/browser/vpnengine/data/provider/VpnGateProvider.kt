package com.swift.browser.vpnengine.data.provider

import android.util.Log
import com.swift.browser.vpnengine.data.model.VpnIntegrationType
import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnProvider
import com.swift.browser.vpnengine.data.model.VpnServer
import com.swift.browser.vpnengine.data.parser.OvpnConfigSanitizer
import com.swift.browser.vpnengine.data.parser.VpnGateCsvParser
import com.swift.browser.vpnengine.data.parser.VpnGateHtmlParser
import com.swift.browser.vpnengine.data.parser.VpnGateJsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class VpnGateFetchResult(
    val servers: List<VpnServer>,
    val etag: String? = null,
    val notModified: Boolean = false,
    val sourceUrl: String? = null,
    val skippedMalformedRows: Int = 0,
    val sanitizedDirectiveCount: Int = 0,
    val errorMessage: String? = null
)

/**
 * Multi-source dynamic VPN Gate fetcher enforcing strict HTTPS transport:
 * 1) Official VPN Gate CSV API over HTTPS
 * 2) Validated HTTPS JSON / CSV mirror endpoints (auto-detects .json vs CSV)
 * 3) Direct https://www.vpngate.net/en/ HTML fallback + per-relay HTTPS .ovpn fetch
 *
 * Never silently downgrades HTTPS connections to insecure HTTP.
 */
class VpnGateProvider(
    private val okHttpClient: OkHttpClient = defaultOkHttpClient(),
    private val primaryEndpoints: List<String> = DEFAULT_ENDPOINTS,
    private val htmlFallbackUrl: String = HTML_FALLBACK_URL
) : ServerProviderLayer {

    private val customMirrors = mutableListOf<String>()

    /**
     * Registers a custom feed mirror. Strictly requires an HTTPS URL;
     * plain HTTP URLs are rejected to prevent silent downgrade attacks.
     */
    fun registerMirrorEndpoint(url: String): Boolean {
        val clean = url.trim()
        if (!clean.startsWith("https://", ignoreCase = true)) {
            runCatching { Log.w(TAG, "Rejected non-HTTPS mirror endpoint: $clean") }
            return false
        }
        if (!customMirrors.contains(clean)) {
            customMirrors.add(clean)
        }
        return true
    }

    override suspend fun fetchProviders(): List<VpnProvider> {
        val result = fetchWithMetadata(cachedEtag = null)
        if (result.servers.isEmpty()) return emptyList()
        return listOf(
            VpnProvider(
                id = "vpngate",
                name = "VPN Gate Public Relay Servers",
                servers = result.servers,
                integrationType = VpnIntegrationType.BUILT_IN_VPN
            )
        )
    }

    suspend fun fetchWithMetadata(cachedEtag: String? = null): VpnGateFetchResult = withContext(Dispatchers.IO) {
        val candidates = (primaryEndpoints + customMirrors)
            .map { it.trim() }
            .filter { it.startsWith("https://", ignoreCase = true) }
            .distinct()

        var lastError: String? = null

        for ((index, endpoint) in candidates.withIndex()) {
            if (index > 0) {
                val backoffMs = (1000L shl (index - 1).coerceAtMost(2)).coerceAtMost(4000L)
                delay(backoffMs)
            }

            try {
                val requestBuilder = Request.Builder()
                    .url(endpoint)
                    .header("User-Agent", "SwiftBrowser-VPNGate/2.0 (Android)")
                    .header("Accept", "application/json,text/csv,text/plain,*/*")

                if (!cachedEtag.isNullOrBlank()) {
                    requestBuilder.header("If-None-Match", cachedEtag)
                }

                okHttpClient.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.code == 304) {
                        Log.i(TAG, "VPN Gate feed unchanged (HTTP 304) from $endpoint")
                        return@withContext VpnGateFetchResult(
                            servers = emptyList(),
                            etag = cachedEtag,
                            notModified = true,
                            sourceUrl = endpoint
                        )
                    }

                    if (!response.isSuccessful) {
                        lastError = "HTTP ${response.code} from $endpoint"
                        Log.w(TAG, lastError ?: "HTTP error")
                        return@use
                    }

                    val body = response.body?.string().orEmpty()
                    if (body.isBlank()) {
                        lastError = "Empty feed body from $endpoint"
                        return@use
                    }

                    val trimmed = body.trimStart()
                    if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                        val jsonServers = VpnGateJsonParser.parse(body)
                            .filter { isValidServerEndpoint(it) }
                        if (jsonServers.isNotEmpty()) {
                            return@withContext VpnGateFetchResult(
                                servers = jsonServers,
                                etag = response.header("ETag"),
                                sourceUrl = endpoint
                            )
                        }
                    }

                    val parseSummary = VpnGateCsvParser.parse(body)
                    val validatedServers = parseSummary.servers.filter { isValidServerEndpoint(it) }
                    if (validatedServers.isNotEmpty()) {
                        return@withContext VpnGateFetchResult(
                            servers = validatedServers,
                            etag = response.header("ETag"),
                            sourceUrl = endpoint,
                            skippedMalformedRows = parseSummary.skippedMalformedRows + (parseSummary.servers.size - validatedServers.size),
                            sanitizedDirectiveCount = parseSummary.sanitizedDirectiveCount
                        )
                    }
                    lastError = "No valid OpenVPN servers parsed from $endpoint"
                }
            } catch (e: Exception) {
                lastError = "${e.javaClass.simpleName}: ${e.message}"
                Log.w(TAG, "VPN Gate fetch failed for $endpoint -> $lastError")
            }
        }

        // Website HTTPS HTML fallback if /api/iphone/ endpoints failed
        if (htmlFallbackUrl.startsWith("https://", ignoreCase = true)) {
            val htmlResult = fetchFromHtmlListing(htmlFallbackUrl)
            if (htmlResult.servers.isNotEmpty()) {
                return@withContext htmlResult
            }
            return@withContext VpnGateFetchResult(
                servers = emptyList(),
                errorMessage = lastError ?: htmlResult.errorMessage ?: "Unable to reach vpngate.net over HTTPS"
            )
        }

        VpnGateFetchResult(
            servers = emptyList(),
            errorMessage = lastError ?: "Unable to reach vpngate.net over HTTPS"
        )
    }

    private fun isValidServerEndpoint(server: VpnServer): Boolean {
        if (server.remoteIp.isBlank() || server.remotePort !in 1..65535) return false
        if (server.openVpnConfigBase64.isNullOrBlank()) return false
        return true
    }

    private suspend fun fetchFromHtmlListing(url: String): VpnGateFetchResult = coroutineScope {
        return@coroutineScope try {
            val html = okHttpClient.newCall(
                Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36")
                    .build()
            ).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
            }

            if (html.isBlank()) {
                return@coroutineScope VpnGateFetchResult(emptyList(), errorMessage = "Empty HTML response from $url")
            }

            val candidates = VpnGateHtmlParser.extractCandidates(html, url)
                .filter { it.downloadConfigUrl.startsWith("https://", ignoreCase = true) }
                .take(40)
            if (candidates.isEmpty()) {
                return@coroutineScope VpnGateFetchResult(emptyList(), errorMessage = "No HTTPS relays found in HTML listing")
            }

            val semaphore = Semaphore(8)
            val resolved = candidates.map { item ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        fetchSingleOvpnFromWebsite(item)
                    }
                }
            }.awaitAll().filterNotNull()

            VpnGateFetchResult(
                servers = resolved,
                sourceUrl = url,
                errorMessage = if (resolved.isEmpty()) "Unable to download .ovpn configs from HTTPS HTML links" else null
            )
        } catch (e: Exception) {
            VpnGateFetchResult(emptyList(), errorMessage = "HTML fallback failed: ${e.message}")
        }
    }

    private fun fetchSingleOvpnFromWebsite(item: com.swift.browser.vpnengine.data.parser.HtmlVpnGateCandidate): VpnServer? {
        if (!item.downloadConfigUrl.startsWith("https://", ignoreCase = true)) return null
        return runCatching {
            val rawOvpn = okHttpClient.newCall(
                Request.Builder().url(item.downloadConfigUrl).build()
            ).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
            }
            if (rawOvpn.isBlank()) return@runCatching null

            val sanitized = OvpnConfigSanitizer.sanitize(rawOvpn, requireInlineCa = true)
            if (!sanitized.isValid) return@runCatching null

            val ip = sanitized.remoteHost ?: item.ip
            val port = sanitized.remotePort ?: item.tcpPort ?: item.udpPort ?: 1194
            val proto = sanitized.transportProto ?: if (item.tcpPort != null) "TCP" else "UDP"
            val stableId = VpnGateCsvParser.buildStableId(ip, port, proto)
            val b64 = VpnGateCsvParser.encodeBase64(sanitized.sanitizedConfig.toByteArray(Charsets.UTF_8))

            VpnServer(
                id = stableId,
                name = item.fqdn.ifBlank { ip },
                country = item.countryHint,
                city = if (item.countryShort.isNotBlank()) "${item.countryShort} • $proto:$port" else "$proto:$port",
                protocol = VpnProtocol.OPENVPN,
                ping = item.pingMs,
                load = item.sessions,
                speed = item.speedMbps,
                isFree = true,
                providerName = "VPN Gate",
                qualityScore = 40f,
                tags = listOf("VPN Gate", "OpenVPN", "$proto:$port", item.countryShort)
                    .filter { it.isNotBlank() }
                    .distinct(),
                openVpnConfigBase64 = b64,
                remoteIp = ip,
                remotePort = port,
                transportProto = proto,
                countryShort = item.countryShort
            )
        }.getOrNull()
    }

    companion object {
        private const val TAG = "VpnGateProvider"
        private const val HTML_FALLBACK_URL = "https://www.vpngate.net/en/"

        // Strict HTTPS-only default endpoints (never silently downgrade to http://)
        val DEFAULT_ENDPOINTS = listOf(
            "https://www.vpngate.net/api/iphone/"
        )

        fun defaultOkHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}
