package com.swift.browser.vpnengine.domain

enum class ProviderCategory {
    IMPORTED_PROFILES,
    VPNGATE_PUBLIC_RELAYS
}

data class StoreItem(
    val id: String,
    val name: String,
    val description: String,
    val category: ProviderCategory,
    val isInstalled: Boolean,
    val requiresSubscription: Boolean
)

class VpnStoreManager {
    fun getAvailableProviders(): List<StoreItem> {
        return listOf(
            StoreItem(
                id = "vpngate",
                name = "VPN Gate Public Relays",
                description = "Dynamic volunteer OpenVPN servers from University of Tsukuba VPN Gate",
                category = ProviderCategory.VPNGATE_PUBLIC_RELAYS,
                isInstalled = true,
                requiresSubscription = false
            ),
            StoreItem(
                id = "imported_custom",
                name = "Custom Imported Profiles",
                description = "User-imported sanitized .ovpn OpenVPN configurations",
                category = ProviderCategory.IMPORTED_PROFILES,
                isInstalled = true,
                requiresSubscription = false
            )
        )
    }
}
