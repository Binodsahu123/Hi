package com.swift.browser.vpnengine.domain

import android.content.Context
import com.swift.browser.vpnengine.VpnEngineDependencyContainer
import com.swift.browser.vpnengine.data.model.ServerHealthState
import com.swift.browser.vpnengine.service.OpenVpnManagementBridge
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class VpnDiagnosticsManager(private val context: Context) {
    fun generateDiagnosticsReport(
        logs: List<VpnLogEntry>,
        healthStats: VpnHealthStats,
        securityStatus: VpnSecurityStatus
    ): File {
        val reportDir = File(context.filesDir, "vpn_diagnostics")
        if (!reportDir.exists()) reportDir.mkdirs()

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val reportFile = File(reportDir, "diagnostics_$timestamp.txt")

        val stateManager = VpnEngineDependencyContainer.stateManager
        val serverManager = VpnEngineDependencyContainer.serverManager
        val providerManager = VpnEngineDependencyContainer.providerManager
        val settings = stateManager.settings.value
        val nativeDiag = OpenVpnManagementBridge.inspectNativeRuntime(context)
        stateManager.updateNativeDiagnostics(nativeDiag)

        val servers = serverManager.servers.value
        val totalServers = servers.size
        val verifiedCount = servers.count { it.isPreFlightVerified }
        val blacklistedCount = servers.count { it.isBlacklisted() }
        val healthBreakdown = ServerHealthState.entries.associateWith { state ->
            servers.count { it.healthState == state }
        }

        val sb = StringBuilder()
        sb.appendLine("=== SWIFT BROWSER MULTI-PROVIDER VPN DIAGNOSTICS ===")
        sb.appendLine("Generated: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date())}")
        sb.appendLine("Connection State: ${stateManager.connectionState.value.name}")
        sb.appendLine("Active Integration Type: ${stateManager.activeIntegrationType.value.displayName}")
        sb.appendLine("Active Local Proxy: ${stateManager.activeProxyAddress.value ?: "None"}")
        sb.appendLine("External System VPN Transport Active: ${stateManager.externalSystemVpnActive.value}")
        sb.appendLine("Verified Exit IP: ${stateManager.verifiedExitIp.value ?: "Not Verified"}")
        sb.appendLine("Verified Country: ${stateManager.verifiedCountry.value ?: "Not Verified"}")
        sb.appendLine()

        sb.appendLine("--- NATIVE VPN RUNTIMES (OpenVPN + WireGuard) ---")
        sb.appendLine("Device Primary ABI: ${nativeDiag.primaryAbi}")
        sb.appendLine("Supported Device ABIs: ${nativeDiag.supportedDeviceAbis.joinToString(", ")}")
        sb.appendLine("OpenVPN Status: ${nativeDiag.openVpnStatus.displayLabel}")
        sb.appendLine("OpenVPN Binary Path: ${nativeDiag.openVpnBinaryPath ?: "MISSING"}")
        sb.appendLine("OpenVPN Verified ABIs: ${nativeDiag.openVpnVerifiedAbis.joinToString(", ")}")
        sb.appendLine("WireGuard Status: ${nativeDiag.wireGuardStatus.displayLabel}")
        sb.appendLine("WireGuard Version: ${nativeDiag.wireGuardVersion ?: "Unavailable"}")
        sb.appendLine("WireGuard Verified ABIs: ${nativeDiag.wireGuardVerifiedAbis.joinToString(", ")}")
        sb.appendLine("Checked Native Paths: ${nativeDiag.checkedPaths.joinToString(", ")}")
        sb.appendLine()

        sb.appendLine("--- REGISTERED PROVIDERS ---")
        providerManager.providerDescriptors.value.forEach { desc ->
            sb.appendLine(
                "- ${desc.name} [${desc.id}]: type=${desc.integrationType.displayName}, " +
                    "protocol=${desc.protocol.name}, available=${desc.isAvailable}, note=${desc.statusSummary}"
            )
        }
        sb.appendLine()

        sb.appendLine("--- SERVER POOL & LAYERED HEALTH ---")
        sb.appendLine("Catalog Stale: ${serverManager.isCatalogStale.value}")
        sb.appendLine("Server Pool: total=$totalServers, preflightVerified=$verifiedCount, blacklisted=$blacklistedCount")
        healthBreakdown.forEach { (state, count) ->
            if (count > 0) {
                sb.appendLine("  ${state.displayLabel}: $count")
            }
        }
        sb.appendLine()

        sb.appendLine("--- SETTINGS ---")
        sb.appendLine("Mode: ${settings.connectionMode.name}")
        sb.appendLine("DNS: ${settings.selectedDns}")
        sb.appendLine("Browser-Only Split Tunnel: ${settings.splitTunneling && settings.browserOnlyMode}")
        sb.appendLine("Prefer TCP 443: ${settings.preferTcp443}")
        sb.appendLine("WebRTC Leak Lock: ${settings.blockWebRtcLeaks}")
        sb.appendLine("Kill Switch: ${settings.killSwitch}")
        sb.appendLine("Auto Connect/Failover: ${settings.autoConnect}")
        sb.appendLine()

        sb.appendLine("--- HEALTH STATS ---")
        sb.appendLine("Status: ${healthStats.status}")
        sb.appendLine("Tunnel Health: ${healthStats.tunnelHealth}")
        sb.appendLine("Ping: ${healthStats.ping}ms")
        sb.appendLine("Packet Loss: ${healthStats.packetLoss}%")
        sb.appendLine("Stability: ${healthStats.stability}")
        sb.appendLine()

        sb.appendLine("--- SECURITY STATUS ---")
        sb.appendLine("Encryption Active: ${securityStatus.encryptionActive}")
        sb.appendLine("DNS Leak Protected: ${securityStatus.dnsLeakProtected}")
        sb.appendLine("IPv6 Protected: ${securityStatus.ipv6LeakProtected}")
        sb.appendLine("WebRTC Protected: ${securityStatus.webrtcLeakProtected}")
        sb.appendLine("Overall Score: ${securityStatus.overallScore}/100")
        sb.appendLine()

        sb.appendLine("--- RECENT LOGS (REDACTED) ---")
        logs.forEach { log ->
            val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(log.timestamp))
            val safeMessage = VpnStateManager.redactSensitiveLog(log.message)
            sb.appendLine("[$time] ${log.type}: $safeMessage")
        }

        reportFile.writeText(sb.toString())
        return reportFile
    }
}
