package com.swift.browser.vpnengine.domain

import android.util.Log

data class AutoSwitchDecision(
    val shouldSwitch: Boolean,
    val reason: String? = null
)

class SmartAutoSwitchManager {
    private var consecutiveCriticalChecks = 0
    private var zeroRxAccumulatedMs = 0L

    fun reset() {
        consecutiveCriticalChecks = 0
        zeroRxAccumulatedMs = 0L
    }

    fun shouldSwitch(healthStats: VpnHealthStats): Boolean {
        return evaluate(healthStats = healthStats, rxDeltaBytes = -1L, elapsedMs = 0L).shouldSwitch
    }

    fun evaluate(
        healthStats: VpnHealthStats,
        rxDeltaBytes: Long,
        txDeltaBytes: Long = 0L,
        elapsedMs: Long = 1000L
    ): AutoSwitchDecision {
        // Detect stall when device sends outbound requests (TX > 0) but receives 0 RX bytes for >= 10s
        if (rxDeltaBytes == 0L && txDeltaBytes > 0L) {
            zeroRxAccumulatedMs += elapsedMs.coerceAtLeast(0L)
            if (zeroRxAccumulatedMs >= 10_000L) {
                Log.w("SmartAutoSwitch", "Tunnel RX stall detected for ${zeroRxAccumulatedMs}ms")
                reset()
                return AutoSwitchDecision(true, "STALL_TIMEOUT_10S")
            }
        } else if (rxDeltaBytes > 0L) {
            zeroRxAccumulatedMs = 0L
        }

        val degraded = healthStats.status == "Critical" ||
            healthStats.packetLoss > 5.0f ||
            healthStats.ping > 300

        if (degraded) {
            consecutiveCriticalChecks++
            if (consecutiveCriticalChecks >= 2) {
                Log.i("SmartAutoSwitch", "Sustained degradation (ping=${healthStats.ping}ms, loss=${healthStats.packetLoss}%)")
                reset()
                return AutoSwitchDecision(true, "DEGRADED_HEALTH")
            }
        } else {
            consecutiveCriticalChecks = 0
        }

        return AutoSwitchDecision(false, null)
    }
}
