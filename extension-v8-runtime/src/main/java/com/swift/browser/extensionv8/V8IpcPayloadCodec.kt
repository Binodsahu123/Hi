package com.swift.browser.extensionv8

import android.content.Context
import java.io.File
import java.util.UUID

/**
 * Transfers arbitrarily large JS scripts, module blobs, and host-API JSON payloads across
 * Binder IPC without ever hitting Android's 1 MiB Binder transaction buffer limit.
 * Payloads <= INLINE_THRESHOLD_CHARS travel inline; larger payloads spill to a private
 * app-cache file shared by UID between the main process and :v8worker, then get deleted on read.
 */
internal object V8IpcPayloadCodec {
    private const val INLINE_THRESHOLD_CHARS = 96 * 1024
    private const val IPC_DIR_NAME = "orion_v8_ipc"

    data class EncodedPayload(
        val value: String,
        val isFilePath: Boolean
    )

    private fun ipcDir(context: Context): File {
        val dir = File(context.applicationContext.cacheDir, IPC_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun encode(context: Context, raw: String, tag: String): EncodedPayload {
        if (raw.length <= INLINE_THRESHOLD_CHARS) {
            return EncodedPayload(raw, false)
        }
        val file = File(ipcDir(context), "${tag}_${System.nanoTime()}_${UUID.randomUUID()}.dat")
        file.writeText(raw, Charsets.UTF_8)
        return EncodedPayload(file.absolutePath, true)
    }

    fun decode(context: Context, value: String?, isFilePath: Boolean): String {
        val raw = value.orEmpty()
        if (!isFilePath || raw.isBlank()) return raw
        val file = File(raw)
        val allowedRoot = ipcDir(context).canonicalFile.path.trimEnd(File.separatorChar) + File.separator
        val targetPath = runCatching { file.canonicalFile.path }.getOrDefault("")
        if (!targetPath.startsWith(allowedRoot)) {
            return ""
        }
        return try {
            if (file.isFile) file.readText(Charsets.UTF_8) else ""
        } finally {
            runCatching { file.delete() }
        }
    }

    fun cleanupStaleFiles(context: Context, maxAgeMs: Long = 10 * 60 * 1000L) {
        val dir = File(context.applicationContext.cacheDir, IPC_DIR_NAME)
        if (!dir.isDirectory) return
        val cutoff = System.currentTimeMillis() - maxAgeMs
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.lastModified() < cutoff) {
                runCatching { f.delete() }
            }
        }
    }
}
