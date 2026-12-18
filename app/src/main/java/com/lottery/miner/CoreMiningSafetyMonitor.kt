package com.lottery.miner

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock

/** Re-checks device protection limits during Core-mode native hashing. */
internal class CoreMiningSafetyMonitor(
    context: Context,
    private val configuredWorkers: Int,
    private val maximumTemperatureC: Double,
    private val maximumBatteryPercent: Int
) {
    companion object { private const val THERMAL_THRESHOLDS_CACHE_MS = 60_000L }
    data class WorkerSelection(val workers: Int, val reason: String)

    private val appContext = context.applicationContext
    private val headroomSampler = ThermalHeadroomSampler()
    private var cachedThermalThresholds: Map<Int, Float>? = null
    private var cachedThermalThresholdsAtMs = Long.MIN_VALUE
    private var lowBatteryPaused = false
    private var maximumBatteryPaused = false
    private var temperaturePaused = false

    init {
        val physicalWorkerLimit = minOf(8, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
        require(configuredWorkers in 1..physicalWorkerLimit) {
            "configured workers exceed the phone's available CPU worker count ($physicalWorkerLimit)"
        }
        require(maximumTemperatureC in 30.0..65.0)
        require(maximumBatteryPercent in 50..100)
    }

    @Synchronized
    fun selectWorkers(): WorkerSelection {
        val battery = batteryPercent()
            ?: return WorkerSelection(0, "Battery telemetry unavailable; Core mining paused")
        lowBatteryPaused = BatteryMiningSafetyPolicy.shouldPause(battery, lowBatteryPaused)
        if (lowBatteryPaused) {
            return WorkerSelection(0, "Battery below 20%; wait until 25% before restarting")
        }
        updateMaximumBatteryPause(battery)
        if (maximumBatteryPaused) {
            return WorkerSelection(0, "Configured upper battery pause limit reached")
        }
        val temperature = batteryTemperatureC()
        if (temperature != null) {
            updateTemperaturePause(temperature)
            if (temperaturePaused) {
                return WorkerSelection(0, "Battery temperature exceeded the configured safety limit")
            }
        }
        val decision = thermalDecision()
        return WorkerSelection(
            decision.workerCount,
            decision.reason.ifBlank { "Device safety policy permits ${decision.workerCount} worker(s)" }
        )
    }

    /** Non-null means the active scan must be cancelled immediately and left paused. */
    @Synchronized
    fun pauseReason(activeWorkers: Int): String? {
        val battery = batteryPercent()
            ?: return "Battery telemetry unavailable; mining paused for safety"
        lowBatteryPaused = BatteryMiningSafetyPolicy.shouldPause(battery, lowBatteryPaused)
        if (lowBatteryPaused) return "Battery below 20%; wait until 25% before restarting"

        updateMaximumBatteryPause(battery)
        if (maximumBatteryPaused) return "Configured upper battery pause limit reached"

        val temperature = batteryTemperatureC()
        if (temperature != null) {
            updateTemperaturePause(temperature)
            if (temperaturePaused) {
                return "Battery temperature exceeded the configured safety limit"
            }
        }

        val decision = thermalDecision()
        return when {
            decision.workerCount == 0 -> decision.reason.ifBlank { "Android thermal protection paused mining" }
            decision.workerCount < activeWorkers ->
                decision.reason.ifBlank { "Thermal policy reduced the permitted worker count" }
            else -> null
        }
    }

    private fun batteryPercent(): Int? {
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return null
        return (level * 100 / scale).coerceIn(0, 100)
    }

    private fun batteryTemperatureC(): Double? {
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val raw = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
        return if (raw > 0) raw / 10.0 else null
    }

    private fun updateMaximumBatteryPause(battery: Int) {
        if (maximumBatteryPercent < 100) {
            if (!maximumBatteryPaused && battery >= maximumBatteryPercent) maximumBatteryPaused = true
            else if (maximumBatteryPaused && battery < maximumBatteryPercent - 2) maximumBatteryPaused = false
        }
    }

    private fun updateTemperaturePause(temperature: Double) {
        if (temperature >= maximumTemperatureC) temperaturePaused = true
        else if (temperature <= maximumTemperatureC - 4.0) temperaturePaused = false
    }

    private fun thermalDecision(): ThermalWorkerDecision {
        val status = currentThermalStatus()
        val headroom = thermalHeadroom()
        return CoreMiningThermalPolicy.evaluate(
            configuredWorkers = configuredWorkers,
            thermalStatus = status,
            thermalHeadroom = headroom,
            thermalThresholds = thermalHeadroomThresholds()
        )
    }

    /**
     * Android 15+ OEM thresholds are important even while categorical status is LIGHT.
     * Cache them for 60 seconds; keep the last valid map if a transient platform call fails.
     */
    private fun thermalHeadroomThresholds(): Map<Int, Float> {
        if (Build.VERSION.SDK_INT < 35) return emptyMap()
        val now = SystemClock.elapsedRealtime()
        val cached = cachedThermalThresholds
        if (cached != null && now - cachedThermalThresholdsAtMs < THERMAL_THRESHOLDS_CACHE_MS) {
            return cached
        }
        val refreshed = runCatching {
            val manager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            manager.getThermalHeadroomThresholds().toMap()
        }.getOrNull()
        // Also rate-limit failed refreshes; a transient platform exception must not
        // turn every 250 ms scan callback into another OEM API call.
        cachedThermalThresholdsAtMs = now
        if (refreshed != null) {
            cachedThermalThresholds = refreshed
            return refreshed
        }
        return cached ?: emptyMap()
    }

    private fun currentThermalStatus(): Int {
        if (Build.VERSION.SDK_INT < 29) return ThermalWorkerPolicy.UNKNOWN
        return try {
            (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
        } catch (_: Exception) {
            ThermalWorkerPolicy.UNKNOWN
        }
    }

    private fun thermalHeadroom(): Float {
        if (Build.VERSION.SDK_INT < 30) return Float.NaN
        val manager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        return headroomSampler.sample(SystemClock.elapsedRealtime()) {
            manager.getThermalHeadroom(10)
        }
    }
}

/** Pure Core-mode adapter so OEM thermal policy remains unit-testable. */
internal object CoreMiningThermalPolicy {
    fun evaluate(
        configuredWorkers: Int,
        thermalStatus: Int,
        thermalHeadroom: Float,
        thermalThresholds: Map<Int, Float>
    ): ThermalWorkerDecision = ThermalWorkerPolicy.evaluate(
        configuredWorkers = configuredWorkers,
        requestedWorkers = configuredWorkers,
        thermalStatus = thermalStatus,
        thermalHeadroom = thermalHeadroom,
        thermalThresholds = thermalThresholds
    )
}
