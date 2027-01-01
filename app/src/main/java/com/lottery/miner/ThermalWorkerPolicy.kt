package com.lottery.miner

/** Conservative worker limits using Android thermal status and optional thermal headroom. */
internal data class ThermalWorkerDecision(
    val workerCount: Int,
    val maximumAllowedWorkers: Int,
    val statusLabel: String,
    val reason: String
)

internal object ThermalWorkerPolicy {
    const val UNKNOWN = -1
    private const val NONE = 0
    private const val LIGHT = 1
    private const val MODERATE = 2
    private const val SEVERE = 3
    private const val CRITICAL = 4
    private const val EMERGENCY = 5
    private const val SHUTDOWN = 6

    fun label(status: Int?): String = when (status) {
        null -> "NOT AVAILABLE"
        UNKNOWN -> "UNKNOWN"
        NONE -> "NONE"
        LIGHT -> "LIGHT"
        MODERATE -> "MODERATE"
        SEVERE -> "SEVERE"
        CRITICAL -> "CRITICAL"
        EMERGENCY -> "EMERGENCY"
        SHUTDOWN -> "SHUTDOWN"
        else -> "UNKNOWN ($status)"
    }

    fun evaluate(configuredWorkers: Int, requestedWorkers: Int, thermalStatus: Int): ThermalWorkerDecision =
        evaluate(configuredWorkers, requestedWorkers, thermalStatus, Float.NaN)

    /**
     * Android thermal headroom is a normalized forecast: lower is cooler.
     * When status is UNKNOWN, use a valid headroom sample; otherwise fail safe to one lane.
     */
    fun evaluate(
        configuredWorkers: Int,
        requestedWorkers: Int,
        thermalStatus: Int,
        thermalHeadroom: Float,
        thermalThresholds: Map<Int, Float> = emptyMap(),
        activeCoolingMode: Boolean = false
    ): ThermalWorkerDecision {
        require(configuredWorkers >= 1) { "configuredWorkers must be positive" }
        require(requestedWorkers in 0..configuredWorkers) {
            "requestedWorkers must be within the configured worker range"
        }
        val validHeadroom = thermalHeadroom.isFinite() && thermalHeadroom >= 0f
        // API 35+ can expose OEM-calibrated thresholds. Ignore malformed values and
        // retain conservative defaults on devices that do not publish a threshold.
        val validThresholds = thermalThresholds.filter { (status, threshold) ->
            status in 1..6 && threshold.isFinite() && threshold >= 0f
        }
        // Android 15+ can publish OEM-specific thresholds for LIGHT as well as
        // MODERATE/SEVERE. A LIGHT forecast is not a hard pause, but it should
        // reduce CPU load before the categorical status advances.
        val lightThreshold = if (activeCoolingMode) null else validThresholds[LIGHT]
        val moderateThreshold = validThresholds[MODERATE] ?: 0.90f
        // Android documents 1.0 as the severe-throttling headroom threshold.
        // Use an OEM value when available; never invent an earlier hard-stop threshold.
        val severeThreshold = validThresholds[SEVERE] ?: 1.0f
        val lightWorkerCap = maxOf(1, (configuredWorkers * 3 + 3) / 4)
        val statusLabel = label(thermalStatus) +
            if (validHeadroom) " · headroom %.2f".format(java.util.Locale.US, thermalHeadroom) else ""
        // Headroom also overrides stale NONE/LIGHT categorical statuses: some OEMs
        // publish thermal forecast thresholds before advancing the status enum.
        val maximumAllowed = when {
            thermalStatus >= SEVERE && thermalStatus != UNKNOWN -> 0
            validHeadroom && thermalHeadroom >= severeThreshold -> 0
            thermalStatus == MODERATE -> maxOf(1, configuredWorkers / 2)
            validHeadroom && thermalHeadroom >= moderateThreshold -> maxOf(1, configuredWorkers / 2)
            validHeadroom && lightThreshold != null && thermalHeadroom >= lightThreshold -> lightWorkerCap
            thermalStatus == UNKNOWN && !validHeadroom -> 1
            else -> configuredWorkers
        }
        val effective = minOf(requestedWorkers, maximumAllowed)
        val reason = when {
            thermalStatus >= SEVERE && thermalStatus != UNKNOWN ->
                "Android thermal $statusLabel; mining paused for device protection"
            validHeadroom && thermalHeadroom >= severeThreshold ->
                "Thermal headroom high ($statusLabel); mining paused for device protection"
            thermalStatus == MODERATE ->
                "Android thermal MODERATE; worker cap $maximumAllowed/$configuredWorkers"
            thermalStatus == UNKNOWN && !validHeadroom ->
                "Thermal status/headroom unavailable; safe worker cap 1/$configuredWorkers"
            validHeadroom && thermalHeadroom >= moderateThreshold ->
                "Thermal headroom elevated ($statusLabel); worker cap $maximumAllowed/$configuredWorkers"
            validHeadroom && lightThreshold != null && thermalHeadroom >= lightThreshold ->
                "OEM LIGHT thermal headroom threshold reached ($statusLabel); worker cap $maximumAllowed/$configuredWorkers"
            else -> ""
        }
        return ThermalWorkerDecision(effective, maximumAllowed, statusLabel, reason)
    }
}


/**
 * Rate-limits PowerManager.getThermalHeadroom calls. Android devices may return
 * NaN when this slow-moving thermal sensor is polled more often than once per
 * 10 seconds. A NaN sample is cached for the same interval before retrying.
 */
internal class ThermalHeadroomSampler(
    private val minimumIntervalMs: Long = 10_000L
) {
    private var lastSampleAtMs = Long.MIN_VALUE
    private var cachedHeadroom = Float.NaN

    init {
        require(minimumIntervalMs > 0L) { "minimum sample interval must be positive" }
    }

    @Synchronized
    fun sample(nowElapsedRealtimeMs: Long, readHeadroom: () -> Float): Float {
        require(nowElapsedRealtimeMs >= 0L) { "elapsed realtime must be non-negative" }
        if (lastSampleAtMs == Long.MIN_VALUE ||
            nowElapsedRealtimeMs - lastSampleAtMs >= minimumIntervalMs
        ) {
            cachedHeadroom = try {
                readHeadroom()
            } catch (_: Exception) {
                Float.NaN
            }
            lastSampleAtMs = nowElapsedRealtimeMs
        }
        return cachedHeadroom
    }
}


/**
 * Stateful thermal governor for live mining.
 *
 * Safety reductions are immediate. Raising the worker cap is deliberately slower:
 * Android thermal status can briefly oscillate between MODERATE and LIGHT while
 * the headroom forecast remains almost unchanged. A stable cool period prevents
 * repeatedly restarting a candidate at a higher CPU count.
 */
internal class ThermalWorkerGovernor(
    private val recoveryDelayMs: Long = 30_000L,
    private val headroomRecoveryMargin: Float = 0.02f
) {
    private var previousMaximumAllowedWorkers: Int? = null
    private var coolSinceElapsedMs: Long? = null

    init {
        require(recoveryDelayMs >= 0L) { "recoveryDelayMs cannot be negative" }
        require(headroomRecoveryMargin.isFinite() && headroomRecoveryMargin in 0f..0.25f) {
            "headroomRecoveryMargin must be between 0 and 0.25"
        }
    }

    @Synchronized
    fun evaluate(
        configuredWorkers: Int,
        requestedWorkers: Int,
        thermalStatus: Int,
        thermalHeadroom: Float,
        nowElapsedRealtimeMs: Long,
        thermalThresholds: Map<Int, Float> = emptyMap(),
        activeCoolingMode: Boolean = false
    ): ThermalWorkerDecision {
        require(nowElapsedRealtimeMs >= 0L) { "elapsed realtime must be non-negative" }
        val fresh = ThermalWorkerPolicy.evaluate(
            configuredWorkers, requestedWorkers, thermalStatus, thermalHeadroom, thermalThresholds,
            activeCoolingMode
        )
        val previousCap = previousMaximumAllowedWorkers
        if (previousCap == null) {
            previousMaximumAllowedWorkers = fresh.maximumAllowedWorkers
            return fresh
        }

        val validHeadroom = thermalHeadroom.isFinite() && thermalHeadroom >= 0f
        val validThresholds = thermalThresholds.filter { (status, threshold) ->
            status in 1..6 && threshold.isFinite() && threshold >= 0f
        }
        // Recovery must cross the lowest advertised warm-state threshold, not
        // merely fall below MODERATE while remaining inside an OEM LIGHT forecast.
        val recoveryThreshold = if (activeCoolingMode) {
            validThresholds[2] ?: 0.90f
        } else {
            validThresholds[1] ?: validThresholds[2] ?: 0.90f
        }
        val knownCoolStatus = thermalStatus == 0 || thermalStatus == 1
        val unknownStatusWithHeadroom = thermalStatus == ThermalWorkerPolicy.UNKNOWN && validHeadroom
        val coolEnoughToRecover =
            (knownCoolStatus || unknownStatusWithHeadroom) &&
                (!validHeadroom || thermalHeadroom < recoveryThreshold - headroomRecoveryMargin)

        // Any tighter limit is applied immediately. Never wait for the recovery timer
        // when Android reports a warmer state, low battery, or a severe thermal event.
        if (fresh.maximumAllowedWorkers <= previousCap) {
            previousMaximumAllowedWorkers = fresh.maximumAllowedWorkers
            if (!coolEnoughToRecover || fresh.maximumAllowedWorkers < previousCap) {
                coolSinceElapsedMs = null
            }
            return fresh
        }

        if (!coolEnoughToRecover) {
            coolSinceElapsedMs = null
            return holdPreviousCap(
                fresh, configuredWorkers, requestedWorkers, previousCap,
                remainingMs = null
            )
        }

        val coolSince = coolSinceElapsedMs ?: nowElapsedRealtimeMs.also {
            coolSinceElapsedMs = it
        }
        val elapsedCoolMs = (nowElapsedRealtimeMs - coolSince).coerceAtLeast(0L)
        if (elapsedCoolMs < recoveryDelayMs) {
            return holdPreviousCap(
                fresh, configuredWorkers, requestedWorkers, previousCap,
                recoveryDelayMs - elapsedCoolMs
            )
        }

        previousMaximumAllowedWorkers = fresh.maximumAllowedWorkers
        coolSinceElapsedMs = null
        return fresh
    }

    private fun holdPreviousCap(
        fresh: ThermalWorkerDecision,
        configuredWorkers: Int,
        requestedWorkers: Int,
        previousCap: Int,
        remainingMs: Long?
    ): ThermalWorkerDecision {
        // The fresh policy may permit a higher ceiling than the governor currently
        // applies. Keep those values explicit in diagnostics.
        val policyReason = fresh.reason.replace(
            "worker cap ${fresh.maximumAllowedWorkers}/$configuredWorkers",
            "underlying thermal policy ceiling ${fresh.maximumAllowedWorkers}/$configuredWorkers"
        )
        val recoveryStatus = if (remainingMs == null) {
            "WAITING_FOR_COOLING: recovery threshold not met; stable-cooling timer has not started"
        } else {
            "RECOVERY_TIMER_RUNNING: ${((remainingMs + 999L) / 1_000L)}s remaining in stable-cooling hold"
        }
        val holdReason = "Thermal recovery hold: effective worker cap $previousCap/$configuredWorkers; " +
            "underlying thermal policy ceiling ${fresh.maximumAllowedWorkers}/$configuredWorkers retained; " +
            recoveryStatus
        val reason = listOf(policyReason, holdReason).filter { it.isNotBlank() }.joinToString("; ")
        return fresh.copy(
            workerCount = minOf(requestedWorkers, previousCap),
            maximumAllowedWorkers = previousCap,
            reason = reason
        )
    }
}
