package com.swift.browser.vpnengine.data.provider

import com.swift.browser.vpnengine.data.model.VpnIntegrationType
import com.swift.browser.vpnengine.data.model.VpnProfile
import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnServer
import com.swift.browser.vpnengine.data.parser.OvpnConfigSanitizer
import com.swift.browser.vpnengine.data.parser.VpnGateCsvParser
import com.swift.browser.vpnengine.domain.VpnProfileExporter
import com.swift.browser.vpnengine.domain.VpnProfileImporter
import com.swift.browser.vpnengine.domain.VpnProviderAdapter
import com.swift.browser.vpnengine.domain.VpnProviderDescriptor
import java.io.File
import java.util.UUID

class OpenVpnAdapter : VpnProviderAdapter, VpnProfileImporter, VpnProfileExporter {
    override val providerId: String = "openvpn"
    override val providerName: String = "OpenVPN Tunnel"
    override val supportedProtocols: List<VpnProtocol> = listOf(VpnProtocol.OPENVPN)

    override val descriptor: VpnProviderDescriptor = VpnProviderDescriptor(
        providerId = providerId,
        providerName = providerName,
        integrationType = VpnIntegrationType.BUILT_IN_VPN,
        supportedProtocols = supportedProtocols,
        description = "Built-in OpenVPN 2.6 native tunnel engine (libovpnexec.so) via central SwiftVpnService",
        supportsFullDeviceTunnel = true,
        supportsSplitTunnel = true
    )

    override suspend fun getServers(): List<VpnServer> = emptyList()

    override suspend fun parseConfig(file: File): VpnProfile? {
        if (!file.exists() || !file.name.endsWith(".ovpn", ignoreCase = true)) {
            return null
        }
        val rawContent = runCatching { file.readText() }.getOrNull() ?: return null
        return importProfileFromText(file.nameWithoutExtension, rawContent, file.absolutePath)
    }

    override suspend fun importProfileFromText(
        name: String,
        rawContent: String,
        sourcePath: String
    ): VpnProfile? {
        val sanitized = OvpnConfigSanitizer.sanitize(rawContent, requireInlineCa = false)
        if (!sanitized.isValid) {
            return null
        }

        val remoteIp = sanitized.remoteHost ?: "custom"
        val remotePort = sanitized.remotePort ?: 1194
        val proto = sanitized.transportProto ?: "UDP"
        val stableServerId = VpnGateCsvParser.buildStableId(remoteIp, remotePort, proto)

        return VpnProfile(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { "OpenVPN ($remoteIp)" },
            providerId = providerId,
            serverId = stableServerId,
            country = "Custom",
            city = "$proto:$remotePort",
            protocol = VpnProtocol.OPENVPN,
            configData = sanitized.sanitizedConfig,
            configPath = sourcePath,
            integrationType = VpnIntegrationType.BUILT_IN_VPN
        )
    }

    override fun exportProfileToFile(profile: VpnProfile, targetDir: File): File? {
        if (profile.protocol != VpnProtocol.OPENVPN) return null
        val sanitized = OvpnConfigSanitizer.sanitize(profile.configData, requireInlineCa = false)
        if (!sanitized.isValid) return null
        if (!targetDir.exists()) targetDir.mkdirs()
        val safeName = profile.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "openvpn_profile" }
        val outFile = File(targetDir, "$safeName.ovpn")
        outFile.writeText(sanitized.sanitizedConfig)
        return outFile
    }

    override suspend fun connect(profile: VpnProfile): Boolean {
        val sanitized = OvpnConfigSanitizer.sanitize(profile.configData, requireInlineCa = false)
        return sanitized.isValid
    }

    override suspend fun disconnect(): Boolean = true
}
