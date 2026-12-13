package com.swift.browser.vpnengine.data.local

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.swift.browser.vpnengine.data.model.VpnConnectionMode
import com.swift.browser.vpnengine.domain.VpnSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONObject
import java.io.IOException

private val Context.vpnPreferencesDataStore by preferencesDataStore(name = "swift_vpn_preferences")

data class VpnPersistedState(
    val settings: VpnSettings = VpnSettings(),
    val selectedDnsId: String = "auto",
    val favoriteServerIds: Set<String> = emptySet(),
    val recentServerIds: List<String> = emptyList(),
    val customLabels: Map<String, String> = emptyMap(),
    val lastUpdatedMs: Long = 0L,
    val lastFeedEtag: String? = null,
    val totalReconnects: Int = 0,
    val lifetimeDownloadBytes: Long = 0L,
    val lifetimeUploadBytes: Long = 0L,
    val mostUsedCountry: String = "None",
    val mostUsedProtocol: String = "OpenVPN",
    val hasAcceptedRelayDisclosure: Boolean = false,
    val userWantedVpnActive: Boolean = false,
    val lastDesiredServerId: String? = null
)

class VpnPreferencesStore(private val context: Context) {

    private val dataStore = context.applicationContext.vpnPreferencesDataStore

    private object Keys {
        val AUTO_CONNECT = booleanPreferencesKey("auto_connect")
        val CONNECT_ON_WIFI = booleanPreferencesKey("connect_on_wifi")
        val CONNECT_ON_MOBILE = booleanPreferencesKey("connect_on_mobile")
        val SPLIT_TUNNELING = booleanPreferencesKey("split_tunneling")
        val BROWSER_ONLY_MODE = booleanPreferencesKey("browser_only_mode")
        val KILL_SWITCH = booleanPreferencesKey("kill_switch")
        val ALWAYS_ON = booleanPreferencesKey("always_on")
        val PREFER_TCP_443 = booleanPreferencesKey("prefer_tcp_443")
        val BLOCK_WEBRTC_LEAKS = booleanPreferencesKey("block_webrtc_leaks")
        val NOTIFICATIONS = booleanPreferencesKey("notifications")
        val THEME = stringPreferencesKey("theme")
        val SELECTED_DNS = stringPreferencesKey("selected_dns")
        val AUTO_REFRESH_INTERVAL = longPreferencesKey("auto_refresh_interval")
        val REFRESH_APP_OPEN = booleanPreferencesKey("refresh_app_open")
        val REFRESH_SCREEN_OPEN = booleanPreferencesKey("refresh_screen_open")
        val REFRESH_WIFI_ONLY = booleanPreferencesKey("refresh_wifi_only")
        val BACKGROUND_REFRESH = booleanPreferencesKey("background_refresh")
        val CONNECTION_MODE = stringPreferencesKey("connection_mode")

        val FAVORITE_IDS = stringSetPreferencesKey("favorite_server_ids")
        val RECENT_IDS_JOINED = stringPreferencesKey("recent_server_ids_joined")
        val CUSTOM_LABELS_JSON = stringPreferencesKey("custom_labels_json")
        val LAST_UPDATED_MS = longPreferencesKey("last_updated_ms")
        val LAST_FEED_ETAG = stringPreferencesKey("last_feed_etag")
        val TOTAL_RECONNECTS = intPreferencesKey("total_reconnects")
        val LIFETIME_DL_BYTES = longPreferencesKey("lifetime_dl_bytes")
        val LIFETIME_UL_BYTES = longPreferencesKey("lifetime_ul_bytes")
        val MOST_USED_COUNTRY = stringPreferencesKey("most_used_country")
        val MOST_USED_PROTOCOL = stringPreferencesKey("most_used_protocol")
        val HAS_ACCEPTED_DISCLOSURE = booleanPreferencesKey("has_accepted_disclosure")
        val USER_WANTED_VPN_ACTIVE = booleanPreferencesKey("user_wanted_vpn_active")
        val LAST_DESIRED_SERVER_ID = stringPreferencesKey("last_desired_server_id")
    }

    val stateFlow: Flow<VpnPersistedState> = dataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { prefs ->
            val modeName = prefs[Keys.CONNECTION_MODE] ?: VpnConnectionMode.NORMAL.name
            val mode = runCatching { VpnConnectionMode.valueOf(modeName) }.getOrDefault(VpnConnectionMode.NORMAL)
            val dnsId = prefs[Keys.SELECTED_DNS] ?: "auto"
            val recentsRaw = prefs[Keys.RECENT_IDS_JOINED].orEmpty()
            val recents = if (recentsRaw.isBlank()) emptyList() else recentsRaw.split("|").filter { it.isNotBlank() }
            val labels = parseLabelsJson(prefs[Keys.CUSTOM_LABELS_JSON])

            VpnPersistedState(
                settings = VpnSettings(
                    autoConnect = prefs[Keys.AUTO_CONNECT] ?: false,
                    connectOnWifi = prefs[Keys.CONNECT_ON_WIFI] ?: false,
                    connectOnMobile = prefs[Keys.CONNECT_ON_MOBILE] ?: false,
                    splitTunneling = prefs[Keys.SPLIT_TUNNELING] ?: true,
                    killSwitch = prefs[Keys.KILL_SWITCH] ?: false,
                    alwaysOn = prefs[Keys.ALWAYS_ON] ?: false,
                    notifications = prefs[Keys.NOTIFICATIONS] ?: true,
                    theme = prefs[Keys.THEME] ?: "System",
                    selectedDns = dnsId,
                    autoRefreshInterval = prefs[Keys.AUTO_REFRESH_INTERVAL] ?: 0L,
                    refreshOnAppOpen = prefs[Keys.REFRESH_APP_OPEN] ?: true,
                    refreshOnVpnScreenOpen = prefs[Keys.REFRESH_SCREEN_OPEN] ?: true,
                    refreshOnWifiOnly = prefs[Keys.REFRESH_WIFI_ONLY] ?: false,
                    backgroundRefresh = prefs[Keys.BACKGROUND_REFRESH] ?: false,
                    connectionMode = mode,
                    browserOnlyMode = prefs[Keys.BROWSER_ONLY_MODE] ?: true,
                    preferTcp443 = prefs[Keys.PREFER_TCP_443] ?: false,
                    blockWebRtcLeaks = prefs[Keys.BLOCK_WEBRTC_LEAKS] ?: true
                ),
                selectedDnsId = dnsId,
                favoriteServerIds = prefs[Keys.FAVORITE_IDS] ?: emptySet(),
                recentServerIds = recents,
                customLabels = labels,
                lastUpdatedMs = prefs[Keys.LAST_UPDATED_MS] ?: 0L,
                lastFeedEtag = prefs[Keys.LAST_FEED_ETAG],
                totalReconnects = prefs[Keys.TOTAL_RECONNECTS] ?: 0,
                lifetimeDownloadBytes = prefs[Keys.LIFETIME_DL_BYTES] ?: 0L,
                lifetimeUploadBytes = prefs[Keys.LIFETIME_UL_BYTES] ?: 0L,
                mostUsedCountry = prefs[Keys.MOST_USED_COUNTRY] ?: "None",
                mostUsedProtocol = prefs[Keys.MOST_USED_PROTOCOL] ?: "OpenVPN",
                hasAcceptedRelayDisclosure = prefs[Keys.HAS_ACCEPTED_DISCLOSURE] ?: false,
                userWantedVpnActive = prefs[Keys.USER_WANTED_VPN_ACTIVE] ?: false,
                lastDesiredServerId = prefs[Keys.LAST_DESIRED_SERVER_ID]
            )
        }

    suspend fun snapshot(): VpnPersistedState = stateFlow.first()

    suspend fun saveSettings(settings: VpnSettings) {
        dataStore.edit { prefs ->
            prefs[Keys.AUTO_CONNECT] = settings.autoConnect
            prefs[Keys.CONNECT_ON_WIFI] = settings.connectOnWifi
            prefs[Keys.CONNECT_ON_MOBILE] = settings.connectOnMobile
            prefs[Keys.SPLIT_TUNNELING] = settings.splitTunneling
            prefs[Keys.BROWSER_ONLY_MODE] = settings.browserOnlyMode
            prefs[Keys.KILL_SWITCH] = settings.killSwitch
            prefs[Keys.ALWAYS_ON] = settings.alwaysOn
            prefs[Keys.PREFER_TCP_443] = settings.preferTcp443
            prefs[Keys.BLOCK_WEBRTC_LEAKS] = settings.blockWebRtcLeaks
            prefs[Keys.NOTIFICATIONS] = settings.notifications
            prefs[Keys.THEME] = settings.theme
            prefs[Keys.SELECTED_DNS] = settings.selectedDns
            prefs[Keys.AUTO_REFRESH_INTERVAL] = settings.autoRefreshInterval
            prefs[Keys.REFRESH_APP_OPEN] = settings.refreshOnAppOpen
            prefs[Keys.REFRESH_SCREEN_OPEN] = settings.refreshOnVpnScreenOpen
            prefs[Keys.REFRESH_WIFI_ONLY] = settings.refreshOnWifiOnly
            prefs[Keys.BACKGROUND_REFRESH] = settings.backgroundRefresh
            prefs[Keys.CONNECTION_MODE] = settings.connectionMode.name
        }
    }

    suspend fun saveSelectedDns(dnsId: String) {
        dataStore.edit { it[Keys.SELECTED_DNS] = dnsId }
    }

    suspend fun saveFavorites(favorites: Set<String>) {
        dataStore.edit { it[Keys.FAVORITE_IDS] = favorites }
    }

    suspend fun saveRecents(recents: List<String>) {
        dataStore.edit { it[Keys.RECENT_IDS_JOINED] = recents.joinToString("|") }
    }

    suspend fun saveCustomLabel(serverId: String, label: String) {
        dataStore.edit { prefs ->
            val current = parseLabelsJson(prefs[Keys.CUSTOM_LABELS_JSON]).toMutableMap()
            if (label.isBlank()) current.remove(serverId) else current[serverId] = label
            val obj = JSONObject()
            current.forEach { (k, v) -> obj.put(k, v) }
            prefs[Keys.CUSTOM_LABELS_JSON] = obj.toString()
        }
    }

    suspend fun saveFeedMetadata(lastUpdatedMs: Long, etag: String?) {
        dataStore.edit { prefs ->
            prefs[Keys.LAST_UPDATED_MS] = lastUpdatedMs
            if (etag != null) prefs[Keys.LAST_FEED_ETAG] = etag
        }
    }

    suspend fun setRelayDisclosureAccepted(accepted: Boolean) {
        dataStore.edit { it[Keys.HAS_ACCEPTED_DISCLOSURE] = accepted }
    }

    suspend fun setDesiredVpnState(active: Boolean, serverId: String?) {
        dataStore.edit { prefs ->
            prefs[Keys.USER_WANTED_VPN_ACTIVE] = active
            if (serverId != null) {
                prefs[Keys.LAST_DESIRED_SERVER_ID] = serverId
            } else if (!active) {
                prefs.remove(Keys.LAST_DESIRED_SERVER_ID)
            }
        }
    }

    suspend fun recordSessionUsage(country: String?, protocol: String?, dlDelta: Long, ulDelta: Long, reconnectDelta: Int) {
        dataStore.edit { prefs ->
            if (!country.isNullOrBlank()) prefs[Keys.MOST_USED_COUNTRY] = country
            if (!protocol.isNullOrBlank()) prefs[Keys.MOST_USED_PROTOCOL] = protocol
            if (dlDelta > 0) {
                prefs[Keys.LIFETIME_DL_BYTES] = (prefs[Keys.LIFETIME_DL_BYTES] ?: 0L) + dlDelta
            }
            if (ulDelta > 0) {
                prefs[Keys.LIFETIME_UL_BYTES] = (prefs[Keys.LIFETIME_UL_BYTES] ?: 0L) + ulDelta
            }
            if (reconnectDelta > 0) {
                prefs[Keys.TOTAL_RECONNECTS] = (prefs[Keys.TOTAL_RECONNECTS] ?: 0) + reconnectDelta
            }
        }
    }

    private fun parseLabelsJson(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return try {
            val obj = JSONObject(raw)
            val result = mutableMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                result[k] = obj.optString(k, "")
            }
            result
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
