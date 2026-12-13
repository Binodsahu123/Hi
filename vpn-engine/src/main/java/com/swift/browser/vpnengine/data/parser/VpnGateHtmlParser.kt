package com.swift.browser.vpnengine.data.parser

data class HtmlVpnGateCandidate(
    val fqdn: String,
    val ip: String,
    val tcpPort: Int?,
    val udpPort: Int?,
    val countryHint: String,
    val countryShort: String,
    val pingMs: Int = -1,
    val speedMbps: Int = 0,
    val sessions: Int = 0,
    val downloadConfigUrl: String
)

/**
 * Fallback parser for https://www.vpngate.net/en/ HTML listings.
 * Extracts do_openvpn.aspx relay download links and IP/port/speed/ping metadata when CSV APIs are unreachable.
 */
object VpnGateHtmlParser {

    private val rowRegex = Regex("<tr[^>]*>(.*?)</tr>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val linkRegex = Regex("href=['\"]?([^'\"\\s>]*do_openvpn\\.aspx\\?[^'\"\\s>]+)['\"]?", RegexOption.IGNORE_CASE)
    private val ipv4Regex = Regex("\\b(\\d{1,3}(?:\\.\\d{1,3}){3})\\b")
    private val pingRegex = Regex("\\b(\\d{1,4})\\s*ms\\b", RegexOption.IGNORE_CASE)
    private val speedRegex = Regex("(\\d+(?:\\.\\d+)?)\\s*Mbps\\b", RegexOption.IGNORE_CASE)
    private val sessionsRegex = Regex("\\b(\\d{1,5})\\s*sessions\\b", RegexOption.IGNORE_CASE)
    private val tagStripRegex = Regex("<[^>]+>")

    fun extractCandidates(html: String, baseUrl: String = "https://www.vpngate.net/en/"): List<HtmlVpnGateCandidate> {
        if (html.isBlank()) return emptyList()
        val results = LinkedHashMap<String, HtmlVpnGateCandidate>()
        val rows = rowRegex.findAll(html)

        for (rowMatch in rows) {
            val rowHtml = rowMatch.groupValues[1]
            val linkMatch = linkRegex.find(rowHtml) ?: continue
            val rawHref = linkMatch.groupValues[1].replace("&amp;", "&")
            val params = parseQueryParams(rawHref.substringAfter("?", ""))
            val ip = params["ip"] ?: ipv4Regex.find(rowHtml)?.groupValues?.getOrNull(1) ?: continue
            val fqdn = params["fqdn"] ?: ip
            val tcpPort = params["tcp"]?.toIntOrNull()?.takeIf { it in 1..65535 }
            val udpPort = params["udp"]?.toIntOrNull()?.takeIf { it in 1..65535 }
            val sid = params["sid"].orEmpty()
            val hid = params["hid"].orEmpty()

            val plainText = rowHtml.replace(tagStripRegex, " ").replace(Regex("\\s+"), " ").trim()
            val countryHint = extractCountryHint(plainText, ip)
            val countryShort = resolveCountryShort(countryHint)
            val pingMs = pingRegex.find(plainText)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
            val speedMbps = speedRegex.find(plainText)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.toInt() ?: 0
            val sessions = sessionsRegex.find(plainText)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

            val resolvedDownloadUrl = buildConfigDownloadUrl(
                baseUrl = baseUrl,
                fqdn = fqdn,
                ip = ip,
                tcpPort = tcpPort,
                udpPort = udpPort,
                sid = sid,
                hid = hid
            )

            val key = "${ip}_${tcpPort ?: 0}_${udpPort ?: 0}"
            results[key] = HtmlVpnGateCandidate(
                fqdn = fqdn,
                ip = ip,
                tcpPort = tcpPort,
                udpPort = udpPort,
                countryHint = countryHint,
                countryShort = countryShort,
                pingMs = pingMs,
                speedMbps = speedMbps,
                sessions = sessions,
                downloadConfigUrl = resolvedDownloadUrl
            )
        }
        return results.values.toList()
    }

    private fun buildConfigDownloadUrl(
        baseUrl: String,
        fqdn: String,
        ip: String,
        tcpPort: Int?,
        udpPort: Int?,
        sid: String,
        hid: String
    ): String {
        val origin = baseUrl.substringBefore("/en").trimEnd('/')
        val queryParts = mutableListOf<String>()
        if (fqdn.isNotBlank()) queryParts.add("fqdn=$fqdn")
        queryParts.add("ip=$ip")
        if (tcpPort != null && tcpPort > 0) {
            queryParts.add("tcp=$tcpPort")
        } else if (udpPort != null && udpPort > 0) {
            queryParts.add("udp=$udpPort")
        }
        if (sid.isNotBlank()) queryParts.add("sid=$sid")
        if (hid.isNotBlank()) queryParts.add("hid=$hid")
        return "$origin/common/openvpn_download.aspx?${queryParts.joinToString("&")}"
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        if (query.isBlank()) return map
        for (pair in query.split("&")) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = pair.substring(0, eq).trim().lowercase()
                val v = pair.substring(eq + 1).trim()
                map[k] = v
            }
        }
        return map
    }

    private fun extractCountryHint(plainText: String, ip: String): String {
        val prefix = plainText.substringBefore(ip).trim()
        val words = prefix.split(" ").filter { it.isNotBlank() && it.all { ch -> ch.isLetter() || ch == ',' || ch == '.' } }
        return words.take(3).joinToString(" ").ifBlank { "VPN Gate" }
    }

    private fun resolveCountryShort(countryName: String): String {
        val norm = countryName.trim().lowercase()
        return when {
            norm.contains("japan") -> "JP"
            norm.contains("united states") || norm == "usa" -> "US"
            norm.contains("korea") -> "KR"
            norm.contains("united kingdom") -> "GB"
            norm.contains("germany") -> "DE"
            norm.contains("singapore") -> "SG"
            norm.contains("thailand") -> "TH"
            norm.contains("viet") -> "VN"
            norm.contains("indonesia") -> "ID"
            norm.contains("india") -> "IN"
            norm.contains("canada") -> "CA"
            norm.contains("australia") -> "AU"
            norm.contains("france") -> "FR"
            norm.contains("netherlands") -> "NL"
            norm.contains("taiwan") -> "TW"
            norm.contains("hong kong") -> "HK"
            norm.contains("brazil") -> "BR"
            else -> ""
        }
    }
}
