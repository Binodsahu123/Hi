package com.swift.browser.vpnengine.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import com.swift.browser.vpnengine.data.model.ProbeErrorCategory
import com.swift.browser.vpnengine.data.model.ProbeStatus
import com.swift.browser.vpnengine.data.model.ServerHealthState
import com.swift.browser.vpnengine.data.model.VpnProfile
import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnServer

@Entity(tableName = "vpn_gate_servers")
data class CachedVpnServerEntity(
    @PrimaryKey val id: String,
    val name: String,
    val country: String,
    val city: String,
    val protocolName: String,
    val ping: Int,
    val load: Int,
    val speed: Int,
    val isFree: Boolean,
    val providerName: String,
    val qualityScore: Float,
    val tagsJoined: String,
    val openVpnConfigBase64: String?,
    val remoteIp: String,
    val remotePort: Int,
    val transportProto: String,
    val countryShort: String,
    val uptimeSeconds: Long,
    val totalUsers: Long,
    val smartScore: Float,
    val operatorName: String,
    val cachedAtMs: Long
) {
    fun toDomain(
        health: ServerHealthEntity? = null,
        isFavorite: Boolean = false,
        isRecent: Boolean = false,
        customLabel: String? = null
    ): VpnServer {
        val proto = runCatching { VpnProtocol.valueOf(protocolName) }.getOrDefault(VpnProtocol.OPENVPN)
        val tags = if (tagsJoined.isBlank()) emptyList() else tagsJoined.split("|").filter { it.isNotBlank() }
        val nowMs = System.currentTimeMillis()
        val isBlacklistedNow = (health?.cooldownUntilMs ?: 0L) > nowMs

        val parsedHealthState = health?.lastHealthState
            ?.let { raw -> runCatching { ServerHealthState.valueOf(raw) }.getOrNull() }
            ?: when {
                isBlacklistedNow -> ServerHealthState.OFFLINE
                health?.lastCheckReachable == true -> {
                    if (transportProto.equals("TCP", ignoreCase = true)) {
                        ServerHealthState.PORT_REACHABLE
                    } else {
                        ServerHealthState.PROTOCOL_RESPONDED
                    }
                }
                health?.lastCheckReachable == false && (health.consecutiveFailures >= 2) -> ServerHealthState.OFFLINE
                else -> ServerHealthState.NOT_CHECKED
            }

        val probeTimestamp = health?.lastProbeAtMs?.takeIf { it > 0L } ?: health?.lastVerifiedAtMs ?: 0L
        val effectiveHealthState = when {
            isBlacklistedNow -> ServerHealthState.OFFLINE
            parsedHealthState.isReachableOrBetter && probeTimestamp > 0L && (nowMs - probeTimestamp) > STALE_THRESHOLD_MS ->
                ServerHealthState.STALE
            else -> parsedHealthState
        }

        val parsedErrorCategory = health?.lastErrorCategory
            ?.let { raw -> runCatching { ProbeErrorCategory.valueOf(raw) }.getOrNull() }
            ?: ProbeErrorCategory.NONE

        val resolvedProbeStatus = when {
            effectiveHealthState == ServerHealthState.OFFLINE || isBlacklistedNow -> ProbeStatus.DEAD
            effectiveHealthState.isReachableOrBetter || health?.lastCheckReachable == true -> ProbeStatus.LIVE
            health?.lastCheckReachable == false && (health.consecutiveFailures >= 2) -> ProbeStatus.DEAD
            else -> ProbeStatus.UNCHECKED
        }

        return VpnServer(
            id = id,
            name = name,
            country = country,
            city = city,
            protocol = proto,
            ping = ping,
            load = load,
            speed = speed,
            isFree = isFree,
            providerName = providerName,
            isFavorite = isFavorite,
            isRecent = isRecent,
            customLabel = customLabel,
            qualityScore = qualityScore,
            tags = tags,
            openVpnConfigBase64 = openVpnConfigBase64,
            remoteIp = remoteIp,
            remotePort = remotePort,
            transportProto = transportProto,
            countryShort = countryShort,
            uptimeSeconds = uptimeSeconds,
            totalUsers = totalUsers,
            verifiedPingMs = health?.lastVerifiedPingMs,
            verifiedAtMs = health?.lastVerifiedAtMs ?: 0L,
            smartScore = smartScore,
            consecutiveFailures = health?.consecutiveFailures ?: 0,
            cooldownUntilMs = health?.cooldownUntilMs ?: 0L,
            operatorName = operatorName,
            probeStatus = resolvedProbeStatus,
            healthState = effectiveHealthState,
            lastProbeAtMs = probeTimestamp,
            lastTunnelVerifiedAtMs = health?.lastTunnelVerifiedAtMs ?: 0L,
            lastErrorCategory = parsedErrorCategory,
            failureCount = health?.failureCount ?: health?.consecutiveFailures ?: 0
        )
    }

    companion object {
        const val STALE_THRESHOLD_MS = 30 * 60_000L

        fun fromDomain(server: VpnServer, cachedAtMs: Long): CachedVpnServerEntity {
            return CachedVpnServerEntity(
                id = server.id,
                name = server.name,
                country = server.country,
                city = server.city,
                protocolName = server.protocol.name,
                ping = server.ping,
                load = server.load,
                speed = server.speed,
                isFree = server.isFree,
                providerName = server.providerName,
                qualityScore = server.qualityScore,
                tagsJoined = server.tags.joinToString("|"),
                openVpnConfigBase64 = server.openVpnConfigBase64,
                remoteIp = server.remoteIp,
                remotePort = server.remotePort,
                transportProto = server.transportProto,
                countryShort = server.countryShort,
                uptimeSeconds = server.uptimeSeconds,
                totalUsers = server.totalUsers,
                smartScore = server.smartScore,
                operatorName = server.operatorName,
                cachedAtMs = cachedAtMs
            )
        }
    }
}

@Entity(tableName = "vpn_server_health")
data class ServerHealthEntity(
    @PrimaryKey val serverId: String,
    val lastVerifiedPingMs: Int? = null,
    val lastVerifiedAtMs: Long = 0L,
    val consecutiveFailures: Int = 0,
    val cooldownUntilMs: Long = 0L,
    val successCount: Int = 0,
    val failureCount: Int = 0,
    val lastAttemptAtMs: Long = 0L,
    val lastCheckReachable: Boolean? = null,
    @ColumnInfo(defaultValue = "NOT_CHECKED")
    val lastHealthState: String = "NOT_CHECKED",
    @ColumnInfo(defaultValue = "NONE")
    val lastErrorCategory: String = "NONE",
    @ColumnInfo(defaultValue = "0")
    val lastProbeAtMs: Long = 0L,
    @ColumnInfo(defaultValue = "0")
    val lastTunnelVerifiedAtMs: Long = 0L
)

@Entity(tableName = "vpn_profiles")
data class VpnProfileEntity(
    @PrimaryKey val id: String,
    val name: String,
    val providerId: String,
    val serverId: String,
    val country: String,
    val city: String,
    val protocolName: String,
    val configData: String,
    val configPath: String?,
    val isFavorite: Boolean,
    val createdAtMs: Long
) {
    fun toDomain(): VpnProfile {
        val proto = runCatching { VpnProtocol.valueOf(protocolName) }.getOrDefault(VpnProtocol.CUSTOM)
        return VpnProfile(
            id = id,
            name = name,
            providerId = providerId,
            serverId = serverId,
            country = country,
            city = city,
            protocol = proto,
            configData = configData,
            configPath = configPath.orEmpty(),
            isFavorite = isFavorite
        )
    }

    companion object {
        fun fromDomain(profile: VpnProfile, createdAtMs: Long = System.currentTimeMillis()): VpnProfileEntity {
            return VpnProfileEntity(
                id = profile.id,
                name = profile.name,
                providerId = profile.providerId,
                serverId = profile.serverId,
                country = profile.country,
                city = profile.city,
                protocolName = profile.protocol.name,
                configData = profile.configData,
                configPath = profile.configPath,
                isFavorite = profile.isFavorite,
                createdAtMs = createdAtMs
            )
        }
    }
}
