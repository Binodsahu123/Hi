package com.swift.browser.vpnengine.domain

import com.swift.browser.vpnengine.data.parser.OvpnConfigSanitizer
import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.StringReader

data class ValidationResult(
    val isValid: Boolean,
    val protocol: String? = null,
    val errors: List<String> = emptyList(),
    val sanitizedContent: String? = null,
    val strippedDirectives: List<String> = emptyList()
)

class VpnProfileValidator {

    suspend fun validateProfile(file: File): ValidationResult = withContext(Dispatchers.IO) {
        if (!file.exists()) {
            return@withContext ValidationResult(false, null, listOf("File does not exist"))
        }

        val name = file.name.lowercase()
        val content = runCatching { file.readText() }.getOrElse {
            return@withContext ValidationResult(false, null, listOf("Unable to read profile file: ${it.message}"))
        }

        when {
            name.endsWith(".ovpn") -> validateOvpnContent(content, requireInlineCa = false)
            name.endsWith(".conf") -> validateWireGuardContent(content)
            name.endsWith(".zip") -> ValidationResult(
                isValid = false,
                protocol = "PACKAGE",
                errors = listOf("Extract the .ovpn or .conf file from the ZIP archive before importing")
            )
            else -> {
                // Auto-detect based on content structure if extension is generic
                if (content.contains("[Interface]") && content.contains("[Peer]")) {
                    validateWireGuardContent(content)
                } else if (content.contains("client") && content.contains("remote ")) {
                    validateOvpnContent(content, requireInlineCa = false)
                } else {
                    ValidationResult(
                        isValid = false,
                        protocol = null,
                        errors = listOf("Unsupported file format. Use .ovpn (OpenVPN) or .conf (WireGuard)")
                    )
                }
            }
        }
    }

    fun validateOvpnContent(content: String, requireInlineCa: Boolean = false): ValidationResult {
        val sanitized = OvpnConfigSanitizer.sanitize(content, requireInlineCa = requireInlineCa)
        return ValidationResult(
            isValid = sanitized.isValid,
            protocol = "OPENVPN",
            errors = sanitized.errors,
            sanitizedContent = sanitized.sanitizedConfig,
            strippedDirectives = sanitized.strippedDirectives
        )
    }

    /**
     * Validates a WireGuard (.conf) configuration using the official WireGuard Config parser
     * (verifying Curve25519 keys, CIDR interface addresses, peer public keys, and endpoints).
     */
    fun validateWireGuardContent(content: String): ValidationResult {
        val errors = mutableListOf<String>()
        val trimmed = content.trim()
        if (!trimmed.contains("[Interface]")) errors.add("Missing [Interface] section")
        if (!trimmed.contains("PrivateKey")) errors.add("Missing PrivateKey")
        if (!trimmed.contains("[Peer]")) errors.add("Missing [Peer] section")
        if (!trimmed.contains("PublicKey")) errors.add("Missing PublicKey in Peer")
        if (!trimmed.contains("Endpoint")) errors.add("Missing Endpoint")

        if (errors.isNotEmpty()) {
            return ValidationResult(
                isValid = false,
                protocol = "WIREGUARD",
                errors = errors,
                sanitizedContent = null
            )
        }

        return try {
            val parsed = Config.parse(BufferedReader(StringReader(trimmed)))
            if (parsed.peers.isEmpty()) {
                errors.add("WireGuard configuration must contain at least one [Peer]")
            } else if (parsed.peers.none { it.endpoint.isPresent }) {
                errors.add("WireGuard [Peer] is missing a valid host:port Endpoint")
            }
            if (parsed.`interface`.addresses.isEmpty()) {
                errors.add("WireGuard [Interface] is missing an Address assignment")
            }
            ValidationResult(
                isValid = errors.isEmpty(),
                protocol = "WIREGUARD",
                errors = errors,
                sanitizedContent = if (errors.isEmpty()) parsed.toWgQuickString() else null
            )
        } catch (e: BadConfigException) {
            ValidationResult(
                isValid = false,
                protocol = "WIREGUARD",
                errors = listOf("WireGuard syntax error (${e.section}/${e.location}): ${e.reason}"),
                sanitizedContent = null
            )
        } catch (e: Exception) {
            ValidationResult(
                isValid = false,
                protocol = "WIREGUARD",
                errors = listOf("Invalid WireGuard config: ${e.message}"),
                sanitizedContent = null
            )
        }
    }
}
