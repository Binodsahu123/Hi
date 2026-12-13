package com.swift.browser.vpnengine.data.provider

import com.swift.browser.vpnengine.data.model.VpnIntegrationType
import com.swift.browser.vpnengine.data.model.VpnProfile
import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnServer
import com.swift.browser.vpnengine.domain.VpnProviderAdapter
import com.swift.browser.vpnengine.domain.VpnProviderDescriptor
import java.io.File
import java.util.UUID

/**
 * Backward-compatible registry adapter delegating to WireGuardAdapter.
 */
class WireGuardConfigParserAdapter : VpnProviderAdapter {
    private val delegate = WireGuardAdapter()

    override val providerId: String = delegate.providerId
    override val providerName: String = delegate.providerName
    override val supportedProtocols: List<VpnProtocol> = delegate.supportedProtocols
    override val descriptor: VpnProviderDescriptor = delegate.descriptor

    override suspend fun getServers(): List<VpnServer> = emptyList()

    override suspend fun parseConfig(file: File): VpnProfile? = delegate.parseConfig(file)

    override suspend fun connect(profile: VpnProfile): Boolean = delegate.connect(profile)

    override suspend fun disconnect(): Boolean = true
}

/**
 * Psiphon Provider Adapter with strict capability separation:
 * - Exposes "Psiphon Browser Proxy" mode (local HTTP/SOCKS proxy routing for Swift Browser
 *   with WebRTC non-proxied UDP leak blocking and honest DNS/IPv6 disclosures).
 * - Never claims full-device VPN protection when operating in Browser Proxy mode.
 * - Never fabricates an OpenVPN profile for Psiphon.
 */
class PsiphonProviderAdapter(
    val defaultLocalHttpProxyHost: String = "127.0.0.1",
    val defaultLocalHttpProxyPort: Int = 8080,
    val defaultLocalSocksProxyPort: Int = 1080
) : VpnProviderAdapter {
    override val providerId: String = "psiphon"
    override val providerName: String = "Psiphon Browser Proxy"
    override val supportedProtocols: List<VpnProtocol> = listOf(VpnProtocol.PSIPHON)

    override val descriptor: VpnProviderDescriptor = VpnProviderDescriptor(
        providerId = providerId,
        providerName = providerName,
        integrationType = VpnIntegrationType.BROWSER_PROXY,
        supportedProtocols = supportedProtocols,
        description = "Routes Swift Browser HTTP/HTTPS traffic through a verified local Psiphon proxy (127.0.0.1:8080/1080) with WebRTC UDP leak lock. Does not claim full-device TUN protection.",
        externalPackageName = "com.psiphon3",
        officialWebsiteUrl = "https://psiphon.ca/en/download.html",
        supportsFullDeviceTunnel = false,
        supportsSplitTunnel = true
    )

    override suspend fun getServers(): List<VpnServer> = emptyList()

    override suspend fun parseConfig(file: File): VpnProfile? {
        if (!file.exists()) return null
        val content = runCatching { file.readText().trim() }.getOrNull() ?: return null
        if (!isValidPsiphonConfig(content)) return null
        val (host, port) = extractProxyEndpoint(content)
        return VpnProfile(
            id = UUID.randomUUID().toString(),
            name = file.nameWithoutExtension.ifBlank { "Psiphon Proxy ($host:$port)" },
            providerId = providerId,
            serverId = "psiphon_${host}_$port",
            country = "Auto",
            city = "HTTP Proxy $host:$port",
            protocol = VpnProtocol.PSIPHON,
            configData = content,
            configPath = file.absolutePath,
            integrationType = VpnIntegrationType.BROWSER_PROXY
        )
    }

    fun buildDefaultBrowserProxyProfile(
        proxyHost: String = defaultLocalHttpProxyHost,
        httpPort: Int = defaultLocalHttpProxyPort
    ): VpnProfile {
        val safeHost = proxyHost.trim().ifBlank { "127.0.0.1" }
        val safePort = httpPort.coerceIn(1, 65535)
        val jsonConfig = """{"LocalHttpProxyAddress":"$safeHost:$safePort","LocalSocksProxyPort":$defaultLocalSocksProxyPort,"Mode":"BrowserProxy"}"""
        return VpnProfile(
            id = "psiphon_browser_proxy_${safeHost}_$safePort",
            name = "Psiphon Browser Proxy ($safeHost:$safePort)",
            providerId = providerId,
            serverId = "psiphon_${safeHost}_$safePort",
            country = "Auto Region",
            city = "Browser Proxy • $safeHost:$safePort",
            protocol = VpnProtocol.PSIPHON,
            configData = jsonConfig,
            integrationType = VpnIntegrationType.BROWSER_PROXY
        )
    }

    override suspend fun connect(profile: VpnProfile): Boolean {
        return isValidPsiphonConfig(profile.configData)
    }

    override suspend fun disconnect(): Boolean = true

    companion object {
        fun isValidPsiphonConfig(content: String): Boolean {
            val trimmed = content.trim()
            if (trimmed.isEmpty()) return false
            return (trimmed.startsWith("{") && trimmed.endsWith("}") &&
                (trimmed.contains("PropagationChannelId", ignoreCase = true) ||
                    trimmed.contains("LocalHttpProxy", ignoreCase = true) ||
                    trimmed.contains("SponsorId", ignoreCase = true))) ||
                trimmed.startsWith("http://127.0.0.1:", ignoreCase = true) ||
                trimmed.startsWith("socks5://127.0.0.1:", ignoreCase = true)
        }

        fun extractProxyEndpoint(configData: String): Pair<String, Int> {
            val hostPortRegex = Regex("""(?:LocalHttpProxyAddress|http://|socks5://)["'\s:]*([0-9a-zA-Z.-]+):([0-9]{2,5})""", RegexOption.IGNORE_CASE)
            val match = hostPortRegex.find(configData)
            if (match != null) {
                val host = match.groupValues[1].ifBlank { "127.0.0.1" }
                val port = match.groupValues[2].toIntOrNull()?.coerceIn(1, 65535) ?: 8080
                return host to port
            }
            val portOnlyRegex = Regex("""LocalHttpProxyPort["'\s:]+([0-9]{2,5})""", RegexOption.IGNORE_CASE)
            val portMatch = portOnlyRegex.find(configData)
            if (portMatch != null) {
                val port = portMatch.groupValues[1].toIntOrNull()?.coerceIn(1, 65535) ?: 8080
                return "127.0.0.1" to port
            }
            return "127.0.0.1" to 8080
        }

        /**
         * Redacts sensitive Psiphon SponsorId, PropagationChannelId, or TargetServerEntry credentials from logs.
         */
        fun redactPsiphonLog(line: String): String {
            return line
                .replace(Regex("""("?(?:PropagationChannelId|SponsorId|RemoteServerListSignaturePublicKey|TargetServerEntry|ObfuscatedKeyword)"?\s*:\s*)"[^"]*"""", RegexOption.IGNORE_CASE), "$1\"[REDACTED]\"")
        }
    }
}

/**
 * Verified External VPN App Adapter for third-party free VPN providers
 * (Proton VPN, Windscribe, RiseupVPN, PrivadoVPN) where scraping private APIs
 * or bundling proprietary credentials is prohibited.
 *
 * Truthfully labeled as [VpnIntegrationType.EXTERNAL_VPN_APP]. Never simulates a built-in tunnel.
 */
class ExternalVpnAppProvider(
    override val providerId: String,
    override val providerName: String,
    val packageName: String,
    val websiteUrl: String,
    val summaryText: String
) : VpnProviderAdapter {
    override val supportedProtocols: List<VpnProtocol> = listOf(VpnProtocol.EXTERNAL_APP)

    override val descriptor: VpnProviderDescriptor = VpnProviderDescriptor(
        providerId = providerId,
        providerName = providerName,
        integrationType = VpnIntegrationType.EXTERNAL_VPN_APP,
        supportedProtocols = supportedProtocols,
        description = summaryText,
        externalPackageName = packageName,
        officialWebsiteUrl = websiteUrl,
        supportsFullDeviceTunnel = false,
        supportsSplitTunnel = false
    )

    override suspend fun getServers(): List<VpnServer> = emptyList()

    override suspend fun parseConfig(file: File): VpnProfile? = null

    /**
     * External VPN apps manage their own tunnel process; Swift Browser never marks
     * an external app handoff as a built-in Swift VPN connection.
     */
    override suspend fun connect(profile: VpnProfile): Boolean = false

    override suspend fun disconnect(): Boolean = true

    companion object {
        fun defaultExternalProviders(): List<ExternalVpnAppProvider> = listOf(
            ExternalVpnAppProvider(
                providerId = "protonvpn",
                providerName = "Proton VPN",
                packageName = "ch.protonvpn.android",
                websiteUrl = "https://protonvpn.com/download-android",
                summaryText = "External VPN App integration (or import official Proton .ovpn / WireGuard .conf in Profiles)."
            ),
            ExternalVpnAppProvider(
                providerId = "windscribe",
                providerName = "Windscribe VPN",
                packageName = "com.windscribe.vpn",
                websiteUrl = "https://windscribe.com/download",
                summaryText = "External VPN App integration (or import official Windscribe .ovpn / WireGuard .conf in Profiles)."
            ),
            ExternalVpnAppProvider(
                providerId = "riseup",
                providerName = "RiseupVPN",
                packageName = "se.leap.bitmaskclient",
                websiteUrl = "https://riseup.net/en/vpn",
                summaryText = "External VPN App integration with official LEAP/RiseupVPN Android client."
            ),
            ExternalVpnAppProvider(
                providerId = "privadovpn",
                providerName = "PrivadoVPN",
                packageName = "io.privado.android",
                websiteUrl = "https://privadovpn.com/software/android/",
                summaryText = "External VPN App integration (or import official PrivadoVPN .ovpn / WireGuard .conf in Profiles)."
            )
        )
    }
}
