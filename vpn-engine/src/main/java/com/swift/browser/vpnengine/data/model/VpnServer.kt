package com.swift.browser.vpnengine.data.model

enum class ProbeStatus {
    UNCHECKED,
    CHECKING,
    LIVE,
    DEAD
}

/**
 * Layered server health states that keep network/protocol reachability strictly
 * separate from actual VPN tunnel establishment and exit-IP verification.
 */
enum class ServerHealthState(val displayLabel: String) {
    NOT_CHECKED("NOT CHECKED"),
    CHECKING("CHECKING"),
    PORT_REACHABLE("PORT REACHABLE"),
    PROTOCOL_RESPONDED("PROTOCOL RESPONDED"),
    AUTHENTICATION_VERIFIED("AUTH VERIFIED"),
    TUNNEL_VERIFIED("TUNNEL VERIFIED"),
    EXIT_IP_VERIFIED("EXIT IP VERIFIED"),
    OFFLINE("OFFLINE"),
    STALE("STALE"),
    UNKNOWN("UNKNOWN"),
    ERROR("ERROR");

    val isReachableOrBetter: Boolean
        get() = this in setOf(
            PORT_REACHABLE,
            PROTOCOL_RESPONDED,
            AUTHENTICATION_VERIFIED,
            TUNNEL_VERIFIED,
            EXIT_IP_VERIFIED
        )

    val isTunnelVerified: Boolean
        get() = this == TUNNEL_VERIFIED || this == EXIT_IP_VERIFIED
}

/**
 * Granular classification for probe and connection failures so single timeouts
 * are distinguished from closed ports, silent UDP drops, or broken egress.
 */
enum class ProbeErrorCategory(val displayReason: String) {
    NONE("None"),
    TEMPORARILY_UNREACHABLE("Temporarily unreachable"),
    PORT_CLOSED("Port closed"),
    PROTOCOL_NOT_RESPONDING("Protocol not responding"),
    AUTH_FAILED("Authentication failed"),
    TUNNEL_ESTABLISHMENT_FAILED("Tunnel establishment failed"),
    TUNNEL_NO_INTERNET_204("Tunnel established but Internet unavailable"),
    EXIT_IP_VERIFICATION_FAILED("Exit IP verification failed")
}

/**
 * Explicit integration classification so Built-in TUN VPN, Browser Proxy,
 * and External VPN App handoffs are never conflated in UI or telemetry.
 */
enum class VpnIntegrationType(val badgeLabel: String) {
    BUILT_IN_VPN("Built-in VPN"),
    BROWSER_PROXY("Browser Proxy"),
    EXTERNAL_VPN_APP("External VPN App");

    val displayName: String
        get() = badgeLabel
}

data class VpnServer(
    val id: String,
    val name: String,
    val country: String,
    val city: String,
    val protocol: VpnProtocol,
    val ping: Int,
    val load: Int,
    val speed: Int,
    val isFree: Boolean,
    val providerName: String,
    var isFavorite: Boolean = false,
    var isRecent: Boolean = false,
    var customLabel: String? = null,
    var qualityScore: Float = 0f,
    var tags: List<String> = emptyList(),
    var openVpnConfigBase64: String? = null,
    val remoteIp: String = "",
    val remotePort: Int = 1194,
    val transportProto: String = "UDP",
    val countryShort: String = "",
    val uptimeSeconds: Long = 0L,
    val totalUsers: Long = 0L,
    val verifiedPingMs: Int? = null,
    val verifiedAtMs: Long = 0L,
    val smartScore: Float = qualityScore,
    val consecutiveFailures: Int = 0,
    val cooldownUntilMs: Long = 0L,
    val operatorName: String = "",
    val probeStatus: ProbeStatus = if (verifiedPingMs != null && verifiedPingMs > 0) ProbeStatus.LIVE else ProbeStatus.UNCHECKED,
    val healthState: ServerHealthState = when (probeStatus) {
        ProbeStatus.CHECKING -> ServerHealthState.CHECKING
        ProbeStatus.LIVE -> if (transportProto.equals("TCP", ignoreCase = true)) {
            ServerHealthState.PORT_REACHABLE
        } else {
            ServerHealthState.PROTOCOL_RESPONDED
        }
        ProbeStatus.DEAD -> ServerHealthState.OFFLINE
        ProbeStatus.UNCHECKED -> ServerHealthState.NOT_CHECKED
    },
    val lastProbeAtMs: Long = verifiedAtMs,
    val lastTunnelVerifiedAtMs: Long = 0L,
    val lastErrorCategory: ProbeErrorCategory = ProbeErrorCategory.NONE,
    val failureCount: Int = consecutiveFailures,
    val integrationType: VpnIntegrationType = VpnIntegrationType.BUILT_IN_VPN
) {
    val effectivePing: Int?
        get() = verifiedPingMs?.takeIf { it > 0 } ?: ping.takeIf { it > 0 }

    val isPreFlightVerified: Boolean
        get() = healthState.isReachableOrBetter ||
            probeStatus == ProbeStatus.LIVE ||
            (verifiedPingMs != null && verifiedPingMs > 0)

    val isDead: Boolean
        get() = healthState == ServerHealthState.OFFLINE ||
            probeStatus == ProbeStatus.DEAD ||
            isBlacklisted()

    fun isBlacklisted(nowMs: Long = System.currentTimeMillis()): Boolean {
        return cooldownUntilMs > nowMs
    }

    fun isProbeStale(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = 30 * 60_000L): Boolean {
        return lastProbeAtMs > 0L && (nowMs - lastProbeAtMs) > maxAgeMs
    }
}

enum class VpnProtocol {
    WIREGUARD,
    OPENVPN,
    PSIPHON,
    EXTERNAL_APP,
    IKEV2,
    CUSTOM
}

data class VpnProvider(
    val id: String,
    val name: String,
    val servers: List<VpnServer>,
    val integrationType: VpnIntegrationType = VpnIntegrationType.BUILT_IN_VPN
)
