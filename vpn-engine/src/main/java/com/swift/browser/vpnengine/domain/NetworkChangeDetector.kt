package com.swift.browser.vpnengine.domain

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.util.Log
import androidx.core.content.ContextCompat
import com.swift.browser.vpnengine.VpnEngineDependencyContainer
import com.swift.browser.vpnengine.service.SwiftVpnService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class NetworkChangeDetector(private val context: Context) {
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var isListening = false

    private val _currentTransport = MutableStateFlow("Checking")
    val currentTransport: StateFlow<String> = _currentTransport.asStateFlow()

    private val _isOnline = MutableStateFlow(true)
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val _isCellularOrMetered = MutableStateFlow(false)
    val isCellularOrMetered: StateFlow<Boolean> = _isCellularOrMetered.asStateFlow()

    private var lastTransport: String? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = connectivityManager.getNetworkCapabilities(network)
            handleNetworkUpdate(caps, event = "Available")
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            handleNetworkUpdate(networkCapabilities, event = "Changed")
        }

        override fun onLost(network: Network) {
            val activeCaps = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
            if (activeCaps == null) {
                _currentTransport.value = "Offline"
                _isOnline.value = false
                lastTransport = "Offline"
                Log.w(TAG, "Network Lost (Offline)")
                VpnEngineDependencyContainer.stateManager.addLog("Network connection lost", "WARN")
            } else {
                handleNetworkUpdate(activeCaps, event = "Switchover")
            }
        }
    }

    private fun handleNetworkUpdate(caps: NetworkCapabilities?, event: String) {
        val type = resolveTransportLabel(caps)
        val metered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false ||
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

        val prevTransport = lastTransport
        _currentTransport.value = type
        _isCellularOrMetered.value = metered
        _isOnline.value = hasInternet

        if (prevTransport == type && event == "Changed") return
        lastTransport = type

        val stateManager = VpnEngineDependencyContainer.stateManager
        stateManager.addLog("Network $event: $type (metered=$metered)", "INFO")

        val connState = stateManager.connectionState.value
        val settings = stateManager.settings.value

        if (connState == VpnConnectionState.CONNECTED && prevTransport != null && prevTransport != type) {
            // Active tunnel experienced Wi-Fi <-> Cellular handoff; ask service to re-verify/rebind.
            val intent = Intent(context, SwiftVpnService::class.java).apply {
                action = SwiftVpnService.ACTION_NETWORK_CHANGED
            }
            runCatching { context.startService(intent) }
                .onFailure { Log.w(TAG, "Unable to notify SwiftVpnService of network change: ${it.message}") }
            return
        }

        val shouldAutoConnect = (connState == VpnConnectionState.DISCONNECTED || connState == VpnConnectionState.READY) && (
            settings.autoConnect ||
                (type == "Wi-Fi" && settings.connectOnWifi) ||
                (type == "Mobile Data" && settings.connectOnMobile)
            )

        if (shouldAutoConnect && hasInternet && VpnService.prepare(context) == null) {
            val best = VpnEngineDependencyContainer.serverManager.getBestServerRecommendation() ?: return
            stateManager.addLog("Auto-Connect triggered on $type -> ${best.name}", "INFO")
            val intent = Intent(context, SwiftVpnService::class.java).apply {
                action = SwiftVpnService.ACTION_CONNECT
                putExtra(SwiftVpnService.EXTRA_SERVER_ID, best.id)
                putExtra(SwiftVpnService.EXTRA_PROTOCOL, best.protocol.name)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "Auto-connect foreground start skipped: ${it.message}") }
        }
    }

    fun refreshSnapshot() {
        val activeCaps = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
        _currentTransport.value = resolveTransportLabel(activeCaps)
        _isOnline.value = activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        _isCellularOrMetered.value =
            activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false ||
                activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
    }

    fun startListening() {
        if (isListening) return
        refreshSnapshot()
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            connectivityManager.registerNetworkCallback(request, networkCallback)
            isListening = true
            Log.d(TAG, "Started listening for network changes")
        }.onFailure {
            Log.e(TAG, "Failed to register NetworkCallback", it)
        }
    }

    fun stopListening() {
        if (!isListening) return
        runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
        isListening = false
        Log.d(TAG, "Stopped listening for network changes")
    }

    private fun resolveTransportLabel(caps: NetworkCapabilities?): String {
        if (caps == null) return "Offline"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile Data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Connected"
        }
    }

    companion object {
        private const val TAG = "NetworkChangeDetector"
    }
}
