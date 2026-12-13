package com.swift.browser.developertoolsengine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Descriptor for a Chrome extension DevTools panel registered via `chrome.devtools.panels.create`
 * or an extension's `devtools_page` manifest declaration.
 */
data class DevToolsExtensionPanelDescriptor(
    val panelId: String,
    val extensionId: String,
    val extensionName: String,
    val title: String,
    val iconPath: String,
    val pagePath: String,
    val pageUrl: String
)

/**
 * Thread-safe registry for extension-provided DevTools panels exposed inside `DeveloperToolsPanel`.
 */
object DevToolsExtensionPanelRegistry {
    private val panelsById = ConcurrentHashMap<String, DevToolsExtensionPanelDescriptor>()
    private val _panels = MutableStateFlow<List<DevToolsExtensionPanelDescriptor>>(emptyList())
    val panels: StateFlow<List<DevToolsExtensionPanelDescriptor>> = _panels.asStateFlow()

    fun registerPanel(descriptor: DevToolsExtensionPanelDescriptor) {
        panelsById[descriptor.panelId] = descriptor
        publish()
    }

    fun removePanelsForExtension(extensionId: String) {
        val cleanId = extensionId.trim().lowercase()
        panelsById.entries.removeIf { it.value.extensionId.trim().lowercase() == cleanId }
        publish()
    }

    fun clearAll() {
        panelsById.clear()
        publish()
    }

    private fun publish() {
        _panels.value = panelsById.values.sortedWith(
            compareBy<DevToolsExtensionPanelDescriptor> { it.extensionName.lowercase() }
                .thenBy { it.title.lowercase() }
        )
    }
}
