package com.swift.browser.browserengine

import com.swift.browser.permissionengine.EngineStateModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object EngineRegistry {
    private val _engines = MutableStateFlow<Map<String, EngineStateModel>>(
        mapOf(
            "browser_core" to EngineStateModel(engineId = "browser_core", engineName = "Browser Core"),
            "privacy_engine" to EngineStateModel(engineId = "privacy_engine", engineName = "Privacy Engine", dependencyIds = listOf("browser_core")),
            "devmode_engine" to EngineStateModel(engineId = "devmode_engine", engineName = "DevMode Engine", dependencyIds = listOf("browser_core")),
            "ai_engine" to EngineStateModel(engineId = "ai_engine", engineName = "AI Engine", dependencyIds = listOf("browser_core")),
            "extension_engine" to EngineStateModel(engineId = "extension_engine", engineName = "Extension Engine", dependencyIds = listOf("browser_core", "extension_v8_runtime")),
            "extension_v8_runtime" to EngineStateModel(engineId = "extension_v8_runtime", engineName = "Extension V8 Runtime", dependencyIds = listOf("browser_core")),
            "devtools_engine" to EngineStateModel(engineId = "devtools_engine", engineName = "Developer Tools Engine", dependencyIds = listOf("browser_core")),
            "history_engine" to EngineStateModel(engineId = "history_engine", engineName = "History Engine", dependencyIds = listOf("browser_core")),
            "bookmark_engine" to EngineStateModel(engineId = "bookmark_engine", engineName = "Bookmark Engine", dependencyIds = listOf("browser_core")),
            "download_engine" to EngineStateModel(engineId = "download_engine", engineName = "Download Engine", dependencyIds = listOf("browser_core")),
            "tab_engine" to EngineStateModel(engineId = "tab_engine", engineName = "Tab Engine", dependencyIds = listOf("browser_core")),
            "adblock_rust_engine" to EngineStateModel(engineId = "adblock_rust_engine", engineName = "AdBlock Rust Engine", dependencyIds = listOf("browser_core", "privacy_engine")),
            "security_engine" to EngineStateModel(engineId = "security_engine", engineName = "Security Engine", dependencyIds = listOf("browser_core")),
            "permission_engine" to EngineStateModel(engineId = "permission_engine", engineName = "Permission Engine", dependencyIds = listOf("browser_core")),
            "cookie_engine" to EngineStateModel(engineId = "cookie_engine", engineName = "Cookie Engine", dependencyIds = listOf("browser_core")),
            "network_engine" to EngineStateModel(engineId = "network_engine", engineName = "Network Core Engine", dependencyIds = listOf("browser_core")),
            "vpn_engine" to EngineStateModel(engineId = "vpn_engine", engineName = "VPN Engine", dependencyIds = listOf("browser_core", "network_engine")),
            "settings_engine" to EngineStateModel(engineId = "settings_engine", engineName = "Settings Engine", dependencyIds = listOf("browser_core")),
            "notification_engine" to EngineStateModel(engineId = "notification_engine", engineName = "Notification Engine", dependencyIds = listOf("browser_core"))
        )
    )
    val engines: StateFlow<Map<String, EngineStateModel>> = _engines.asStateFlow()

    fun getEngine(engineId: String): EngineStateModel? {
        return _engines.value[engineId]
    }

    fun updateEngineState(engineId: String, transform: (EngineStateModel) -> EngineStateModel) {
        val currentMap = _engines.value.toMutableMap()
        val oldState = currentMap[engineId] ?: EngineStateModel(engineId = engineId, engineName = engineId)
        currentMap[engineId] = transform(oldState)
        _engines.value = currentMap
    }
}
