package com.swift.browser.vpnengine.data.provider

import com.swift.browser.vpnengine.data.model.VpnProvider

interface ServerProviderLayer {
    suspend fun fetchProviders(): List<VpnProvider>
}
