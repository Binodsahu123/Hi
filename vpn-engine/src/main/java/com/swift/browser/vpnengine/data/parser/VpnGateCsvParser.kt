package com.swift.browser.vpnengine.data.parser

import com.swift.browser.vpnengine.data.model.VpnProtocol
import com.swift.browser.vpnengine.data.model.VpnServer
import java.io.ByteArrayOutputStream
import kotlin.math.ln

data class CsvParseSummary(
    val servers: List<VpnServer>,
    val skippedMalformedRows: Int,
    val sanitizedDirectiveCount: Int
)

/**
 * RFC-4180 compliant VPN Gate CSV parser with Base64 .ovpn extraction,
 * deterministic stable IDs, and security sanitization. Pure Kotlin (minSdk 24 & JVM test safe).
 */
object VpnGateCsvParser {

    fun parse(csvContent: String): CsvParseSummary {
        if (csvContent.isBlank()) {
            return CsvParseSummary(emptyList(), 0, 0)
        }

        val parsedServers = LinkedHashMap<String, VpnServer>()
        var skippedRows = 0
        var strippedCount = 0

        val records = parseRfc4180Records(csvContent)
        for (fields in records) {
            val first = fields.firstOrNull()?.trim().orEmpty()
            if (first.isEmpty() || first.startsWith("*") || first.startsWith("#")) {
                continue
            }
            if (fields.size < 15) {
                skippedRows++
                continue
            }

            val hostName = fields[0].trim()
            val csvIp = fields[1].trim()
            val rawScore = fields[2].trim().toDoubleOrNull() ?: 0.0
            val csvPing = fields[3].trim().toIntOrNull()?.takeIf { it > 0 } ?: -1
            val speedBps = fields[4].trim().toLongOrNull() ?: 0L
            val countryLong = fields[5].trim().ifBlank { "Unknown" }
            val countryShort = fields[6].trim().uppercase()
            val sessions = fields[7].trim().toIntOrNull() ?: 0
            val uptimeSeconds = fields[8].trim().toLongOrNull() ?: 0L
            val totalUsers = fields[9].trim().toLongOrNull() ?: 0L
            val operator = fields[12].trim()
            val rawBase64 = fields[14].trim().replace("\r", "").replace("\n", "")

            if (csvIp.isBlank() || rawBase64.isBlank()) {
                skippedRows++
                continue
            }

            val decodedOvpnBytes = decodeBase64(rawBase64)
            if (decodedOvpnBytes == null || decodedOvpnBytes.isEmpty()) {
                skippedRows++
                continue
            }

            val sanitized = OvpnConfigSanitizer.sanitize(
                rawConfig = decodedOvpnBytes.toString(Charsets.UTF_8),
                requireInlineCa = true
            )
            if (!sanitized.isValid) {
                skippedRows++
                continue
            }
            strippedCount += sanitized.strippedDirectives.size

            val remoteIp = sanitized.remoteHost ?: csvIp
            val remotePort = sanitized.remotePort ?: 1194
            val transportProto = sanitized.transportProto ?: "UDP"
            val stableId = buildStableId(remoteIp, remotePort, transportProto)
            val sanitizedBase64 = encodeBase64(sanitized.sanitizedConfig.toByteArray(Charsets.UTF_8))

            val speedMbps = (speedBps / 1_000_000L).toInt().coerceAtLeast(0)
            val initialQuality = computeBaseQualityScore(rawScore, speedMbps, csvPing, sessions)

            val locationLabel = when {
                countryShort.isNotBlank() && operator.isNotBlank() -> "$countryShort • $operator"
                countryShort.isNotBlank() -> countryShort
                operator.isNotBlank() -> operator
                else -> "VPN Gate Relay"
            }

            val tags = listOf(
                "VPN Gate",
                "OpenVPN",
                "$transportProto:$remotePort",
                countryShort,
                operator
            ).filter { it.isNotBlank() }.distinct()

            parsedServers[stableId] = VpnServer(
                id = stableId,
                name = hostName.ifBlank { remoteIp },
                country = countryLong,
                city = locationLabel,
                protocol = VpnProtocol.OPENVPN,
                ping = csvPing,
                load = sessions,
                speed = speedMbps,
                isFree = true,
                providerName = "VPN Gate",
                qualityScore = initialQuality,
                tags = tags,
                openVpnConfigBase64 = sanitizedBase64,
                remoteIp = remoteIp,
                remotePort = remotePort,
                transportProto = transportProto,
                countryShort = countryShort,
                uptimeSeconds = uptimeSeconds,
                totalUsers = totalUsers,
                smartScore = initialQuality,
                operatorName = operator
            )
        }

        return CsvParseSummary(
            servers = parsedServers.values.toList(),
            skippedMalformedRows = skippedRows,
            sanitizedDirectiveCount = strippedCount
        )
    }

    fun buildStableId(remoteIp: String, port: Int, proto: String): String {
        return "${remoteIp.trim()}_${port}_${proto.trim().lowercase()}"
    }

    private fun computeBaseQualityScore(
        rawScore: Double,
        speedMbps: Int,
        ping: Int,
        sessions: Int
    ): Float {
        val speedNorm = if (speedMbps > 0) (ln(speedMbps + 1.0) / ln(201.0)).toFloat().coerceIn(0f, 1f) else 0f
        val scoreNorm = if (rawScore > 0.0) (ln(rawScore + 1.0) / ln(5_000_000.0)).toFloat().coerceIn(0f, 1f) else 0.1f
        val pingNorm = if (ping > 0) (1f - (ping / 350f)).coerceIn(0.05f, 1f) else 0.2f
        val loadPenalty = (sessions / 400f).coerceIn(0f, 0.35f)
        return ((speedNorm * 35f) + (scoreNorm * 30f) + (pingNorm * 35f) - (loadPenalty * 25f)).coerceIn(1f, 100f)
    }

    internal fun parseRfc4180Records(input: String): List<List<String>> {
        val records = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        val length = input.length

        while (i < length) {
            val ch = input[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < length && input[i + 1] == '"') {
                        field.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        currentRow.add(field.toString())
                        field.setLength(0)
                    }
                    '\r' -> {
                        if (i + 1 < length && input[i + 1] == '\n') {
                            i++
                        }
                        currentRow.add(field.toString())
                        field.setLength(0)
                        if (currentRow.any { it.isNotBlank() }) {
                            records.add(currentRow.toList())
                        }
                        currentRow.clear()
                    }
                    '\n' -> {
                        currentRow.add(field.toString())
                        field.setLength(0)
                        if (currentRow.any { it.isNotBlank() }) {
                            records.add(currentRow.toList())
                        }
                        currentRow.clear()
                    }
                    else -> field.append(ch)
                }
            }
            i++
        }

        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(field.toString())
            if (currentRow.any { it.isNotBlank() }) {
                records.add(currentRow.toList())
            }
        }
        return records
    }

    fun decodeBase64(input: String): ByteArray? {
        val clean = input.filter { !it.isWhitespace() }
        if (clean.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream((clean.length * 3) / 4)
        var buffer = 0
        var bits = 0

        for (c in clean) {
            if (c == '=') break
            val value = when (c) {
                in 'A'..'Z' -> c.code - 'A'.code
                in 'a'..'z' -> c.code - 'a'.code + 26
                in '0'..'9' -> c.code - '0'.code + 52
                '+' -> 62
                '/' -> 63
                else -> return null
            }
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    fun encodeBase64(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val hasB1 = i + 1 < bytes.size
            val hasB2 = i + 2 < bytes.size
            val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0

            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(alphabet[(triple shr 18) and 0x3F])
            sb.append(alphabet[(triple shr 12) and 0x3F])
            sb.append(if (hasB1) alphabet[(triple shr 6) and 0x3F] else '=')
            sb.append(if (hasB2) alphabet[triple and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }
}
