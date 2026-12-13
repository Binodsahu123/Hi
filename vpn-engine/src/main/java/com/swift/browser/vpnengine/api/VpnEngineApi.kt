package com.swift.browser.vpnengine.api

import android.content.Context
import android.content.Intent
import com.swift.browser.vpnengine.VpnEngineActivity
import com.swift.browser.vpnengine.VpnEngineDependencyContainer
import com.swift.browser.vpnengine.domain.VpnConnectionState
import kotlinx.coroutines.flow.StateFlow

interface VpnEngineApi {
    val connectionState: StateFlow<VpnConnectionState>
    val verifiedExitIp: StateFlow<String?>
    val verifiedCountry: StateFlow<String?>

    fun init(context: Context)
    fun launchVpnUi(context: Context)
    fun isConnected(): Boolean
    fun shouldBlockWebRtcNonProxiedUdp(): Boolean
}

class VpnEngineApiImpl : VpnEngineApi {
    override val connectionState: StateFlow<VpnConnectionState>
        get() = VpnEngineDependencyContainer.stateManager.connectionState

    override val verifiedExitIp: StateFlow<String?>
        get() = VpnEngineDependencyContainer.stateManager.verifiedExitIp

    override val verifiedCountry: StateFlow<String?>
        get() = VpnEngineDependencyContainer.stateManager.verifiedCountry

    override fun init(context: Context) {
        VpnEngineDependencyContainer.initSubsystems(context)
    }

    override fun launchVpnUi(context: Context) {
        val intent = Intent(context, VpnEngineActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        context.startActivity(intent)
    }

    override fun isConnected(): Boolean {
        return connectionState.value == VpnConnectionState.CONNECTED
    }

    override fun shouldBlockWebRtcNonProxiedUdp(): Boolean {
        return isConnected() && VpnEngineDependencyContainer.stateManager.settings.value.blockWebRtcLeaks
    }
}

object VpnEngineProvider {
    val api: VpnEngineApi by lazy { VpnEngineApiImpl() }
}
