package com.swift.browser.vpnengine.data.parser

data class SanitizedOvpnResult(
    val sanitizedConfig: String,
    val strippedDirectives: List<String>,
    val remoteHost: String?,
    val remotePort: Int?,
    val transportProto: String?,
    val hasCa: Boolean,
    val hasClientDirective: Boolean,
    val errors: List<String>
) {
    val isValid: Boolean
        get() = errors.isEmpty()
}

/**
 * Validates and sanitizes OpenVPN (.ovpn) configuration text against an allowlist/denylist
 * before persistence or execution. Prevents untrusted volunteer/downloaded configs from
 * executing shell hooks or overriding controlled management sockets.
 */
object OvpnConfigSanitizer {

    private val dangerousDirectives = setOf(
        "script-security",
        "up",
        "down",
        "route-up",
        "route-pre-down",
        "ipchange",
        "client-connect",
        "client-disconnect",
        "learn-address",
        "auth-user-pass-verify",
        "tls-verify",
        "tls-export-cert",
        "plugin",
        "setenv",
        "setenv-safe",
        "management",
        "management-client",
        "management-hold",
        "management-query-passwords",
        "management-signal",
        "management-up-down",
        "daemon",
        "writepid",
        "log",
        "log-append",
        "status",
        "cd",
        "chroot",
        "user",
        "group",
        "block-outside-dns",
        "route-method",
        "ip-win32",
        "register-dns",
        "windows-driver",
        "mlock",
        "tmp-dir",
        "persist-local-ip"
    )

    private val whitespaceRegex = Regex("\\s+")

    fun sanitize(rawConfig: String, requireInlineCa: Boolean = false): SanitizedOvpnResult {
        val outputLines = mutableListOf<String>()
        val stripped = mutableListOf<String>()
        var remoteHost: String? = null
        var remotePort: Int? = null
        var transportProto: String? = null
        var hasClient = false
        var hasInlineCa = false
        var hasCaDirective = false

        var insideXmlBlock: String? = null

        val lines = rawConfig.replace("\r\n", "\n").split("\n")
        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue

            if (insideXmlBlock != null) {
                outputLines.add(trimmed)
                if (trimmed.equals("</$insideXmlBlock>", ignoreCase = true)) {
                    insideXmlBlock = null
                }
                continue
            }

            if (trimmed.startsWith("#") || trimmed.startsWith(";")) {
                continue
            }

            if (trimmed.startsWith("<") && !trimmed.startsWith("</")) {
                val tag = trimmed.removePrefix("<").substringBefore(">").trim().lowercase()
                if (tag == "ca") hasInlineCa = true
                if (!trimmed.contains("</$tag>", ignoreCase = true)) {
                    insideXmlBlock = tag
                }
                outputLines.add(trimmed)
                continue
            }

            val tokens = trimmed.split(whitespaceRegex)
            val directive = tokens.firstOrNull()?.lowercase().orEmpty()
            if (directive.isEmpty()) continue

            if (directive in dangerousDirectives) {
                stripped.add(directive)
                continue
            }

            when (directive) {
                "client" -> hasClient = true
                "ca" -> hasCaDirective = true
                "proto" -> {
                    val protoArg = tokens.getOrNull(1)?.lowercase()
                    transportProto = normalizeProto(protoArg) ?: transportProto
                }
                "remote" -> {
                    val hostArg = tokens.getOrNull(1)
                    if (!hostArg.isNullOrBlank() && remoteHost == null) {
                        remoteHost = hostArg
                        val portCandidate = tokens.getOrNull(2)?.toIntOrNull()
                        if (portCandidate != null && portCandidate in 1..65535) {
                            remotePort = portCandidate
                        }
                        val remoteProto = normalizeProto(tokens.getOrNull(3))
                        if (remoteProto != null && transportProto == null) {
                            transportProto = remoteProto
                        }
                    }
                }
            }

            outputLines.add(trimmed)
        }

        val hasValidCa = if (requireInlineCa) hasInlineCa else (hasInlineCa || hasCaDirective)
        val errors = mutableListOf<String>()
        if (!hasClient) errors.add("Missing 'client' directive")
        if (remoteHost.isNullOrBlank()) errors.add("Missing valid 'remote' endpoint")
        if (!hasValidCa) errors.add("Missing CA certificate")

        return SanitizedOvpnResult(
            sanitizedConfig = outputLines.joinToString("\n"),
            strippedDirectives = stripped.distinct(),
            remoteHost = remoteHost,
            remotePort = remotePort ?: 1194,
            transportProto = transportProto ?: "UDP",
            hasCa = hasValidCa,
            hasClientDirective = hasClient,
            errors = errors
        )
    }

    private fun normalizeProto(raw: String?): String? {
        if (raw == null) return null
        val lower = raw.lowercase()
        return when {
            lower.startsWith("tcp") -> "TCP"
            lower.startsWith("udp") -> "UDP"
            else -> null
        }
    }
}
