package com.swift.browser.extensionengine

import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Resolves Chrome WebExtension `_locales/<locale>/messages.json` bundles and
 * expands `__MSG_<key>__` placeholders in manifest fields (name, short_name, description).
 */
object ExtensionLocaleResolver {

    private val MSG_PLACEHOLDER_REGEX = Regex("__MSG_([A-Za-z0-9_@]+)__")

    /**
     * Locates the best matching `_locales/<locale>/messages.json` file for the device's
     * current locale, falling back to the manifest's `default_locale`, English, or the
     * first available locale directory.
     */
    fun findMessagesFile(
        extensionDir: File,
        defaultLocale: String = "",
        locale: Locale = Locale.getDefault()
    ): File? {
        val localesDir = File(extensionDir, "_locales")
        if (!localesDir.exists() || !localesDir.isDirectory) return null

        val langCode = locale.language.trim()
        val country = locale.country.trim()
        val fullUnderscore = if (langCode.isNotBlank() && country.isNotBlank()) "${langCode}_$country" else langCode
        val fullHyphen = fullUnderscore.replace("_", "-")
        val normalizedDefault = defaultLocale.trim()

        val candidates = buildList {
            if (fullUnderscore.isNotBlank()) add(fullUnderscore)
            if (fullHyphen.isNotBlank()) add(fullHyphen)
            if (langCode.isNotBlank()) add(langCode)
            if (normalizedDefault.isNotBlank()) {
                add(normalizedDefault)
                add(normalizedDefault.replace("-", "_"))
                add(normalizedDefault.replace("_", "-"))
            }
            add("en")
            add("en_US")
            add("en-US")
        }.distinct()

        // Direct path lookup first (fast path)
        for (candidate in candidates) {
            val file = File(localesDir, "$candidate/messages.json")
            if (file.exists() && file.isFile) return file
        }

        // Case-insensitive directory match (Chrome treats locale folder names case-insensitively)
        val subfolders = localesDir.listFiles { f -> f.isDirectory }.orEmpty()
        for (candidate in candidates) {
            val match = subfolders.firstOrNull { it.name.equals(candidate, ignoreCase = true) }
            if (match != null) {
                val file = File(match, "messages.json")
                if (file.exists() && file.isFile) return file
            }
        }

        // Fallback to any valid messages.json inside _locales
        for (sub in subfolders) {
            val file = File(sub, "messages.json")
            if (file.exists() && file.isFile) return file
        }
        return null
    }

    fun stripUtf8Bom(text: String): String {
        return if (text.isNotEmpty() && text[0] == '\uFEFF') text.substring(1) else text
    }

    /**
     * Loads and validates the extension's active `messages.json` as a compact JSON string.
     * Returns `"{}"` if no valid locale bundle exists.
     */
    fun loadMessagesJson(
        extensionDir: File,
        defaultLocale: String = "",
        locale: Locale = Locale.getDefault()
    ): String {
        return try {
            val messagesFile = findMessagesFile(extensionDir, defaultLocale, locale) ?: return "{}"
            JSONObject(stripUtf8Bom(messagesFile.readText(Charsets.UTF_8))).toString()
        } catch (_: Exception) {
            "{}"
        }
    }

    /**
     * Expands all `__MSG_<key>__` placeholders in [rawValue] using `_locales/<locale>/messages.json`.
     * Supports both full placeholders (`__MSG_appName__`) and embedded placeholders (`__MSG_appName__ Pro`).
     */
    fun resolveManifestString(
        extensionDir: File,
        rawValue: String,
        defaultLocale: String = "",
        locale: Locale = Locale.getDefault()
    ): String {
        if (rawValue.isBlank() || !rawValue.contains("__MSG_")) {
            return rawValue
        }
        val messagesFile = findMessagesFile(extensionDir, defaultLocale, locale) ?: return rawValue
        val messagesMap = try {
            val root = JSONObject(stripUtf8Bom(messagesFile.readText(Charsets.UTF_8)))
            val map = HashMap<String, String>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val msg = root.optJSONObject(key)?.optString("message", "").orEmpty()
                if (msg.isNotBlank()) {
                    map[key.lowercase(Locale.ROOT)] = msg
                }
            }
            map
        } catch (_: Exception) {
            return rawValue
        }

        if (messagesMap.isEmpty()) return rawValue

        return MSG_PLACEHOLDER_REGEX.replace(rawValue) { match ->
            val lookupKey = match.groupValues[1].lowercase(Locale.ROOT)
            messagesMap[lookupKey] ?: match.value
        }
    }
}
