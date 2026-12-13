package com.swift.browser.vpnengine.data.local

import android.content.Context
import com.swift.browser.vpnengine.data.model.VpnServer
import com.swift.browser.vpnengine.data.parser.VpnGateCsvParser
import com.swift.browser.vpnengine.data.parser.VpnGateJsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Automatically persists sanitized .ovpn config files per live relay and a live
 * vpngate_live_snapshot.json catalog inside internal app storage.
 */
class VpnConfigStorageManager(private val context: Context) {

    private val rootDir: File
        get() = File(context.filesDir, "vpn_gate_configs").apply { mkdirs() }

    private val ovpnDir: File
        get() = File(rootDir, "ovpn").apply { mkdirs() }

    fun getSnapshotJsonFile(): File = File(rootDir, "vpngate_live_snapshot.json")

    fun getOvpnFile(serverId: String): File {
        val safeName = serverId.replace(Regex("[^a-zA-Z0-9_.-]"), "_")
        return File(ovpnDir, "$safeName.ovpn")
    }

    suspend fun saveLiveCatalogFiles(
        servers: List<VpnServer>,
        fetchedAtMs: Long = System.currentTimeMillis()
    ): File = withContext(Dispatchers.IO) {
        val snapshotFile = getSnapshotJsonFile()
        val jsonContent = VpnGateJsonParser.exportSnapshotJson(servers, fetchedAtMs)
        snapshotFile.writeText(jsonContent)

        val activeFiles = HashSet<String>(servers.size)
        for (srv in servers) {
            val b64 = srv.openVpnConfigBase64 ?: continue
            val ovpnBytes = VpnGateCsvParser.decodeBase64(b64) ?: continue
            val file = getOvpnFile(srv.id)
            activeFiles.add(file.name)
            if (!file.exists()) {
                file.writeBytes(ovpnBytes)
            }
        }

        // Remove stale .ovpn files from servers no longer in catalog
        ovpnDir.listFiles()?.forEach { existing ->
            if (existing.name !in activeFiles) {
                existing.delete()
            }
        }
        snapshotFile
    }
}
