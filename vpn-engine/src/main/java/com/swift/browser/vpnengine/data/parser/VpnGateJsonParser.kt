package com.swift.browser.vpnengine.data.parser

import com.swift.browser.vpnengine.data.model.ProbeStatus
import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnServer
import org.json.JSONArray
import org.json.JSONObject

/**
 * Parses JSON VPN Gate feeds/snapshots and serializes live server pools into
 * structured JSON for offline caching and user export.
 */
object VpnGateJsonParser {

    fun parse(jsonText: String): List<VpnServer> {
        val trimmed = jsonText.trim()
        if (trimmed.isEmpty()) return emptyList()

        return try {
            val array = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> {
                    val root = JSONObject(trimmed)
                    root.optJSONArray("servers") ?: root.optJSONArray("relays") ?: JSONArray()
                }
                else -> return emptyList()
            }

            val result = LinkedHashMap<String, VpnServer>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val country = obj.optString("country", obj.optString("countryLong", "Unknown")).trim()
                val countryShort = obj.optString("countryShort", "").trim().uppercase()
                val rawHost = obj.optString("hostName", obj.optString("name", "")).trim()
                val rawIp = obj.optString("remoteIp", obj.optString("ip", "")).trim()
                val rawOvpn = obj.optString("ovpnConfig", "").trim()
                val rawBase64 = obj.optString("openVpnConfigBase64", obj.optString("ovpnBase64", "")).trim()

                val ovpnText = when {
                    rawOvpn.isNotBlank() -> rawOvpn
                    rawBase64.isNotBlank() -> VpnGateCsvParser.decodeBase64(rawBase64)?.toString(Charsets.UTF_8).orEmpty()
                    else -> ""
                }
                if (ovpnText.isBlank()) continue

                val sanitized = OvpnConfigSanitizer.sanitize(ovpnText, requireInlineCa = false)
                if (!sanitized.isValid) continue

                val remoteIp = sanitized.remoteHost ?: rawIp
                if (remoteIp.isBlank()) continue
                val remotePort = sanitized.remotePort ?: obj.optInt("remotePort", 1194)
                val proto = sanitized.transportProto ?: obj.optString("transportProto", "UDP").uppercase()
                val stableId = VpnGateCsvParser.buildStableId(remoteIp, remotePort, proto)

                val ping = obj.optInt("ping", -1)
                val speedVal = obj.optLong("speedMbps", obj.optLong("speed", 0L))
                val speedMbps = if (speedVal > 10_000L) (speedVal / 1_000_000L).toInt() else speedVal.toInt()
                val sessions = obj.optInt("load", obj.optInt("numVpnSessions", 0))
                val uptime = obj.optLong("uptimeSeconds", obj.optLong("uptime", 0L))
                val operator = obj.optString("operatorName", obj.optString("operator", "")).trim()
                val verifiedPing = if (obj.has("verifiedPingMs") && !obj.isNull("verifiedPingMs")) {
                    obj.optInt("verifiedPingMs").takeIf { it > 0 }
                } else {
                    null
                }
                val quality = obj.optDouble("qualityScore", 50.0).toFloat()

                val sanitizedB64 = VpnGateCsvParser.encodeBase64(sanitized.sanitizedConfig.toByteArray(Charsets.UTF_8))
                val locationLabel = when {
                    countryShort.isNotBlank() && operator.isNotBlank() -> "$countryShort • $operator"
                    countryShort.isNotBlank() -> countryShort
                    operator.isNotBlank() -> operator
                    else -> "VPN Gate Relay"
                }

                result[stableId] = VpnServer(
                    id = stableId,
                    name = rawHost.ifBlank { remoteIp },
                    country = country.ifBlank { "Unknown" },
                    city = locationLabel,
                    protocol = VpnProtocol.OPENVPN,
                    ping = ping,
                    load = sessions,
                    speed = speedMbps.coerceAtLeast(0),
                    isFree = true,
                    providerName = "VPN Gate",
                    qualityScore = quality,
                    tags = listOf("VPN Gate", "OpenVPN", "$proto:$remotePort", countryShort, operator)
                        .filter { it.isNotBlank() }
                        .distinct(),
                    openVpnConfigBase64 = sanitizedB64,
                    remoteIp = remoteIp,
                    remotePort = remotePort,
                    transportProto = proto,
                    countryShort = countryShort,
                    uptimeSeconds = uptime,
                    verifiedPingMs = verifiedPing,
                    smartScore = obj.optDouble("smartScore", quality.toDouble()).toFloat(),
                    operatorName = operator,
                    probeStatus = if (verifiedPing != null) ProbeStatus.LIVE else ProbeStatus.UNCHECKED
                )
            }
            result.values.toList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun exportSnapshotJson(servers: List<VpnServer>, fetchedAtMs: Long = System.currentTimeMillis()): String {
        val arr = JSONArray()
        for (srv in servers) {
            val obj = JSONObject().apply {
                put("id", srv.id)
                put("name", srv.name)
                put("country", srv.country)
                put("countryShort", srv.countryShort)
                put("remoteIp", srv.remoteIp)
                put("remotePort", srv.remotePort)
                put("transportProto", srv.transportProto)
                put("ping", srv.ping)
                if (srv.verifiedPingMs != null) put("verifiedPingMs", srv.verifiedPingMs)
                put("probeStatus", srv.probeStatus.name)
                put("speedMbps", srv.speed)
                put("load", srv.load)
                put("uptimeSeconds", srv.uptimeSeconds)
                put("smartScore", srv.smartScore.toDouble())
                put("qualityScore", srv.qualityScore.toDouble())
                put("operatorName", srv.operatorName)
                put("openVpnConfigBase64", srv.openVpnConfigBase64 ?: "")
            }
            arr.put(obj)
        }
        return JSONObject().apply {
            put("source", "vpngate.net")
            put("fetchedAtMs", fetchedAtMs)
            put("totalCount", servers.size)
            put("liveCount", servers.count { it.probeStatus == ProbeStatus.LIVE })
            put("deadCount", servers.count { it.isDead })
            put("servers", arr)
        }.toString(2)
    }
}
