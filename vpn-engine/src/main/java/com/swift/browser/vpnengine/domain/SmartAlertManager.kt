package com.swift.browser.vpnengine.domain

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.swift.browser.vpnengine.VpnEngineDependencyContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class SmartAlertManager(private val context: Context) {
    private val alertScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private var healthJob: Job? = null
    private var stateJob: Job? = null
    private var wasPreviouslyConnected = false
    private var lastCriticalAlertMs = 0L

    init {
        createNotificationChannel()
    }

    fun startMonitoring() {
        if (healthJob?.isActive == true && stateJob?.isActive == true) return

        healthJob = alertScope.launch {
            VpnEngineDependencyContainer.stateManager.healthStats.collectLatest { health ->
                val now = System.currentTimeMillis()
                val settings = VpnEngineDependencyContainer.stateManager.settings.value
                val connState = VpnEngineDependencyContainer.stateManager.connectionState.value
                if (settings.notifications &&
                    connState == VpnConnectionState.CONNECTED &&
                    health.status == "Critical" &&
                    now - lastCriticalAlertMs > 60_000L
                ) {
                    lastCriticalAlertMs = now
                    sendAlert(
                        "Relay Unstable",
                        "Current VPN Gate relay is congested; switching to a faster backup."
                    )
                }
            }
        }

        stateJob = alertScope.launch {
            VpnEngineDependencyContainer.stateManager.connectionState.collectLatest { state ->
                val settings = VpnEngineDependencyContainer.stateManager.settings.value
                if (state == VpnConnectionState.CONNECTED) {
                    wasPreviouslyConnected = true
                } else if (state == VpnConnectionState.FAILED &&
                    wasPreviouslyConnected &&
                    settings.killSwitch &&
                    settings.notifications
                ) {
                    wasPreviouslyConnected = false
                    sendAlert(
                        "VPN Connection Interrupted",
                        "Kill Switch is active. Reconnect or disable Kill Switch in VPN Settings."
                    )
                } else if (state == VpnConnectionState.DISCONNECTED) {
                    wasPreviouslyConnected = false
                }
            }
        }
    }

    fun stopMonitoring() {
        healthJob?.cancel()
        stateJob?.cancel()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "VPN Smart Alerts",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Critical VPN tunnel interruption and failover alerts"
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    fun sendAlert(title: String, message: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                Log.d(TAG, "Skipping alert '$title': POST_NOTIFICATIONS not granted")
                return
            }
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)

        runCatching {
            notificationManager.notify((System.currentTimeMillis() % 10000).toInt(), builder.build())
        }
    }

    companion object {
        private const val TAG = "SmartAlertManager"
        private const val CHANNEL_ID = "smart_alerts"
    }
}
