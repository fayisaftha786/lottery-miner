package com.lottery.miner

/**
 * Low-battery guard for direct P2P mining.
 * Stop below 20%; resume only after reaching 25% to prevent rapid start/stop oscillation.
 */
internal object BatteryMiningSafetyPolicy {
    const val LOW_BATTERY_STOP_PERCENT = 20
    const val RESUME_PERCENT = 25

    fun shouldPause(batteryPercent: Int?, alreadyPaused: Boolean): Boolean {
        if (batteryPercent == null) return true
        require(batteryPercent in 0..100) { "battery percentage must be 0..100" }
        return if (alreadyPaused) {
            batteryPercent < RESUME_PERCENT
        } else {
            batteryPercent < LOW_BATTERY_STOP_PERCENT
        }
    }
}
