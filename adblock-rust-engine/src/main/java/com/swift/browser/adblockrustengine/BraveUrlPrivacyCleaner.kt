package com.swift.browser.adblockrustengine

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import java.net.URLDecoder
import java.util.regex.Pattern

/**
 * Brave Browser URL Sanitizer enforcing:
 * 1. `debounce.json`: bypasses ad/affiliate/AMP tracking hops directly to the destination URL.
 * 2. `clean-urls.json`: strips site-specific tracking parameters (e.g., `fbclid`, `gclid`, `si`, `utm_*`, etc.).
 */
class BraveUrlPrivacyCleaner(private val appContext: Context) {

    data class CleanUrlOutcome(
        val cleanedUrl: String,
        val kind: String // "DEBOUNCE" or "CLEAN_URL"
    )

    private data class DebounceRule(
        val includeMatchers: List<Pattern>,
        val excludeMatchers: List<Pattern>,
        val action: String,
        val param: String,
        val prependScheme: String?,
        val redirectTemplate: String?
    )

    private data class CleanUrlRule(
        val includeMatchers: List<Pattern>,
        val excludeMatchers: List<Pattern>,
        val params: Set<String>
    )

    @Volatile
    private var loaded = false

    @Volatile
    private var debounceRules: List<DebounceRule> = emptyList()

    @Volatile
    private var cleanUrlRules: List<CleanUrlRule> = emptyList()

    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            debounceRules = loadDebounceRules()
            cleanUrlRules = loadCleanUrlRules()
            loaded = true
        }
    }

    fun processUrl(rawUrl: String): CleanUrlOutcome? {
        if (!rawUrl.startsWith("http://", ignoreCase = true) && !rawUrl.startsWith("https://", ignoreCase = true)) {
            return null
        }
        ensureLoaded()

        var currentUrl = rawUrl
        var kind: String? = null

        // Stage 1: Brave Debounce & De-AMP bounce unwrapping (up to 3 hops safely)
        for (hop in 0 until 3) {
            val debounced = tryDebounce(currentUrl) ?: break
            if (debounced == currentUrl) break
            currentUrl = debounced
            kind = "DEBOUNCE"
        }

        // Stage 2: Brave Clean-URLs tracking parameter removal
        val stripped = stripCleanUrlParams(currentUrl)
        if (stripped != null && stripped != currentUrl) {
            currentUrl = stripped
            if (kind == null) kind = "CLEAN_URL"
        }

        return if (kind != null && currentUrl != rawUrl) {
            CleanUrlOutcome(currentUrl, kind)
        } else {
            null
        }
    }

    private fun tryDebounce(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        for (rule in debounceRules) {
            if (rule.includeMatchers.none { it.matcher(url).matches() }) continue
            if (rule.excludeMatchers.any { it.matcher(url).matches() }) continue

            when (rule.action) {
                "redirect", "base64,redirect" -> {
                    val rawParam = runCatching { uri.getQueryParameter(rule.param) }.getOrNull() ?: continue
                    val decoded = if (rule.action.startsWith("base64")) {
                        runCatching {
                            String(Base64.decode(rawParam, Base64.URL_SAFE or Base64.DEFAULT), Charsets.UTF_8)
                        }.getOrNull()
                    } else {
                        rawParam
                    }?.trim() ?: continue
                    val target = if (decoded.startsWith("http://", ignoreCase = true) || decoded.startsWith("https://", ignoreCase = true)) {
                        decoded
                    } else if (decoded.startsWith("aHR0c", ignoreCase = true)) {
                        runCatching { String(Base64.decode(decoded, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()
                    } else null
                    if (target != null && (target.startsWith("http://", true) || target.startsWith("https://", true))) {
                        return target
                    }
                }
                "regex-path" -> {
                    val path = uri.encodedPath ?: continue
                    val rx = runCatching { Pattern.compile(rule.param) }.getOrNull() ?: continue
                    val m = rx.matcher(path)
                    if (m.find() && m.groupCount() >= 1) {
                        val extracted = m.group(1) ?: continue
                        val schemePrefix = rule.prependScheme?.let { "$it://" } ?: ""
                        val candidate = if (extracted.startsWith("http://", true) || extracted.startsWith("https://", true)) {
                            extracted
                        } else {
                            schemePrefix + extracted
                        }
                        if (candidate.startsWith("http://", true) || candidate.startsWith("https://", true)) {
                            return candidate
                        }
                    }
                }
                "regex-path-template" -> {
                    val tmpl = rule.redirectTemplate ?: continue
                    val path = uri.encodedPath ?: continue
                    val rx = runCatching { Pattern.compile(rule.param) }.getOrNull() ?: continue
                    val m = rx.matcher(path)
                    if (m.find()) {
                        var res = tmpl
                        for (g in 1..m.groupCount()) {
                            res = res.replace("\$$g", m.group(g) ?: "")
                        }
                        if (res.startsWith("http://", true) || res.startsWith("https://", true)) {
                            return res
                        }
                    }
                }
            }
        }
        return null
    }

    private fun stripCleanUrlParams(url: String): String? {
        val qIdx = url.indexOf('?')
        if (qIdx < 0 || qIdx == url.length - 1) return null

        val paramsToDrop = HashSet<String>()
        for (rule in cleanUrlRules) {
            if (rule.includeMatchers.any { it.matcher(url).matches() } &&
                rule.excludeMatchers.none { it.matcher(url).matches() }
            ) {
                paramsToDrop.addAll(rule.params)
            }
        }
        if (paramsToDrop.isEmpty()) return null

        val fragIdx = url.indexOf('#', qIdx)
        val queryPart = if (fragIdx >= 0) url.substring(qIdx + 1, fragIdx) else url.substring(qIdx + 1)
        val fragmentPart = if (fragIdx >= 0) url.substring(fragIdx) else ""
        val basePart = url.substring(0, qIdx)

        val pairs = queryPart.split('&')
        val kept = ArrayList<String>(pairs.size)
        var modified = false

        for (pair in pairs) {
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            val rawName = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            val decodedName = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            if (rawName in paramsToDrop || decodedName in paramsToDrop || rawName.lowercase() in paramsToDrop) {
                modified = true
            } else {
                kept.add(pair)
            }
        }

        if (!modified) return null
        return if (kept.isEmpty()) {
            basePart + fragmentPart
        } else {
            basePart + "?" + kept.joinToString("&") + fragmentPart
        }
    }

    private fun loadDebounceRules(): List<DebounceRule> {
        return try {
            val raw = appContext.assets.open("adblock/debounce.json").bufferedReader().use { it.readText() }
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val inc = compilePatterns(obj.optJSONArray("include"))
                    if (inc.isEmpty()) continue
                    add(
                        DebounceRule(
                            includeMatchers = inc,
                            excludeMatchers = compilePatterns(obj.optJSONArray("exclude")),
                            action = obj.optString("action", "redirect"),
                            param = obj.optString("param", ""),
                            prependScheme = obj.optString("prepend_scheme", "").takeIf { it.isNotEmpty() },
                            redirectTemplate = obj.optString("redirect_url_template", "").takeIf { it.isNotEmpty() }
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w("BraveUrlCleaner", "Unable to load debounce.json: ${t.message}")
            emptyList()
        }
    }

    private fun loadCleanUrlRules(): List<CleanUrlRule> {
        return try {
            val raw = appContext.assets.open("adblock/clean-urls.json").bufferedReader().use { it.readText() }
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val inc = compilePatterns(obj.optJSONArray("include"))
                    if (inc.isEmpty()) continue
                    val paramsArr = obj.optJSONArray("params") ?: continue
                    val params = HashSet<String>(paramsArr.length())
                    for (j in 0 until paramsArr.length()) {
                        val p = paramsArr.optString(j, "")
                        if (p.isNotEmpty()) params.add(p)
                    }
                    if (params.isEmpty()) continue
                    add(
                        CleanUrlRule(
                            includeMatchers = inc,
                            excludeMatchers = compilePatterns(obj.optJSONArray("exclude")),
                            params = params
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w("BraveUrlCleaner", "Unable to load clean-urls.json: ${t.message}")
            emptyList()
        }
    }

    private fun compilePatterns(arr: JSONArray?): List<Pattern> {
        if (arr == null || arr.length() == 0) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val pat = arr.optString(i, "")
                if (pat.isNotEmpty()) {
                    matchPatternToRegex(pat)?.let { add(it) }
                }
            }
        }
    }

    private fun matchPatternToRegex(matchPattern: String): Pattern? {
        return runCatching {
            val sb = StringBuilder("^")
            var pattern = matchPattern
            if (pattern.startsWith("*://")) {
                sb.append("https?://")
                pattern = pattern.substring(4)
            }
            if (pattern.startsWith("*.")) {
                sb.append("(?:[^/]+\\.)?")
                pattern = pattern.substring(2)
            }
            for (ch in pattern) {
                when (ch) {
                    '*' -> sb.append(".*")
                    '.', '+', '?', '^', '$', '(', ')', '[', ']', '{', '}', '|', '\\' -> {
                        sb.append('\\').append(ch)
                    }
                    else -> sb.append(ch)
                }
            }
            sb.append('$')
            Pattern.compile(sb.toString(), Pattern.CASE_INSENSITIVE)
        }.getOrNull()
    }
}
