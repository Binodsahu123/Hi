package com.swift.browser.vpnengine.domain

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.swift.browser.vpnengine.VpnEngineDependencyContainer
import java.util.concurrent.TimeUnit

class VpnRefreshWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        VpnEngineDependencyContainer.initSubsystems(applicationContext)
        val prefs = VpnEngineDependencyContainer.preferencesStore?.snapshot()
        val settings = prefs?.settings ?: VpnEngineDependencyContainer.stateManager.settings.value

        if (settings.autoRefreshInterval <= 0L) {
            return Result.success()
        }

        val detector = VpnEngineDependencyContainer.networkChangeDetector
        detector?.refreshSnapshot()
        val isOnline = detector?.isOnline?.value ?: true
        val isCellularOrMetered = detector?.isCellularOrMetered?.value ?: false

        VpnEngineDependencyContainer.serverManager.refreshServers(
            hasInternet = isOnline,
            force = false,
            isCellularOrMetered = isCellularOrMetered,
            refreshOnWifiOnly = settings.refreshOnWifiOnly,
            connectionMode = settings.connectionMode,
            preferTcp443 = settings.preferTcp443
        )
        if (isOnline && VpnEngineDependencyContainer.serverManager.servers.value.isNotEmpty()) {
            VpnEngineDependencyContainer.serverManager.probeAllServersProgressively(batchSize = 25)
        }
        return Result.success()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "swift_vpn_gate_auto_refresh"

        fun schedule(context: Context, settings: VpnSettings) {
            val wm = runCatching { WorkManager.getInstance(context.applicationContext) }.getOrNull() ?: return
            if (settings.autoRefreshInterval <= 0L || !settings.backgroundRefresh) {
                wm.cancelUniqueWork(UNIQUE_WORK_NAME)
                return
            }

            // WorkManager minimum periodic interval is 15 minutes
            val intervalMinutes = (settings.autoRefreshInterval / 60_000L).coerceAtLeast(15L)
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(
                    if (settings.refreshOnWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
                )
                .build()

            val request = PeriodicWorkRequestBuilder<VpnRefreshWorker>(
                intervalMinutes,
                TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .build()

            wm.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }
    }
}
