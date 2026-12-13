package com.swift.browser.vpnengine.domain

import com.swift.browser.vpnengine.data.local.CachedVpnServerEntity
import com.swift.browser.vpnengine.data.local.ServerHealthEntity
import com.swift.browser.vpnengine.data.local.VpnConfigStorageManager
import com.swift.browser.vpnengine.data.local.VpnDao
import com.swift.browser.vpnengine.data.local.VpnPreferencesStore
import com.swift.browser.vpnengine.data.model.ProbeErrorCategory
import com.swift.browser.vpnengine.data.model.ProbeStatus
import com.swift.browser.vpnengine.data.model.ServerHealthState
import com.swift.browser.vpnengine.data.model.VpnConnectionMode
import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnServer
import com.swift.browser.vpnengine.data.provider.ProbeResult
import com.swift.browser.vpnengine.data.provider.ServerProviderLayer
import com.swift.browser.vpnengine.data.provider.VpnGateProber
import com.swift.browser.vpnengine.data.provider.VpnGateProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ln

data class CountrySummary(
    val country: String,
    val countryShort: String,
    val availableCount: Int,
    val verifiedCount: Int,
    val bestPingMs: Int?,
    val bestServerId: String
)

data class ProbeProgress(
    val checkedCount: Int = 0,
    val totalCount: Int = 0,
    val liveCount: Int = 0,
    val deadCount: Int = 0,
    val isRunning: Boolean = false,
    val lastSweepCompletedAtMs: Long = 0L
)

class VpnServerManager(
    private val providerLayer: ServerProviderLayer,
    private val prober: VpnGateProber = VpnGateProber(),
    private val vpnDao: VpnDao? = null,
    private val prefsStore: VpnPreferencesStore? = null,
    private val configStorageManager: VpnConfigStorageManager? = null
) {
    private val _servers = MutableStateFlow<List<VpnServer>>(emptyList())
    val servers: StateFlow<List<VpnServer>> = _servers.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _isProbing = MutableStateFlow(false)
    val isProbing: StateFlow<Boolean> = _isProbing.asStateFlow()

    private val _probeProgress = MutableStateFlow(ProbeProgress())
    val probeProgress: StateFlow<ProbeProgress> = _probeProgress.asStateFlow()

    private val _lastUpdated = MutableStateFlow(0L)
    val lastUpdated: StateFlow<Long> = _lastUpdated.asStateFlow()

    private val _isCatalogStale = MutableStateFlow(false)
    val isCatalogStale: StateFlow<Boolean> = _isCatalogStale.asStateFlow()

    private val _refreshError = MutableStateFlow<String?>(null)
    val refreshError: StateFlow<String?> = _refreshError.asStateFlow()

    private val _favoriteServerIds = MutableStateFlow<Set<String>>(emptySet())
    val favoriteServerIds: StateFlow<Set<String>> = _favoriteServerIds.asStateFlow()

    private val _recentServerIds = MutableStateFlow<List<String>>(emptyList())
    val recentServerIds: StateFlow<List<String>> = _recentServerIds.asStateFlow()

    private val healthByServerId = ConcurrentHashMap<String, ServerHealthEntity>()
    private val customLabelsById = ConcurrentHashMap<String, String>()
    private var cachedFeedEtag: String? = null
    private var lastMode: VpnConnectionMode = VpnConnectionMode.NORMAL
    private var lastPreferTcp443: Boolean = false

    companion object {
        const val CATALOG_STALE_AGE_MS = 60 * 60_000L // 1 hour
        const val MIN_CONSECUTIVE_FAILURES_FOR_DEAD = 2
    }

    suspend fun hydrateFromLocalStore(): Int {
        val persisted = prefsStore?.snapshot()
        if (persisted != null) {
            _favoriteServerIds.value = persisted.favoriteServerIds
            _recentServerIds.value = persisted.recentServerIds
            _lastUpdated.value = persisted.lastUpdatedMs
            _isCatalogStale.value = persisted.lastUpdatedMs > 0L &&
                (System.currentTimeMillis() - persisted.lastUpdatedMs) > CATALOG_STALE_AGE_MS
            cachedFeedEtag = persisted.lastFeedEtag
            customLabelsById.clear()
            customLabelsById.putAll(persisted.customLabels)
            lastMode = persisted.settings.connectionMode
            lastPreferTcp443 = persisted.settings.preferTcp443
        }

        val healthRows = vpnDao?.getAllHealth().orEmpty()
        healthByServerId.clear()
        healthRows.forEach { healthByServerId[it.serverId] = it }

        val cachedEntities = vpnDao?.getCachedServers().orEmpty()
        if (cachedEntities.isNotEmpty()) {
            val favs = _favoriteServerIds.value
            val recents = _recentServerIds.value.toSet()
            val domainList = cachedEntities.map { entity ->
                val health = healthByServerId[entity.id]
                val domain = entity.toDomain(
                    health = health,
                    isFavorite = entity.id in favs,
                    isRecent = entity.id in recents,
                    customLabel = customLabelsById[entity.id]
                )
                enrichWithSmartScore(domain, health, lastMode, lastPreferTcp443)
            }.sortedByDescending { it.smartScore }
            _servers.value = domainList
        }
        return _servers.value.size
    }

    suspend fun refreshServers(
        hasInternet: Boolean = true,
        force: Boolean = false,
        isCellularOrMetered: Boolean = false,
        refreshOnWifiOnly: Boolean = false,
        connectionMode: VpnConnectionMode = lastMode,
        preferTcp443: Boolean = lastPreferTcp443
    ) {
        lastMode = connectionMode
        lastPreferTcp443 = preferTcp443

        if (_isRefreshing.value) return
        if (_servers.value.isEmpty()) {
            hydrateFromLocalStore()
        }

        if (!force && refreshOnWifiOnly && isCellularOrMetered) {
            _refreshError.value = "Wi-Fi Only refresh enabled — keeping cached server list"
            return
        }

        if (!hasInternet) {
            _isCatalogStale.value = _lastUpdated.value > 0L &&
                (System.currentTimeMillis() - _lastUpdated.value) > CATALOG_STALE_AGE_MS
            _refreshError.value = if (_servers.value.isNotEmpty()) {
                "Offline Mode — showing cached servers"
            } else {
                "No internet connection"
            }
            return
        }

        _isRefreshing.value = true
        _refreshError.value = null

        try {
            if (providerLayer is VpnGateProvider) {
                val result = providerLayer.fetchWithMetadata(if (force) null else cachedFeedEtag)
                val now = System.currentTimeMillis()
                when {
                    result.notModified && _servers.value.isNotEmpty() -> {
                        _lastUpdated.value = now
                        _isCatalogStale.value = false
                        prefsStore?.saveFeedMetadata(now, result.etag)
                    }
                    result.servers.isNotEmpty() -> {
                        cachedFeedEtag = result.etag
                        applyFetchedServers(result.servers, now)
                        _lastUpdated.value = now
                        _isCatalogStale.value = false
                        vpnDao?.replaceCachedServers(
                            _servers.value.map { CachedVpnServerEntity.fromDomain(it, now) }
                        )
                        prefsStore?.saveFeedMetadata(now, result.etag)
                        configStorageManager?.saveLiveCatalogFiles(_servers.value, now)
                    }
                    else -> {
                        _isCatalogStale.value = _servers.value.isNotEmpty()
                        _refreshError.value = result.errorMessage ?: "Unable to fetch VPN Gate relays"
                    }
                }
            } else {
                val providers = providerLayer.fetchProviders()
                val newServers = providers.flatMap { it.servers }
                if (newServers.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    applyFetchedServers(newServers, now)
                    _lastUpdated.value = now
                    _isCatalogStale.value = false
                } else {
                    _isCatalogStale.value = _servers.value.isNotEmpty()
                    _refreshError.value = "No servers received"
                }
            }
        } catch (e: Exception) {
            _isCatalogStale.value = _servers.value.isNotEmpty()
            _refreshError.value = if (_servers.value.isNotEmpty()) {
                "Sync failed (${e.message}) — displaying cached servers"
            } else {
                "Unable to refresh servers: ${e.message}"
            }
        } finally {
            _isRefreshing.value = false
        }
    }

    private fun applyFetchedServers(fetched: List<VpnServer>, nowMs: Long) {
        val favs = _favoriteServerIds.value
        val recents = _recentServerIds.value.toSet()
        val enriched = fetched.map { srv ->
            val health = healthByServerId[srv.id]
            val merged = srv.copy(
                isFavorite = srv.id in favs,
                isRecent = srv.id in recents,
                customLabel = customLabelsById[srv.id],
                verifiedPingMs = health?.lastVerifiedPingMs ?: srv.verifiedPingMs,
                verifiedAtMs = health?.lastVerifiedAtMs ?: srv.verifiedAtMs,
                consecutiveFailures = health?.consecutiveFailures ?: srv.consecutiveFailures,
                cooldownUntilMs = if ((health?.cooldownUntilMs ?: 0L) > nowMs) health!!.cooldownUntilMs else 0L
            )
            enrichWithSmartScore(merged, health, lastMode, lastPreferTcp443)
        }.sortedByDescending { it.smartScore }
        _servers.value = enriched
    }

    /**
     * Probes top N non-blacklisted servers asynchronously via bounded TCP/UDP sockets
     * and updates real RTT + layered health state + SmartScore immediately.
     */
    suspend fun runPreFlightProbe(limit: Int = 24): Map<String, ProbeResult> {
        if (_isProbing.value) return emptyMap()
        val now = System.currentTimeMillis()
        val candidates = _servers.value
            .filter { !it.isBlacklisted(now) }
            .sortedByDescending { it.smartScore }
            .take(limit)
        if (candidates.isEmpty()) return emptyMap()

        _isProbing.value = true
        return try {
            val results = prober.probeTopCandidates(candidates, limit)
            applyProbeBatchResults(results)
            results
        } finally {
            _isProbing.value = false
        }
    }

    /**
     * Progressively checks EVERY server in the fetched catalog in bounded parallel batches
     * with layered health verification (`PORT_REACHABLE`, `PROTOCOL_RESPONDED`, `OFFLINE`, etc.).
     */
    suspend fun probeAllServersProgressively(batchSize: Int = 25): ProbeProgress {
        if (_isProbing.value) return _probeProgress.value
        val snapshot = _servers.value
        if (snapshot.isEmpty()) return ProbeProgress()

        _isProbing.value = true
        _servers.value = snapshot.map {
            it.copy(
                probeStatus = ProbeStatus.CHECKING,
                healthState = ServerHealthState.CHECKING
            )
        }
        _probeProgress.value = ProbeProgress(
            checkedCount = 0,
            totalCount = snapshot.size,
            liveCount = 0,
            deadCount = 0,
            isRunning = true,
            lastSweepCompletedAtMs = _probeProgress.value.lastSweepCompletedAtMs
        )

        var checked = 0
        try {
            prober.probeProgressiveAll(snapshot, batchSize) { batchResults ->
                applyProbeBatchResults(batchResults)
                checked += batchResults.size
                val current = _servers.value
                _probeProgress.value = ProbeProgress(
                    checkedCount = checked.coerceAtMost(snapshot.size),
                    totalCount = snapshot.size,
                    liveCount = current.count { it.healthState.isReachableOrBetter || it.probeStatus == ProbeStatus.LIVE },
                    deadCount = current.count { it.isDead },
                    isRunning = checked < snapshot.size,
                    lastSweepCompletedAtMs = System.currentTimeMillis()
                )
            }
            configStorageManager?.saveLiveCatalogFiles(_servers.value, System.currentTimeMillis())
        } finally {
            _isProbing.value = false
            val current = _servers.value
            val completedAt = System.currentTimeMillis()
            _probeProgress.value = ProbeProgress(
                checkedCount = current.count {
                    it.healthState != ServerHealthState.NOT_CHECKED &&
                        it.healthState != ServerHealthState.CHECKING
                },
                totalCount = current.size,
                liveCount = current.count { it.healthState.isReachableOrBetter || it.probeStatus == ProbeStatus.LIVE },
                deadCount = current.count { it.isDead },
                isRunning = false,
                lastSweepCompletedAtMs = completedAt
            )
        }
        return _probeProgress.value
    }

    /**
     * Applies layered probe results without marking a server DEAD on a single transient timeout.
     * Note: `VpnGateProber` already performs `maxProbeAttempts` (default 2) with retry delay
     * for non-refused timeouts; if `res.attemptsMade < MIN_CONSECUTIVE_FAILURES_FOR_DEAD` and
     * `existing.consecutiveFailures == 0` and error is not `PORT_CLOSED`, the server transitions
     * to `UNKNOWN` rather than `OFFLINE`.
     */
    private suspend fun applyProbeBatchResults(results: Map<String, ProbeResult>) {
        if (results.isEmpty()) return
        val healthToPersist = mutableListOf<ServerHealthEntity>()

        for ((serverId, res) in results) {
            val existing = healthByServerId[serverId] ?: ServerHealthEntity(serverId = serverId)
            val updated = if (res.reachable && res.measuredPingMs != null) {
                // Preserve TUNNEL_VERIFIED / EXIT_IP_VERIFIED if this server already completed a full tunnel check recently
                val preservedState = existing.lastHealthState
                    .let { runCatching { ServerHealthState.valueOf(it) }.getOrNull() }
                    ?.takeIf {
                        it.isTunnelVerified && (res.probedAtMs - existing.lastTunnelVerifiedAtMs) < CachedVpnServerEntity.STALE_THRESHOLD_MS
                    }
                    ?: res.healthState

                existing.copy(
                    lastVerifiedPingMs = res.measuredPingMs,
                    lastVerifiedAtMs = res.probedAtMs,
                    lastProbeAtMs = res.probedAtMs,
                    consecutiveFailures = 0,
                    cooldownUntilMs = 0L,
                    lastCheckReachable = true,
                    lastHealthState = preservedState.name,
                    lastErrorCategory = ProbeErrorCategory.NONE.name
                )
            } else {
                val cumulativeFailures = existing.consecutiveFailures + res.attemptsMade.coerceAtLeast(1)
                val totalFailureCount = existing.failureCount + 1
                val confirmedOffline = res.errorCategory == ProbeErrorCategory.PORT_CLOSED ||
                    cumulativeFailures >= MIN_CONSECUTIVE_FAILURES_FOR_DEAD

                val nextState = if (confirmedOffline) {
                    ServerHealthState.OFFLINE
                } else {
                    ServerHealthState.UNKNOWN
                }
                val cooldown = if (confirmedOffline) res.probedAtMs + 120_000L else 0L

                existing.copy(
                    lastVerifiedPingMs = if (confirmedOffline) null else existing.lastVerifiedPingMs,
                    lastProbeAtMs = res.probedAtMs,
                    lastAttemptAtMs = res.probedAtMs,
                    consecutiveFailures = cumulativeFailures,
                    failureCount = totalFailureCount,
                    cooldownUntilMs = cooldown,
                    lastCheckReachable = if (confirmedOffline) false else null,
                    lastHealthState = nextState.name,
                    lastErrorCategory = res.errorCategory.name
                )
            }
            healthByServerId[serverId] = updated
            healthToPersist.add(updated)
        }

        if (healthToPersist.isNotEmpty()) {
            vpnDao?.upsertHealthBatch(healthToPersist)
        }

        recomputeAllSmartScores(lastMode, lastPreferTcp443)
    }

    fun recomputeAllSmartScores(
        mode: VpnConnectionMode = lastMode,
        preferTcp443: Boolean = lastPreferTcp443
    ) {
        lastMode = mode
        lastPreferTcp443 = preferTcp443
        _servers.value = _servers.value.map { srv ->
            val health = healthByServerId[srv.id]
            enrichWithSmartScore(srv, health, mode, preferTcp443)
        }.sortedByDescending { it.smartScore }
    }

    suspend fun recordConnectionFailure(
        serverId: String,
        errorCategory: ProbeErrorCategory = ProbeErrorCategory.TUNNEL_ESTABLISHMENT_FAILED,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        val current = healthByServerId[serverId] ?: ServerHealthEntity(serverId = serverId)
        val nextConsecutive = current.consecutiveFailures + 1
        val backoffMs = when {
            nextConsecutive == 1 -> 5 * 60_000L
            nextConsecutive == 2 -> 20 * 60_000L
            else -> 120 * 60_000L
        }
        val cooldownUntil = nowMs + backoffMs
        val nextHealthState = if (nextConsecutive >= MIN_CONSECUTIVE_FAILURES_FOR_DEAD) {
            ServerHealthState.OFFLINE
        } else {
            ServerHealthState.ERROR
        }

        val updated = current.copy(
            consecutiveFailures = nextConsecutive,
            cooldownUntilMs = cooldownUntil,
            failureCount = current.failureCount + 1,
            lastAttemptAtMs = nowMs,
            lastProbeAtMs = nowMs,
            lastCheckReachable = false,
            lastHealthState = nextHealthState.name,
            lastErrorCategory = errorCategory.name
        )
        healthByServerId[serverId] = updated
        vpnDao?.upsertHealth(updated)

        _servers.value = _servers.value.map { srv ->
            if (srv.id == serverId) {
                enrichWithSmartScore(
                    srv.copy(
                        consecutiveFailures = updated.consecutiveFailures,
                        cooldownUntilMs = updated.cooldownUntilMs
                    ),
                    updated,
                    lastMode,
                    lastPreferTcp443
                )
            } else {
                srv
            }
        }.sortedByDescending { it.smartScore }
        return backoffMs
    }

    suspend fun recordConnectionSuccess(
        serverId: String,
        verifiedPingMs: Int? = null,
        exitIpVerified: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val current = healthByServerId[serverId] ?: ServerHealthEntity(serverId = serverId)
        val newState = if (exitIpVerified) {
            ServerHealthState.EXIT_IP_VERIFIED
        } else {
            ServerHealthState.TUNNEL_VERIFIED
        }
        val newError = if (exitIpVerified) {
            ProbeErrorCategory.NONE
        } else {
            ProbeErrorCategory.EXIT_IP_VERIFICATION_FAILED
        }
        val updated = current.copy(
            consecutiveFailures = 0,
            cooldownUntilMs = 0L,
            successCount = current.successCount + 1,
            lastAttemptAtMs = nowMs,
            lastProbeAtMs = nowMs,
            lastTunnelVerifiedAtMs = nowMs,
            lastVerifiedPingMs = verifiedPingMs ?: current.lastVerifiedPingMs,
            lastVerifiedAtMs = if (verifiedPingMs != null) nowMs else current.lastVerifiedAtMs,
            lastCheckReachable = true,
            lastHealthState = newState.name,
            lastErrorCategory = newError.name
        )
        healthByServerId[serverId] = updated
        vpnDao?.upsertHealth(updated)

        _servers.value = _servers.value.map { srv ->
            if (srv.id == serverId) {
                enrichWithSmartScore(
                    srv.copy(
                        consecutiveFailures = 0,
                        cooldownUntilMs = 0L,
                        verifiedPingMs = updated.lastVerifiedPingMs,
                        verifiedAtMs = updated.lastVerifiedAtMs
                    ),
                    updated,
                    lastMode,
                    lastPreferTcp443
                )
            } else {
                srv
            }
        }.sortedByDescending { it.smartScore }
    }

    /**
     * Builds an ordered failover queue starting with primaryServerId followed by diverse
     * non-blacklisted backups across distinct /24 subnets and favoring TCP 443 fallback diversity.
     */
    fun buildCandidateQueue(
        primaryServerId: String?,
        maxCandidates: Int = 3,
        preferredCountry: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): List<VpnServer> {
        val all = _servers.value
        if (all.isEmpty()) return emptyList()

        val result = mutableListOf<VpnServer>()
        val usedSubnets = mutableSetOf<String>()

        fun subnetKey(srv: VpnServer): String {
            val parts = srv.remoteIp.split(".")
            return if (parts.size >= 3) "${parts[0]}.${parts[1]}.${parts[2]}" else srv.remoteIp
        }

        val primary = primaryServerId?.let { id -> all.find { it.id == id } }
        if (primary != null && !primary.isBlacklisted(nowMs)) {
            result.add(primary)
            usedSubnets.add(subnetKey(primary))
        }

        val pool = all
            .asSequence()
            .filter { !it.isBlacklisted(nowMs) }
            .filter { it.id != primary?.id }
            .sortedWith(
                compareByDescending<VpnServer> {
                    if (preferredCountry != null && it.country.equals(preferredCountry, ignoreCase = true)) 1 else 0
                }.thenByDescending { it.healthState.isTunnelVerified }
                    .thenByDescending { it.isPreFlightVerified }
                    .thenByDescending { it.smartScore }
            )
            .toList()

        for (candidate in pool) {
            if (result.size >= maxCandidates) break
            val sub = subnetKey(candidate)
            if (sub !in usedSubnets) {
                result.add(candidate)
                usedSubnets.add(sub)
            }
        }
        for (candidate in pool) {
            if (result.size >= maxCandidates) break
            if (result.none { it.id == candidate.id }) {
                result.add(candidate)
            }
        }
        return result
    }

    fun getServerById(serverId: String): VpnServer? = _servers.value.find { it.id == serverId }

    fun toggleFavorite(serverId: String) {
        val current = _favoriteServerIds.value.toMutableSet()
        val added = !current.contains(serverId)
        if (added) current.add(serverId) else current.remove(serverId)
        _favoriteServerIds.value = current
        _servers.value = _servers.value.map {
            if (it.id == serverId) it.copy(isFavorite = added) else it
        }
    }

    suspend fun toggleFavoriteAndPersist(serverId: String) {
        toggleFavorite(serverId)
        prefsStore?.saveFavorites(_favoriteServerIds.value)
    }

    fun addRecent(serverId: String) {
        val current = _recentServerIds.value.toMutableList()
        current.remove(serverId)
        current.add(0, serverId)
        if (current.size > 5) {
            current.removeAt(current.lastIndex)
        }
        _recentServerIds.value = current
        val recentSet = current.toSet()
        _servers.value = _servers.value.map { it.copy(isRecent = it.id in recentSet) }
    }

    suspend fun addRecentAndPersist(serverId: String) {
        addRecent(serverId)
        prefsStore?.saveRecents(_recentServerIds.value)
    }

    fun setFavoriteIds(ids: Set<String>) {
        _favoriteServerIds.value = ids
        _servers.value = _servers.value.map { it.copy(isFavorite = it.id in ids) }
    }

    fun setRecentIds(ids: List<String>) {
        _recentServerIds.value = ids.take(5)
        val set = _recentServerIds.value.toSet()
        _servers.value = _servers.value.map { it.copy(isRecent = it.id in set) }
    }

    fun getServersByCountry(country: String): List<VpnServer> {
        return _servers.value.filter { it.country.equals(country, ignoreCase = true) }
    }

    fun getServersByProtocol(protocol: VpnProtocol): List<VpnServer> {
        return _servers.value.filter { it.protocol == protocol }
    }

    fun getFastestServer(nowMs: Long = System.currentTimeMillis()): VpnServer? {
        return _servers.value
            .filter { !it.isBlacklisted(nowMs) && (it.effectivePing ?: -1) > 0 }
            .minWithOrNull(
                compareByDescending<VpnServer> { it.healthState.isTunnelVerified }
                    .thenByDescending { it.isPreFlightVerified }
                    .thenBy { it.effectivePing ?: Int.MAX_VALUE }
            ) ?: getBestServerRecommendation(nowMs)
    }

    fun getBestServerRecommendation(nowMs: Long = System.currentTimeMillis()): VpnServer? {
        val nonBlacklisted = _servers.value.filter { !it.isBlacklisted(nowMs) }
        val pool = if (nonBlacklisted.isNotEmpty()) nonBlacklisted else _servers.value
        return pool.maxWithOrNull(
            compareBy<VpnServer> { if (it.healthState.isTunnelVerified) 2 else if (it.isPreFlightVerified) 1 else 0 }
                .thenBy { it.smartScore }
        )
    }

    fun getServersByTag(tag: String): List<VpnServer> {
        return _servers.value.filter { it.tags.contains(tag) }.sortedByDescending { it.smartScore }
    }

    fun setCustomLabel(serverId: String, label: String) {
        if (label.isBlank()) customLabelsById.remove(serverId) else customLabelsById[serverId] = label
        _servers.value = _servers.value.map {
            if (it.id == serverId) it.copy(customLabel = label.ifBlank { null }) else it
        }
    }

    suspend fun setCustomLabelAndPersist(serverId: String, label: String) {
        setCustomLabel(serverId, label)
        prefsStore?.saveCustomLabel(serverId, label)
    }

    fun searchServers(
        query: String,
        countryFilter: String? = null,
        protocolFilter: VpnProtocol? = null,
        transportProtoFilter: String? = null,
        verifiedOnly: Boolean = false,
        includeDead: Boolean = false
    ): List<VpnServer> {
        val q = query.trim().lowercase()
        val now = System.currentTimeMillis()
        return _servers.value.filter { server ->
            val matchesCountry = countryFilter.isNullOrBlank() || server.country.equals(countryFilter, ignoreCase = true)
            val matchesProto = protocolFilter == null || server.protocol == protocolFilter
            val matchesTransport = transportProtoFilter.isNullOrBlank() || server.transportProto.equals(transportProtoFilter, ignoreCase = true)
            val matchesVerified = !verifiedOnly || server.isPreFlightVerified
            val matchesQuery = q.isEmpty() ||
                server.name.lowercase().contains(q) ||
                server.country.lowercase().contains(q) ||
                server.countryShort.lowercase().contains(q) ||
                server.city.lowercase().contains(q) ||
                server.remoteIp.lowercase().contains(q) ||
                server.providerName.lowercase().contains(q) ||
                server.transportProto.lowercase().contains(q) ||
                server.customLabel?.lowercase()?.contains(q) == true

            val isDeadNow = server.isBlacklisted(now) || server.probeStatus == ProbeStatus.DEAD || server.healthState == ServerHealthState.OFFLINE
            val matchesAlive = includeDead || !isDeadNow
            matchesCountry && matchesProto && matchesTransport && matchesVerified && matchesQuery && matchesAlive
        }
    }

    fun getDeadServers(nowMs: Long = System.currentTimeMillis()): List<VpnServer> {
        return _servers.value.filter {
            it.isBlacklisted(nowMs) || it.probeStatus == ProbeStatus.DEAD || it.healthState == ServerHealthState.OFFLINE
        }
    }

    suspend fun exportSnapshotJsonFile(): File? {
        val list = _servers.value
        if (list.isEmpty()) return null
        return configStorageManager?.saveLiveCatalogFiles(list, System.currentTimeMillis())
    }

    fun getCachedOvpnFile(serverId: String): File? {
        return configStorageManager?.getOvpnFile(serverId)?.takeIf { it.exists() }
    }

    fun getUniqueCountries(): List<String> {
        return _servers.value.map { it.country }.distinct().sorted()
    }

    fun getBestServerForCountry(country: String, nowMs: Long = System.currentTimeMillis()): VpnServer? {
        val matching = _servers.value.filter {
            it.country.equals(country, ignoreCase = true) && !it.isBlacklisted(nowMs)
        }
        val pool = if (matching.isNotEmpty()) matching else _servers.value.filter { it.country.equals(country, ignoreCase = true) }
        return pool.maxWithOrNull(
            compareBy<VpnServer> { if (it.healthState.isTunnelVerified) 2 else if (it.isPreFlightVerified) 1 else 0 }
                .thenBy { it.smartScore }
        )
    }

    fun getCountrySummaries(nowMs: Long = System.currentTimeMillis()): List<CountrySummary> {
        return _servers.value
            .filter { !it.isBlacklisted(nowMs) }
            .groupBy { it.country }
            .mapNotNull { (country, list) ->
                val best = list.maxWithOrNull(
                    compareBy<VpnServer> { if (it.healthState.isTunnelVerified) 2 else if (it.isPreFlightVerified) 1 else 0 }
                        .thenBy { it.smartScore }
                ) ?: return@mapNotNull null
                val pings = list.mapNotNull { it.effectivePing?.takeIf { p -> p > 0 } }
                CountrySummary(
                    country = country,
                    countryShort = best.countryShort.ifBlank { list.firstOrNull { it.countryShort.isNotBlank() }?.countryShort.orEmpty() },
                    availableCount = list.size,
                    verifiedCount = list.count { it.isPreFlightVerified },
                    bestPingMs = pings.minOrNull(),
                    bestServerId = best.id
                )
            }
            .sortedWith(
                compareByDescending<CountrySummary> { it.verifiedCount > 0 }
                    .thenBy { it.bestPingMs ?: Int.MAX_VALUE }
                    .thenByDescending { it.availableCount }
            )
    }

    private fun enrichWithSmartScore(
        server: VpnServer,
        health: ServerHealthEntity?,
        mode: VpnConnectionMode,
        preferTcp443: Boolean
    ): VpnServer {
        val nowMs = System.currentTimeMillis()
        val effectivePing = health?.lastVerifiedPingMs?.takeIf { it > 0 } ?: server.ping.takeIf { it > 0 }
        val pingScore = if (effectivePing != null) {
            (1f - (effectivePing / 350f)).coerceIn(0.05f, 1f)
        } else {
            0.15f
        }
        val speedScore = if (server.speed > 0) {
            (ln(server.speed + 1.0) / ln(201.0)).toFloat().coerceIn(0f, 1f)
        } else {
            0.05f
        }
        val loadPenalty = (server.load / 350f).coerceIn(0f, 0.35f)
        val uptimeBonus = if (server.uptimeSeconds > 0) {
            (ln(server.uptimeSeconds + 1.0) / ln(3_000_000.0)).toFloat().coerceIn(0f, 1f)
        } else {
            0.2f
        }

        val totalAttempts = (health?.successCount ?: 0) + (health?.failureCount ?: 0)
        val historicalRate = if (totalAttempts > 0) {
            ((health?.successCount ?: 0).toFloat() / totalAttempts.toFloat())
        } else {
            0.7f
        }

        val (wPing, wSpeed, wUptime, wHistory) = when (mode) {
            VpnConnectionMode.GAMING -> listOf(45f, 20f, 15f, 20f)
            VpnConnectionMode.STREAMING, VpnConnectionMode.MAXIMUM_SPEED -> listOf(20f, 48f, 12f, 20f)
            VpnConnectionMode.PRIVACY, VpnConnectionMode.BATTERY_SAVER -> listOf(20f, 20f, 32f, 28f)
            VpnConnectionMode.NORMAL -> listOf(30f, 30f, 18f, 22f)
        }

        var score = (pingScore * wPing) + (speedScore * wSpeed) + (uptimeBonus * wUptime) + (historicalRate * wHistory)
        score -= (loadPenalty * 20f)

        if (health?.lastVerifiedPingMs != null && health.lastVerifiedPingMs > 0) {
            score += 12f
        }
        if (preferTcp443 && server.transportProto.equals("TCP", true) && server.remotePort == 443) {
            score += 10f
        } else if (mode == VpnConnectionMode.GAMING && server.transportProto.equals("UDP", true)) {
            score += 6f
        }

        val consecutiveFail = health?.consecutiveFailures ?: server.consecutiveFailures
        if (consecutiveFail > 0) {
            score -= (consecutiveFail * 15f)
        }

        val isBlacklistedNow = (health?.cooldownUntilMs ?: server.cooldownUntilMs) > nowMs
        if (isBlacklistedNow) {
            score = 0.1f
        }

        val parsedHealthState = health?.lastHealthState
            ?.let { runCatching { ServerHealthState.valueOf(it) }.getOrNull() }

        val probeTimestamp = health?.lastProbeAtMs?.takeIf { it > 0L } ?: health?.lastVerifiedAtMs ?: server.lastProbeAtMs

        val resolvedHealthState = when {
            server.probeStatus == ProbeStatus.CHECKING && health?.lastCheckReachable == null -> ServerHealthState.CHECKING
            isBlacklistedNow -> ServerHealthState.OFFLINE
            parsedHealthState != null && parsedHealthState != ServerHealthState.NOT_CHECKED -> {
                if (parsedHealthState.isReachableOrBetter && probeTimestamp > 0L && (nowMs - probeTimestamp) > CachedVpnServerEntity.STALE_THRESHOLD_MS) {
                    ServerHealthState.STALE
                } else {
                    parsedHealthState
                }
            }
            health?.lastCheckReachable == true -> {
                if (server.transportProto.equals("TCP", ignoreCase = true)) {
                    ServerHealthState.PORT_REACHABLE
                } else {
                    ServerHealthState.PROTOCOL_RESPONDED
                }
            }
            health?.lastCheckReachable == false && consecutiveFail >= MIN_CONSECUTIVE_FAILURES_FOR_DEAD -> ServerHealthState.OFFLINE
            else -> server.healthState
        }

        val resolvedStatus = when {
            resolvedHealthState == ServerHealthState.CHECKING -> ProbeStatus.CHECKING
            resolvedHealthState == ServerHealthState.OFFLINE || isBlacklistedNow -> ProbeStatus.DEAD
            resolvedHealthState.isReachableOrBetter || health?.lastCheckReachable == true -> ProbeStatus.LIVE
            else -> ProbeStatus.UNCHECKED
        }

        val resolvedError = health?.lastErrorCategory
            ?.let { runCatching { ProbeErrorCategory.valueOf(it) }.getOrNull() }
            ?: server.lastErrorCategory

        return server.copy(
            verifiedPingMs = health?.lastVerifiedPingMs ?: server.verifiedPingMs,
            verifiedAtMs = health?.lastVerifiedAtMs ?: server.verifiedAtMs,
            consecutiveFailures = consecutiveFail,
            cooldownUntilMs = health?.cooldownUntilMs ?: server.cooldownUntilMs,
            smartScore = score.coerceIn(0.1f, 130f),
            probeStatus = resolvedStatus,
            healthState = resolvedHealthState,
            lastProbeAtMs = probeTimestamp,
            lastTunnelVerifiedAtMs = health?.lastTunnelVerifiedAtMs ?: server.lastTunnelVerifiedAtMs,
            lastErrorCategory = resolvedError,
            failureCount = health?.failureCount ?: consecutiveFail
        )
    }

    suspend fun markServerVerified(
        serverId: String,
        rttMs: Int,
        tunnelVerified: Boolean = true,
        exitIpVerified: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (tunnelVerified) {
            recordConnectionSuccess(
                serverId = serverId,
                verifiedPingMs = rttMs,
                exitIpVerified = exitIpVerified,
                nowMs = nowMs
            )
        }
    }
}
