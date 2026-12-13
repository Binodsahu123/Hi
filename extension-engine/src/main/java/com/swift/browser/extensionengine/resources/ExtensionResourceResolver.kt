package com.swift.browser.extensionengine.resources

import android.content.Context
import com.swift.browser.extensionengine.ExtensionDirectoryResolver
import com.swift.browser.extensionengine.ExtensionError
import com.swift.browser.extensionengine.ExtensionRegistry
import com.swift.browser.extensionengine.PathSanitizer
import com.swift.browser.extensionengine.PermissionManager
import com.swift.browser.extensionengine.origin.ExtensionUrl
import com.swift.browser.extensionengine.security.ExtensionCspPolicy
import com.swift.browser.extensionengine.security.ExtensionPageType
import java.io.File
import java.io.InputStream

data class ExtensionResourceResult(
    val extensionId: String,
    val resourcePath: String,
    val mimeType: String,
    val encoding: String?,
    val file: File?,
    val inputStreamProvider: (() -> InputStream)?,
    val headers: Map<String, String>,
    val statusCode: Int = 200,
    val reasonPhrase: String = "OK"
)

/**
 * Production-Grade Extension Resource Resolver.
 * Performs canonical path containment verification, origin isolation, access policy enforcement,
 * and header generation for extension resource loading.
 */
class ExtensionResourceResolver(
    private val context: Context,
    private val registry: ExtensionRegistry,
    private val permissionManager: PermissionManager? = null
) {

    fun resolveResource(
        requestUrlStr: String,
        initiatorUrlStr: String? = null,
        isPrivate: Boolean = false,
        pageType: ExtensionPageType = ExtensionPageType.EXTENSION_PAGE
    ): ExtensionResourceResult {
        // 1. Parse Extension URL
        val urlResult = ExtensionUrl.parseExtensionUrl(requestUrlStr)
            ?: throw ExtensionError.SecurityError.InvalidExtensionOrigin(
                requestUrlStr,
                "Failed to parse valid chrome-extension:// URL"
            )

        val extensionId = urlResult.extensionId
        val resourcePath = urlResult.resourcePath

        // 2. Fetch Extension from Registry
        val ext = registry.getExtension(extensionId)
            ?: throw ExtensionError.SecurityError.ExtensionNotFound(extensionId)

        if (!registry.isExtensionEnabled(extensionId)) {
            throw ExtensionError.SecurityError.AccessDenied(extensionId, "Extension is currently disabled")
        }

        // 3. Private Mode Policy Check
        if (isPrivate) {
            val allowedInPrivate = ext.allowedInPrivate ||
                    (permissionManager?.isAllowedInPrivate(extensionId) == true)
            if (!allowedInPrivate) {
                throw ExtensionError.SecurityError.AccessDenied(
                    extensionId,
                    "Extension disallowed in private browsing mode"
                )
            }
        }

        // 4. Resource Access Policy Check
        val accessDecision = ExtensionResourceAccessPolicy.evaluateAccess(
            requestUrlStr = requestUrlStr,
            initiatorUrlStr = initiatorUrlStr,
            ext = ext,
            isPrivate = isPrivate
        )

        if (!accessDecision.isAllowed) {
            throw ExtensionError.SecurityError.ResourceNotAccessible(
                extensionId,
                resourcePath,
                "Web access to private extension resource is denied"
            )
        }

        // Handle dynamically generated background page
        if (resourcePath.equals("_generated_background_page.html", ignoreCase = true)) {
            val csp = ExtensionCspPolicy.getCspForExtension(ext, pageType)
            val headers = buildHeaders(extensionId, csp)
            val bootJs = ExtensionDirectoryResolver.bootstrapProvider?.invoke(extensionId) ?: ""
            val scriptTag = "<script>\n$bootJs\n</script>"
            val injectedHtml = "<!DOCTYPE html>\n<html>\n<head>\n$scriptTag\n</head>\n<body></body>\n</html>"
            val htmlBytes = injectedHtml.toByteArray(Charsets.UTF_8)

            return ExtensionResourceResult(
                extensionId = extensionId,
                resourcePath = resourcePath,
                mimeType = "text/html",
                encoding = "UTF-8",
                file = null,
                inputStreamProvider = { java.io.ByteArrayInputStream(htmlBytes) },
                headers = headers
            )
        }

        // 5. Canonical Path Containment Check
        val extensionDir = ExtensionDirectoryResolver.getExtensionDir(context, extensionId, ext.name)
        val fileLookupPath = resourcePath.substringBefore('?').substringBefore('#')
        val targetFile = ExtensionDirectoryResolver.findFileCaseInsensitive(extensionDir, fileLookupPath)

        if (targetFile == null) {
            throw ExtensionError.SecurityError.ResourceNotAccessible(
                extensionId,
                resourcePath,
                "Requested resource does not exist on disk"
            )
        }

        try {
            PathSanitizer.checkCanonicalContainment(extensionDir, targetFile)
        } catch (e: Exception) {
            throw ExtensionError.SecurityError.PathTraversalDetected(resourcePath)
        }

        if (!targetFile.exists() || !targetFile.isFile) {
            throw ExtensionError.SecurityError.ResourceNotAccessible(
                extensionId,
                resourcePath,
                "Target file does not exist or is not a regular file"
            )
        }

        // 6. Response Headers, MIME Type & CSP Setup
        val mimeType = getMimeType(targetFile.extension)
        val encoding = getEncoding(targetFile.extension)
        val csp = ExtensionCspPolicy.getCspForExtension(ext, pageType)
        val isInternalToken = ExtensionResourceAccessPolicy.hasValidInternalContentScriptToken(requestUrlStr)
        val headers = buildHeaders(extensionId, csp, allowWildcardCors = isInternalToken)

        if (mimeType == "text/css") {
            val charsetName = encoding ?: "UTF-8"
            val needsRewrite = if (targetFile.length() <= 64L * 1024L) {
                true
            } else {
                fileContainsExtensionSchemeOrMsg(targetFile, charset(charsetName))
            }
            if (!needsRewrite) {
                return ExtensionResourceResult(
                    extensionId = extensionId,
                    resourcePath = resourcePath,
                    mimeType = mimeType,
                    encoding = encoding,
                    file = targetFile,
                    inputStreamProvider = { java.io.FileInputStream(targetFile) },
                    headers = headers
                )
            }
            val rawCss = targetFile.readText(charset(charsetName))
            if (!rawCss.contains("extension://", ignoreCase = true) && !rawCss.contains("__MSG_@@extension_id__")) {
                return ExtensionResourceResult(
                    extensionId = extensionId,
                    resourcePath = resourcePath,
                    mimeType = mimeType,
                    encoding = encoding,
                    file = targetFile,
                    inputStreamProvider = { java.io.FileInputStream(targetFile) },
                    headers = headers
                )
            }
            val rewrittenCss = rewriteExtensionUrlsInCss(rawCss, extensionId)
            val bytes = rewrittenCss.toByteArray(charset(charsetName))
            return ExtensionResourceResult(
                extensionId = extensionId,
                resourcePath = resourcePath,
                mimeType = mimeType,
                encoding = encoding,
                file = targetFile,
                inputStreamProvider = { java.io.ByteArrayInputStream(bytes) },
                headers = headers
            )
        }

        if (mimeType == "text/html") {
            // Do not mutate extension HTML with an inline bootstrap script here.
            // The page host registers the bootstrap with WebViewCompat at document-start,
            // which preserves the extension's CSP and avoids duplicate bootstrap execution.
            // Still normalize chrome-extension:// / swift-extension:// subresource references in HTML attributes/CSS.
            val charsetName = encoding ?: "UTF-8"
            val rawHtml = targetFile.readText(charset(charsetName))
            if (rawHtml.contains("chrome-extension://", ignoreCase = true) ||
                rawHtml.contains("swift-extension://", ignoreCase = true) ||
                rawHtml.contains("__MSG_@@extension_id__")
            ) {
                val rewrittenHtml = rewriteExtensionUrlsInHtml(rawHtml, extensionId)
                val bytes = rewrittenHtml.toByteArray(charset(charsetName))
                return ExtensionResourceResult(
                    extensionId = extensionId,
                    resourcePath = resourcePath,
                    mimeType = mimeType,
                    encoding = encoding,
                    file = targetFile,
                    inputStreamProvider = { java.io.ByteArrayInputStream(bytes) },
                    headers = headers
                )
            }
            return ExtensionResourceResult(
                extensionId = extensionId,
                resourcePath = resourcePath,
                mimeType = mimeType,
                encoding = encoding,
                file = targetFile,
                inputStreamProvider = { java.io.FileInputStream(targetFile) },
                headers = headers
            )
        }
        return ExtensionResourceResult(
            extensionId = extensionId,
            resourcePath = resourcePath,
            mimeType = mimeType,
            encoding = encoding,
            file = targetFile,
            inputStreamProvider = { java.io.FileInputStream(targetFile) },
            headers = headers
        )
    }

    private fun rewriteExtensionUrlsInCss(rawCss: String, currentExtensionId: String): String {
        val withExtId = rawCss.replace("__MSG_@@extension_id__", currentExtensionId.lowercase())
        return EXTENSION_SCHEME_URL_REGEX.replace(withExtId) { match ->
            val targetId = match.groupValues[1].lowercase()
            ExtensionUrl.toWebViewOrigin(targetId) + "/"
        }
    }

    private fun rewriteExtensionUrlsInHtml(rawHtml: String, currentExtensionId: String): String {
        val withExtId = rawHtml.replace("__MSG_@@extension_id__", currentExtensionId.lowercase())
        return HTML_ATTR_OR_CSS_EXT_URL_REGEX.replace(withExtId) { match ->
            val prefix = match.groupValues[1]
            val targetId = match.groupValues[2].lowercase()
            prefix + ExtensionUrl.toWebViewOrigin(targetId) + "/"
        }
    }

    companion object {
        private val EXTENSION_SCHEME_URL_REGEX = Regex(
            "(?:chrome-extension|swift-extension)://([a-zA-Z0-9._-]+)/",
            RegexOption.IGNORE_CASE
        )
        private val HTML_ATTR_OR_CSS_EXT_URL_REGEX = Regex(
            """((?:href|src|data|poster|action)\s*=\s*["']|url\(\s*["']?)(?:chrome-extension|swift-extension)://([a-zA-Z0-9._-]+)/""",
            RegexOption.IGNORE_CASE
        )
    }

    private fun fileContainsExtensionSchemeOrMsg(file: File, charset: java.nio.charset.Charset): Boolean {
        return try {
            file.bufferedReader(charset).use { reader ->
                val buf = CharArray(8192)
                var overlap = ""
                while (true) {
                    val count = reader.read(buf)
                    if (count <= 0) break
                    val chunk = overlap + String(buf, 0, count)
                    if (chunk.contains("extension://", ignoreCase = true) ||
                        chunk.contains("__MSG_@@extension_id__")
                    ) {
                        return true
                    }
                    overlap = if (chunk.length > 32) chunk.substring(chunk.length - 32) else chunk
                }
                false
            }
        } catch (_: Exception) {
            true
        }
    }

    private fun buildHeaders(
        extensionId: String,
        csp: String,
        allowWildcardCors: Boolean = false
    ): Map<String, String> {
        val headers = HashMap<String, String>()
        headers["Access-Control-Allow-Origin"] = if (allowWildcardCors) "*" else ExtensionUrl.toWebViewOrigin(extensionId)
        headers["Access-Control-Allow-Methods"] = "GET, HEAD, OPTIONS"
        headers["Access-Control-Allow-Headers"] = "Content-Type, Range"
        headers["X-Content-Type-Options"] = "nosniff"
        headers["Cache-Control"] = "no-cache, no-store, must-revalidate"
        headers["Content-Security-Policy"] = csp
        return headers
    }

    private fun getMimeType(extension: String): String {
        return when (extension.lowercase()) {
            "html", "htm" -> "text/html"
            "js", "mjs", "cjs" -> "application/javascript"
            "css" -> "text/css"
            "json", "map" -> "application/json"
            "wasm" -> "application/wasm"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "avif" -> "image/avif"
            "svg" -> "image/svg+xml"
            "ico" -> "image/x-icon"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "eot" -> "application/vnd.ms-fontobject"
            "mp3" -> "audio/mpeg"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "xml" -> "application/xml"
            "txt" -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    private fun getEncoding(extension: String): String? {
        return when (extension.lowercase()) {
            "html", "htm", "js", "mjs", "cjs", "css", "json", "map", "xml", "txt", "svg" -> "UTF-8"
            else -> null
        }
    }
}
