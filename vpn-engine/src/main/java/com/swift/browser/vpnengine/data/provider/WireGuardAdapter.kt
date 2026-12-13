package com.swift.browser.vpnengine.data.provider

import com.swift.browser.vpnengine.data.model.VpnIntegrationType
import com.swift.browser.vpnengine.data.model.VpnProfile
import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnServer
import com.swift.browser.vpnengine.data.parser.VpnGateCsvParser
import com.swift.browser.vpnengine.domain.VpnProfileExporter
import com.swift.browser.vpnengine.domain.VpnProfileImporter
import com.swift.browser.vpnengine.domain.VpnProviderAdapter
import com.swift.browser.vpnengine.domain.VpnProviderDescriptor
import com.wireguard.config.Config
import java.io.BufferedReader
import java.io.File
import java.io.StringReader
import java.util.UUID

data class ParsedWireGuardMetadata(
    val config: Config,
    val endpointHost: String,
    val endpointPort: Int,
    val interfaceAddresses: List<String>,
    val dnsServers: List<String>,
    val allowedIps: List<String>,
    val mtu: Int?
)

class WireGuardAdapter : VpnProviderAdapter, VpnProfileImporter, VpnProfileExporter {
    override val providerId: String = "wireguard"
    override val providerName: String = "WireGuard Tunnel"
    override val supportedProtocols: List<VpnProtocol> = listOf(VpnProtocol.WIREGUARD)

    override val descriptor: VpnProviderDescriptor = VpnProviderDescriptor(
        providerId = providerId,
        providerName = providerName,
        integrationType = VpnIntegrationType.BUILT_IN_VPN,
        supportedProtocols = supportedProtocols,
        description = "Built-in WireGuard userspace/Go tunnel backend via central SwiftVpnService",
        supportsFullDeviceTunnel = true,
        supportsSplitTunnel = true
    )

    override suspend fun getServers(): List<VpnServer> = emptyList()

    override suspend fun parseConfig(file: File): VpnProfile? {
        if (!file.exists() || !file.name.endsWith(".conf", ignoreCase = true)) {
            return null
        }
        val content = runCatching { file.readText() }.getOrNull() ?: return null
        return importProfileFromText(file.nameWithoutExtension, content, file.absolutePath)
    }

    override suspend fun importProfileFromText(
        name: String,
        rawContent: String,
        sourcePath: String
    ): VpnProfile? {
        val meta = parseWireGuardMetadata(rawContent) ?: return null
        val stableId = VpnGateCsvParser.buildStableId(meta.endpointHost, meta.endpointPort, "WG")
        return VpnProfile(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { "WireGuard (${meta.endpointHost})" },
            providerId = providerId,
            serverId = stableId,
            country = "Custom",
            city = "UDP:${meta.endpointPort}",
            protocol = VpnProtocol.WIREGUARD,
            configData = meta.config.toWgQuickString(),
            configPath = sourcePath,
            integrationType = VpnIntegrationType.BUILT_IN_VPN
        )
    }

    override fun exportProfileToFile(profile: VpnProfile, targetDir: File): File? {
        if (profile.protocol != VpnProtocol.WIREGUARD) return null
        val meta = parseWireGuardMetadata(profile.configData) ?: return null
        if (!targetDir.exists()) targetDir.mkdirs()
        val safeName = profile.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "wireguard_profile" }
        val outFile = File(targetDir, "$safeName.conf")
        outFile.writeText(meta.config.toWgQuickString())
        return outFile
    }

    /**
     * Adapter-level check only verifies config validity; actual VPN connections
     * are exclusively coordinated by SwiftVpnService so no adapter can claim a
     * connection without an established TUN interface and verified traffic.
     */
    override suspend fun connect(profile: VpnProfile): Boolean {
        return parseWireGuardMetadata(profile.configData) != null
    }

    override suspend fun disconnect(): Boolean = true

    companion object {
        fun parseWireGuardMetadata(rawContent: String): ParsedWireGuardMetadata? {
            return runCatching {
                val parsed = Config.parse(BufferedReader(StringReader(rawContent.trim())))
                val peer = parsed.peers.firstOrNull { it.endpoint.isPresent } ?: return null
                val endpoint = peer.endpoint.get()
                val addresses = parsed.`interface`.addresses.map { it.toString() }
                if (addresses.isEmpty()) return null
                val dns = parsed.`interface`.dnsServers.mapNotNull { it.hostAddress }
                val allowed = parsed.peers.flatMap { p -> p.allowedIps.map { it.toString() } }
                val mtu = if (parsed.`interface`.mtu.isPresent) parsed.`interface`.mtu.get() else null
                ParsedWireGuardMetadata(
                    config = parsed,
                    endpointHost = endpoint.host,
                    endpointPort = endpoint.port,
                    interfaceAddresses = addresses,
                    dnsServers = dns,
                    allowedIps = allowed,
                    mtu = mtu
                )
            }.getOrNull()
        }

        /**
         * Redacts WireGuard PrivateKey and PresharedKey values before logging or diagnostics export.
         */
        fun redactWireGuardConfig(rawContent: String): String {
            return rawContent.lines().joinToString("\n") { line ->
                val trimmed = line.trim()
                when {
                    trimmed.startsWith("PrivateKey", ignoreCase = true) -> "PrivateKey = [REDACTED]"
                    trimmed.startsWith("PresharedKey", ignoreCase = true) -> "PresharedKey = [REDACTED]"
                    else -> line
                }
            }
        }
    }
}
