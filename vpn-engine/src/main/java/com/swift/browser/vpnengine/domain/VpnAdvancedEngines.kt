package com.swift.browser.vpnengine.domain

import com.swift.browser.vpnengine.data.model.VpnConnectionMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AiAdvice(
    val title: String,
    val description: String,
    val suggestedAction: String? = null,
    val suggestedMode: VpnConnectionMode? = null
)

class AiVpnAssistant {
    private val _currentAdvice = MutableStateFlow<AiAdvice?>(null)
    val currentAdvice: StateFlow<AiAdvice?> = _currentAdvice.asStateFlow()

    fun analyzeFailure(errorCode: String) {
        val advice = when (errorCode) {
            "NATIVE_CORE_MISSING" -> AiAdvice(
                title = "OpenVPN Core Binary Required",
                description = "Pre-flight relay discovery, CSV parsing, and socket verification succeeded, but native OpenVPN binary (libovpnexec.so) is not bundled in jniLibs yet.",
                suggestedAction = "Integrate OpenVPN Core"
            )
            "PREFLIGHT_FAILED" -> AiAdvice(
                title = "No Reachable Relay Found",
                description = "Top VPN Gate volunteer relays failed pre-flight reachability probes on your current network. Refresh server list or enable Prefer TCP 443.",
                suggestedAction = "Refresh & Probe"
            )
            "HANDSHAKE_TIMEOUT", "TIMEOUT" -> AiAdvice(
                title = "Handshake Timed Out",
                description = "The selected volunteer relay did not complete the TLS handshake within 12s. Try enabling Prefer TCP 443 to bypass UDP filtering.",
                suggestedAction = "Switch Relay"
            )
            "PORT_BLOCKED" -> AiAdvice(
                title = "VPN Port Filtered",
                description = "Your carrier or Wi-Fi network appears to block UDP OpenVPN ports. Enable Prefer TCP 443 (Anti-Block) in Settings.",
                suggestedAction = "Enable TCP 443"
            )
            "STALL_SWITCHED" -> AiAdvice(
                title = "Switched Stalled Relay",
                description = "Traffic stalled for over 10 seconds on the previous volunteer host; Swift VPN automatically rotated to a verified backup relay.",
                suggestedAction = "Dismiss"
            )
            "AUTH_FAILED" -> AiAdvice(
                title = "Authentication Failed",
                description = "Profile credentials or certificate verification failed on the remote endpoint.",
                suggestedAction = "Check Profile"
            )
            "PERMISSION_DENIED" -> AiAdvice(
                title = "Permission Required",
                description = "Android requires explicit VPN permission approval before Swift Browser can establish a tunnel.",
                suggestedAction = "Grant Permission"
            )
            else -> AiAdvice(
                title = "Connection Failed",
                description = "Unable to verify an encrypted tunnel path ($errorCode). Try Quick Connect to probe fresh relays.",
                suggestedAction = "Retry Quick Connect"
            )
        }
        _currentAdvice.value = advice
    }

    fun recommendOptimization(stats: VpnHealthStats, mode: VpnConnectionMode) {
        val advice = if (stats.ping > 220 && mode != VpnConnectionMode.GAMING) {
            AiAdvice(
                title = "High Latency Detected",
                description = "Current relay latency is ${stats.ping}ms. Switch to Gaming mode or rotate servers for lower RTT.",
                suggestedAction = "Enable Gaming Mode",
                suggestedMode = VpnConnectionMode.GAMING
            )
        } else if (stats.packetLoss > 2.0f) {
            AiAdvice(
                title = "Unstable Relay Detected",
                description = "Packet loss reached ${String.format("%.1f", stats.packetLoss)}%. Auto-switch can move to a steadier node.",
                suggestedAction = "Switch Server"
            )
        } else {
            null
        }
        _currentAdvice.value = advice
    }

    fun clearAdvice() {
        _currentAdvice.value = null
    }
}

data class DnsConfig(val id: String, val name: String, val primary: String, val secondary: String)

class DnsManager {
    val providers = listOf(
        DnsConfig("auto", "Automatic (Relay / System)", "", ""),
        DnsConfig("cloudflare", "Cloudflare Privacy", "1.1.1.1", "1.0.0.1"),
        DnsConfig("google", "Google Public DNS", "8.8.8.8", "8.8.4.4"),
        DnsConfig("quad9", "Quad9 Security", "9.9.9.9", "149.112.112.112")
    )

    private val _selectedDns = MutableStateFlow(providers.first())
    val selectedDns: StateFlow<DnsConfig> = _selectedDns.asStateFlow()

    fun setDns(configId: String): DnsConfig {
        val normalized = configId.trim().lowercase()
        val config = providers.find {
            it.id.equals(normalized, ignoreCase = true) ||
                it.name.equals(configId, ignoreCase = true)
        } ?: providers.first()
        _selectedDns.value = config
        return config
    }

    /**
     * Returns explicit DNS IPs to inject into VpnService.Builder & OpenVPN dhcp-option.
     * When set to "auto", defaults to Cloudflare fallback if the relay pushes no DNS so
     * queries never leak to the underlying ISP resolver.
     */
    fun resolveEffectiveDnsAddresses(): List<String> {
        val selected = _selectedDns.value
        return if (selected.id == "auto" || selected.primary.isBlank()) {
            listOf("1.1.1.1", "1.0.0.1")
        } else {
            listOfNotNull(
                selected.primary.takeIf { it.isNotBlank() },
                selected.secondary.takeIf { it.isNotBlank() }
            )
        }
    }
}
