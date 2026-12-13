package com.swift.browser.extensionengine.ui

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Brightness4
import androidx.compose.material.icons.filled.ElectricBolt
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Wallet
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.swift.browser.extensionengine.ExtensionEngineApi
import com.swift.browser.extensionengine.ParsedExtension
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

object ExtensionIconMapper {

    private val decodedIconCache = LruCache<String, ImageBitmap>(64)

    fun getCachedIcon(cacheKey: String): ImageBitmap? = synchronized(decodedIconCache) {
        decodedIconCache.get(cacheKey)
    }

    fun putCachedIcon(cacheKey: String, bitmap: ImageBitmap) = synchronized(decodedIconCache) {
        decodedIconCache.put(cacheKey, bitmap)
    }

    fun getIconForExtension(extensionId: String, extensionName: String): ImageVector {
        val lowerId = extensionId.lowercase(Locale.ROOT)
        val lowerName = extensionName.lowercase(Locale.ROOT)

        return when {
            lowerId.contains("metamask") || lowerName.contains("metamask") || lowerId == "ext_metamask" -> Icons.Default.Wallet
            lowerId.contains("grok_4") || lowerName.contains("grok 4") || lowerId == "ext_grok_4" -> Icons.Default.SmartToy
            lowerId.contains("grok_automation") || lowerName.contains("grok auto") || lowerId == "ext_grok_automation" -> Icons.Default.ElectricBolt
            lowerId.contains("dark_reader") || lowerName.contains("dark reader") || lowerId == "ext_dark_reader" -> Icons.Default.Brightness4
            lowerId.contains("adblock") || lowerName.contains("adblock") || lowerName.contains("ublock") || lowerId == "ext_adblock" -> Icons.Default.Shield
            else -> Icons.Default.Extension
        }
    }
}

@Composable
fun ExtensionBrandIcon(
    extension: ParsedExtension,
    api: ExtensionEngineApi,
    tabId: String? = null,
    tint: Color = MaterialTheme.colorScheme.primary,
    contentDescription: String? = null,
    modifier: Modifier = Modifier
) {
    val iconFile = remember(extension.id, extension.iconPath, tabId) {
        runCatching { api.getExtensionIconFile(extension, tabId) }.getOrNull()
    }
    val cacheKey = iconFile?.let { "${it.absolutePath}#${it.lastModified()}" }
    val bitmap by produceState<ImageBitmap?>(
        initialValue = cacheKey?.let { ExtensionIconMapper.getCachedIcon(it) },
        key1 = cacheKey
    ) {
        if (iconFile == null || cacheKey == null) {
            value = null
            return@produceState
        }
        ExtensionIconMapper.getCachedIcon(cacheKey)?.let { cached ->
            value = cached
            return@produceState
        }
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                BitmapFactory.decodeFile(iconFile.absolutePath)?.asImageBitmap()
            }.getOrNull()
        }
        if (decoded != null) {
            ExtensionIconMapper.putCachedIcon(cacheKey, decoded)
        }
        value = decoded
    }

    val resolvedBitmap = bitmap
    if (resolvedBitmap != null) {
        Image(
            bitmap = resolvedBitmap,
            contentDescription = contentDescription,
            contentScale = ContentScale.Fit,
            modifier = modifier.clip(RoundedCornerShape(6.dp))
        )
    } else {
        Icon(
            imageVector = ExtensionIconMapper.getIconForExtension(extension.id, extension.name),
            contentDescription = contentDescription,
            tint = tint,
            modifier = modifier
        )
    }
}

