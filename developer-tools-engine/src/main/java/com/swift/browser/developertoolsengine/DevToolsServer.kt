package com.swift.browser.developertoolsengine

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Serves the exact bundled Chromium DevTools frontend imported from the Unix Shells
 * source ZIP. The server binds only to IPv4 loopback and deliberately never fetches
 * a hosted Google/Chromium frontend at runtime.
 */
class DevToolsServer(
    private val context: Context,
    requestedPort: Int = 0
) : NanoHTTPD("127.0.0.1", requestedPort) {

    data class BundledAsset(
        val stream: InputStream,
        val mimeType: String,
        val bareMimeType: String
    )

    companion object {
        private const val TAG = "SwiftDevToolsServer"
        private const val ASSET_ROOT = "devtools_frontend"
        private const val HTTP_READ_TIMEOUT_MS = 30_000

        internal fun sanitizeAssetPath(rawPath: String): String? {
            val base = rawPath.substringBefore('?').ifBlank { "/" }
            val decoded = try {
                // Treat '+' literally in paths, then decode percent-encoding before checking traversal.
                URLDecoder.decode(base.replace("+", "%2B"), StandardCharsets.UTF_8.name())
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (decoded.contains('\\') || decoded.contains('\u0000') ||
                decoded.split('/').any { it == ".." || it == "." }
            ) {
                return null
            }
            val normalized = if (decoded.startsWith("/bundled/", ignoreCase = true)) {
                decoded.removePrefix("/bundled")
            } else {
                decoded
            }
            return if (normalized == "/") "/devtools_app.html" else normalized
        }

        internal fun openBundledAsset(context: Context, rawPath: String): BundledAsset? {
            val safePath = sanitizeAssetPath(rawPath) ?: return null
            val relativePath = safePath.removePrefix("/")
            return try {
                val stream = context.assets.open("$ASSET_ROOT/$relativePath")
                BundledAsset(
                    stream = stream,
                    mimeType = mimeType(safePath),
                    bareMimeType = bareMimeType(safePath)
                )
            } catch (_: IOException) {
                if (relativePath.startsWith("core/i18n/locales/") && relativePath.endsWith(".json")) {
                    try {
                        val fallbackStream = context.assets.open("$ASSET_ROOT/core/i18n/locales/en-US.json")
                        return BundledAsset(
                            stream = fallbackStream,
                            mimeType = "application/json; charset=utf-8",
                            bareMimeType = "application/json"
                        )
                    } catch (_: IOException) { }
                }
                try {
                    val stream = context.assets.open("$ASSET_ROOT/$relativePath/index.html")
                    BundledAsset(
                        stream = stream,
                        mimeType = "text/html; charset=utf-8",
                        bareMimeType = "text/html"
                    )
                } catch (_: IOException) {
                    Log.d(TAG, "Bundled DevTools asset not found: $relativePath")
                    null
                }
            }
        }

        internal fun bareMimeType(path: String): String = when {
            path.endsWith(".html", true) -> "text/html"
            path.endsWith(".js", true) || path.endsWith(".mjs", true) -> "application/javascript"
            path.endsWith(".css", true) -> "text/css"
            path.endsWith(".json", true) || path.endsWith(".map", true) -> "application/json"
            path.endsWith(".svg", true) -> "image/svg+xml"
            path.endsWith(".png", true) -> "image/png"
            path.endsWith(".avif", true) -> "image/avif"
            path.endsWith(".webp", true) -> "image/webp"
            path.endsWith(".gif", true) -> "image/gif"
            path.endsWith(".jpg", true) || path.endsWith(".jpeg", true) -> "image/jpeg"
            path.endsWith(".ico", true) -> "image/x-icon"
            path.endsWith(".woff", true) -> "font/woff"
            path.endsWith(".woff2", true) -> "font/woff2"
            path.endsWith(".ttf", true) -> "font/ttf"
            path.endsWith(".otf", true) -> "font/otf"
            path.endsWith(".wasm", true) -> "application/wasm"
            path.endsWith(".webmanifest", true) -> "application/manifest+json"
            else -> "application/octet-stream"
        }

        internal fun mimeType(path: String): String = when (val bare = bareMimeType(path)) {
            "text/html", "application/javascript", "text/css", "application/json" -> "$bare; charset=utf-8"
            else -> bare
        }
    }

    @Volatile
    private var didStart = false

    fun startLocal(): Int {
        if (!didStart) {
            start(HTTP_READ_TIMEOUT_MS, false)
            didStart = true
        }
        return listeningPort
    }

    override fun serve(session: IHTTPSession): Response {
        val rawRequestedPath = session.uri.substringBefore('?').ifBlank { "/" }
        val safePath = sanitizeAssetPath(rawRequestedPath)
            ?: return errorResponse(Response.Status.FORBIDDEN, "Invalid asset path")

        val asset = openBundledAsset(context, safePath)
            ?: return errorResponse(Response.Status.NOT_FOUND, "DevTools asset not found: ${safePath.removePrefix("/")}")

        return try {
            val bytes = asset.stream.use { it.readBytes() }
            val response = newFixedLengthResponse(
                Response.Status.OK,
                asset.mimeType,
                ByteArrayInputStream(bytes),
                bytes.size.toLong()
            )
            response.addHeader("Cache-Control", "no-store")
            response.addHeader("Access-Control-Allow-Origin", "*")
            response
        } catch (e: IOException) {
            errorResponse(Response.Status.INTERNAL_ERROR, "Failed reading DevTools asset: ${e.message}")
        }
    }

    private fun errorResponse(status: Response.IStatus, message: String): Response =
        newFixedLengthResponse(status, "text/plain; charset=utf-8", message)

    override fun stop() {
        didStart = false
        super.stop()
    }
}
