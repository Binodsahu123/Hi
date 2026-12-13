package com.swift.browser.vpnengine.domain

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class DownloadConfig(
    val url: String,
    val providerName: String
)

class VpnDownloadManager(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
) {
    private val _downloadProgress = MutableStateFlow(0f)
    val downloadProgress: StateFlow<Float> = _downloadProgress.asStateFlow()

    private val _isDownloading = MutableStateFlow(false)
    val isDownloading: StateFlow<Boolean> = _isDownloading.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    suspend fun downloadProviderConfig(config: DownloadConfig): File? {
        val trimmedUrl = config.url.trim()
        if (!trimmedUrl.startsWith("https://", ignoreCase = true) &&
            !trimmedUrl.startsWith("http://", ignoreCase = true)
        ) {
            _lastError.value = "Invalid config URL scheme"
            return null
        }

        _isDownloading.value = true
        _downloadProgress.value = 0f
        _lastError.value = null

        return withContext(Dispatchers.IO) {
            var tempFile: File? = null
            try {
                val request = Request.Builder()
                    .url(trimmedUrl)
                    .header("User-Agent", "SwiftBrowser-VPNGate/2.0 (Android)")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        _lastError.value = "HTTP ${response.code} downloading config"
                        return@withContext null
                    }
                    val body = response.body ?: run {
                        _lastError.value = "Empty response body"
                        return@withContext null
                    }

                    val ext = inferConfigExtension(trimmedUrl)
                    val outFile = File.createTempFile("provider_config_", ext)
                    tempFile = outFile

                    val contentLength = body.contentLength()
                    body.byteStream().use { input ->
                        FileOutputStream(outFile).use { output ->
                            val buffer = ByteArray(4096)
                            var totalRead = 0L
                            var bytesRead: Int
                            while (input.read(buffer).also { bytesRead = it } != -1) {
                                totalRead += bytesRead
                                if (totalRead > MAX_CONFIG_BYTES) {
                                    throw IllegalStateException("Config file exceeds 5 MB safety limit")
                                }
                                output.write(buffer, 0, bytesRead)
                                _downloadProgress.value = if (contentLength > 0) {
                                    (totalRead.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f)
                                } else {
                                    (_downloadProgress.value + 0.1f).coerceAtMost(0.95f)
                                }
                            }
                            output.flush()
                        }
                    }
                    _downloadProgress.value = 1f
                    outFile
                }
            } catch (e: Exception) {
                Log.w(TAG, "Config download failed: ${e.message}")
                _lastError.value = e.message ?: "Download error"
                runCatching { tempFile?.delete() }
                null
            } finally {
                _isDownloading.value = false
            }
        }
    }

    private fun inferConfigExtension(url: String): String {
        val cleanPath = url.substringBefore("?").substringBefore("#").lowercase()
        return when {
            cleanPath.endsWith(".conf") -> ".conf"
            cleanPath.endsWith(".zip") -> ".zip"
            else -> ".ovpn"
        }
    }

    companion object {
        private const val TAG = "VpnDownloadManager"
        private const val MAX_CONFIG_BYTES = 5L * 1024L * 1024L
    }
}
