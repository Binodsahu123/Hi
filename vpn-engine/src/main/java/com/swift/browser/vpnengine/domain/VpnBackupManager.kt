package com.swift.browser.vpnengine.domain

import android.content.Context
import com.swift.browser.vpnengine.data.model.VpnConnectionMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RestoredBackupData(
    val settings: VpnSettings,
    val favorites: Set<String>,
    val recents: List<String>
)

class VpnBackupManager(private val context: Context) {

    fun createBackup(settings: VpnSettings, favorites: Set<String>, recents: List<String>): File {
        val backupDir = File(context.filesDir, "vpn_backups")
        if (!backupDir.exists()) backupDir.mkdirs()

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val backupFile = File(backupDir, "vpn_backup_$timestamp.json")

        val settingsJson = JSONObject().apply {
            put("autoConnect", settings.autoConnect)
            put("connectOnWifi", settings.connectOnWifi)
            put("connectOnMobile", settings.connectOnMobile)
            put("splitTunneling", settings.splitTunneling)
            put("browserOnlyMode", settings.browserOnlyMode)
            put("killSwitch", settings.killSwitch)
            put("alwaysOn", settings.alwaysOn)
            put("preferTcp443", settings.preferTcp443)
            put("blockWebRtcLeaks", settings.blockWebRtcLeaks)
            put("notifications", settings.notifications)
            put("theme", settings.theme)
            put("selectedDns", settings.selectedDns)
            put("autoRefreshInterval", settings.autoRefreshInterval)
            put("refreshOnAppOpen", settings.refreshOnAppOpen)
            put("refreshOnVpnScreenOpen", settings.refreshOnVpnScreenOpen)
            put("refreshOnWifiOnly", settings.refreshOnWifiOnly)
            put("backgroundRefresh", settings.backgroundRefresh)
            put("connectionMode", settings.connectionMode.name)
        }

        val root = JSONObject().apply {
            put("schemaVersion", 2)
            put("createdAtMs", System.currentTimeMillis())
            put("settings", settingsJson)
            put("favorites", JSONArray(favorites.toList()))
            put("recents", JSONArray(recents))
        }

        backupFile.writeText(root.toString(2))
        return backupFile
    }

    fun parseBackup(file: File): RestoredBackupData? {
        if (!file.exists()) return null
        return try {
            parseBackupJson(file.readText())
        } catch (_: Exception) {
            null
        }
    }

    fun parseBackupJson(jsonText: String): RestoredBackupData? {
        return try {
            val root = JSONObject(jsonText)
            val sObj = root.optJSONObject("settings") ?: JSONObject()
            val modeName = sObj.optString("connectionMode", VpnConnectionMode.NORMAL.name)
            val mode = runCatching { VpnConnectionMode.valueOf(modeName) }.getOrDefault(VpnConnectionMode.NORMAL)

            val settings = VpnSettings(
                autoConnect = sObj.optBoolean("autoConnect", false),
                connectOnWifi = sObj.optBoolean("connectOnWifi", false),
                connectOnMobile = sObj.optBoolean("connectOnMobile", false),
                splitTunneling = sObj.optBoolean("splitTunneling", true),
                killSwitch = sObj.optBoolean("killSwitch", false),
                alwaysOn = sObj.optBoolean("alwaysOn", false),
                notifications = sObj.optBoolean("notifications", true),
                theme = sObj.optString("theme", "System"),
                selectedDns = sObj.optString("selectedDns", "auto"),
                autoRefreshInterval = sObj.optLong("autoRefreshInterval", 0L),
                refreshOnAppOpen = sObj.optBoolean("refreshOnAppOpen", true),
                refreshOnVpnScreenOpen = sObj.optBoolean("refreshOnVpnScreenOpen", true),
                refreshOnWifiOnly = sObj.optBoolean("refreshOnWifiOnly", false),
                backgroundRefresh = sObj.optBoolean("backgroundRefresh", false),
                connectionMode = mode,
                browserOnlyMode = sObj.optBoolean("browserOnlyMode", true),
                preferTcp443 = sObj.optBoolean("preferTcp443", false),
                blockWebRtcLeaks = sObj.optBoolean("blockWebRtcLeaks", true)
            )

            val favArray = root.optJSONArray("favorites") ?: JSONArray()
            val favs = buildSet {
                for (i in 0 until favArray.length()) {
                    val v = favArray.optString(i)
                    if (v.isNotBlank()) add(v)
                }
            }

            val recArray = root.optJSONArray("recents") ?: JSONArray()
            val recents = buildList {
                for (i in 0 until recArray.length()) {
                    val v = recArray.optString(i)
                    if (v.isNotBlank()) add(v)
                }
            }

            RestoredBackupData(settings = settings, favorites = favs, recents = recents)
        } catch (_: Exception) {
            null
        }
    }

    fun restoreBackup(file: File): Boolean = parseBackup(file) != null

    fun getAvailableBackups(): List<File> {
        val backupDir = File(context.filesDir, "vpn_backups")
        return backupDir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
    }
}
