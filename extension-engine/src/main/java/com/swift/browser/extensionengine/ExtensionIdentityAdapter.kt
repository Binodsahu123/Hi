package com.swift.browser.extensionengine

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Chrome Identity API (`chrome.identity.*`) for OAuth2 authentication flows,
 * `https://<ext-id>.chromiumapp.org/` web auth redirection interception,
 * profile info, and non-synthetic token caching.
 */
class ExtensionIdentityAdapter(
    private val context: Context,
    private val permissionManager: PermissionManager,
    private val registry: ExtensionRegistry
) {
    companion object {
        private val pendingAuthFlows = ConcurrentHashMap<String, CompletableDeferred<String>>()
        private const val AUTH_FLOW_TIMEOUT_MS = 120_000L

        /**
         * Called by the browser navigation/interception pipeline whenever a navigation targets
         * `https://<ext-id>.chromiumapp.org/<path>` or `chrome-extension://<ext-id>/<path>` during an active OAuth flow.
         */
        fun onWebAuthRedirect(redirectedUrl: String): Boolean {
            val uri = runCatching { Uri.parse(redirectedUrl) }.getOrNull() ?: return false
            val host = uri.host?.lowercase() ?: return false
            val extId = when {
                host.endsWith(".chromiumapp.org") -> host.removeSuffix(".chromiumapp.org")
                uri.scheme.equals("chrome-extension", ignoreCase = true) -> host
                else -> null
            } ?: return false

            val deferred = pendingAuthFlows.remove(extId) ?: return false
            deferred.complete(redirectedUrl)
            return true
        }

        fun extractTokenFromRedirectUrl(redirectedUrl: String): String? {
            val uri = runCatching { Uri.parse(redirectedUrl) }.getOrNull() ?: return null
            val fragment = uri.fragment
            if (!fragment.isNullOrBlank()) {
                for (pair in fragment.split("&")) {
                    val idx = pair.indexOf('=')
                    if (idx > 0) {
                        val k = Uri.decode(pair.substring(0, idx))
                        val v = Uri.decode(pair.substring(idx + 1))
                        if ((k == "access_token" || k == "token" || k == "id_token") && v.isNotBlank()) {
                            return v
                        }
                    }
                }
            }
            val queryToken = uri.getQueryParameter("access_token")
                ?: uri.getQueryParameter("token")
                ?: uri.getQueryParameter("code")
            return queryToken?.takeIf { it.isNotBlank() }
        }
    }

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences("extension_identity_tokens", Context.MODE_PRIVATE)
    }
    private val cachedTokens = ConcurrentHashMap<String, String>()

    private fun verifyIdentityPermission(sender: ExtensionSender): ParsedExtension {
        val ext = registry.getExtension(sender.extensionId)
            ?: throw SecurityException("SecurityError: Extension ${sender.extensionId} not found.")
        if (!permissionManager.hasApiPermission(sender.extensionId, ext.permissions, "identity")) {
            throw SecurityException("SecurityError: Extension does not have 'identity' permission.")
        }
        return ext
    }

    fun getRedirectURL(sender: ExtensionSender, path: String? = null): String {
        val cleanId = sender.extensionId.trim().lowercase()
        val cleanPath = path?.trim()?.removePrefix("/") ?: ""
        return "https://$cleanId.chromiumapp.org/$cleanPath"
    }

    suspend fun getAuthToken(
        sender: ExtensionSender,
        details: JSONObject?,
        browserDelegate: BrowserDelegate? = null
    ): JSONObject {
        val ext = verifyIdentityPermission(sender)
        val extId = sender.extensionId.lowercase()
        val interactive = details?.optBoolean("interactive", false) ?: false

        val cached = cachedTokens[extId] ?: prefs.getString("token_$extId", null)
        if (!cached.isNullOrBlank()) {
            cachedTokens[extId] = cached
            return JSONObject().put("token", cached)
        }

        // Check if manifest declares oauth2.client_id and scopes
        val manifestObj = runCatching { JSONObject(ext.manifestJson) }.getOrNull()
        val oauth2 = manifestObj?.optJSONObject("oauth2")
        val clientId = oauth2?.optString("client_id", "")?.trim().orEmpty()
        val scopesArr = details?.optJSONArray("scopes") ?: oauth2?.optJSONArray("scopes")
        val scopes = buildList {
            if (scopesArr != null) {
                for (i in 0 until scopesArr.length()) {
                    val s = scopesArr.optString(i, "").trim()
                    if (s.isNotEmpty()) add(s)
                }
            }
        }

        if (clientId.isBlank() || scopes.isEmpty()) {
            throw IllegalStateException("OAuth2 client_id and scopes are not configured in manifest.json and no cached token exists.")
        }

        val authEndpoint = oauth2?.optString("auth_uri", "https://accounts.google.com/o/oauth2/v2/auth")
            ?.ifBlank { "https://accounts.google.com/o/oauth2/v2/auth" }
            ?: "https://accounts.google.com/o/oauth2/v2/auth"
        val redirectUri = getRedirectURL(sender)
        val authUrl = Uri.parse(authEndpoint).buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("response_type", "token")
            .appendQueryParameter("redirect_uri", redirectUri)
            .appendQueryParameter("scope", scopes.joinToString(" "))
            .build()
            .toString()

        val redirectResult = launchWebAuthFlow(
            sender = sender,
            details = JSONObject().put("url", authUrl).put("interactive", interactive),
            browserDelegate = browserDelegate
        )
        val token = extractTokenFromRedirectUrl(redirectResult)
            ?: throw IllegalStateException("OAuth2 redirect did not contain an access_token")

        cachedTokens[extId] = token
        prefs.edit().putString("token_$extId", token).apply()
        return JSONObject().put("token", token)
    }

    fun getProfileUserInfo(sender: ExtensionSender, details: JSONObject?): JSONObject {
        verifyIdentityPermission(sender)
        val email = prefs.getString("profile_email_${sender.extensionId.lowercase()}", "") ?: ""
        val id = prefs.getString("profile_id_${sender.extensionId.lowercase()}", "") ?: ""
        return JSONObject().apply {
            put("email", email)
            put("id", id)
        }
    }

    suspend fun launchWebAuthFlow(
        sender: ExtensionSender,
        details: JSONObject,
        browserDelegate: BrowserDelegate?
    ): String {
        verifyIdentityPermission(sender)
        val url = details.optString("url", "").trim()
        if (url.isBlank()) throw IllegalArgumentException("Missing required parameter: url")

        val interactive = details.optBoolean("interactive", true)
        val extId = sender.extensionId.trim().lowercase()
        val expectedHost = "$extId.chromiumapp.org"

        // If the supplied URL is already the redirect target (e.g. pre-authenticated callback), resolve immediately.
        val parsedInitial = runCatching { Uri.parse(url) }.getOrNull()
        if (parsedInitial?.host?.equals(expectedHost, ignoreCase = true) == true) {
            extractTokenFromRedirectUrl(url)?.let { token ->
                cachedTokens[extId] = token
                prefs.edit().putString("token_$extId", token).apply()
            }
            return url
        }

        // First attempt a non-interactive redirect check (handles silent OAuth session 302s)
        val silentRedirect = trySilentHttpRedirect(url, expectedHost)
        if (silentRedirect != null) {
            extractTokenFromRedirectUrl(silentRedirect)?.let { token ->
                cachedTokens[extId] = token
                prefs.edit().putString("token_$extId", token).apply()
            }
            return silentRedirect
        }

        if (!interactive) {
            throw IllegalStateException("User interaction required for launchWebAuthFlow")
        }

        if (browserDelegate == null) {
            throw IllegalStateException("Interactive launchWebAuthFlow requires an active browser tab host")
        }

        val deferred = CompletableDeferred<String>()
        pendingAuthFlows[extId]?.cancel()
        pendingAuthFlows[extId] = deferred

        withContext(Dispatchers.Main) {
            browserDelegate.createTab(url, true)
        }

        val finalRedirectUrl = withTimeoutOrNull(AUTH_FLOW_TIMEOUT_MS) {
            deferred.await()
        } ?: run {
            pendingAuthFlows.remove(extId)
            throw IllegalStateException("User cancelled or timed out during launchWebAuthFlow")
        }

        extractTokenFromRedirectUrl(finalRedirectUrl)?.let { token ->
            cachedTokens[extId] = token
            prefs.edit().putString("token_$extId", token).apply()
        }
        return finalRedirectUrl
    }

    private suspend fun trySilentHttpRedirect(authUrl: String, expectedRedirectHost: String): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                var currentUrl = authUrl
                for (hop in 0 until 5) {
                    val conn = (URL(currentUrl).openConnection() as? HttpURLConnection) ?: return@runCatching null
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 4_000
                    conn.readTimeout = 4_000
                    conn.requestMethod = "GET"
                    val code = conn.responseCode
                    val location = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (code in 300..399 && !location.isNullOrBlank()) {
                        val resolved = URL(URL(currentUrl), location).toString()
                        val host = Uri.parse(resolved).host?.lowercase() ?: ""
                        if (host == expectedRedirectHost || host.endsWith(".chromiumapp.org")) {
                            return@runCatching resolved
                        }
                        currentUrl = resolved
                    } else {
                        break
                    }
                }
                null
            }.getOrNull()
        }

    fun clearAllCachedAuthTokens(sender: ExtensionSender): JSONObject {
        verifyIdentityPermission(sender)
        val extId = sender.extensionId.lowercase()
        cachedTokens.remove(extId)
        prefs.edit().remove("token_$extId").apply()
        return JSONObject().put("status", "success")
    }

    fun removeCachedAuthToken(sender: ExtensionSender, details: JSONObject): JSONObject {
        verifyIdentityPermission(sender)
        val extId = sender.extensionId.lowercase()
        val token = details.optString("token", "")
        if (token.isNotBlank() && (cachedTokens[extId] == token || prefs.getString("token_$extId", null) == token)) {
            cachedTokens.remove(extId)
            prefs.edit().remove("token_$extId").apply()
        }
        return JSONObject().put("status", "success")
    }
}
