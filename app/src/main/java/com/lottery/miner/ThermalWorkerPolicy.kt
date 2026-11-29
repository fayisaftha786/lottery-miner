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
        thermalHeadroom: Float
    ): ThermalWorkerDecision {
        require(configuredWorkers >= 1) { "configuredWorkers must be positive" }
        require(requestedWorkers in 0..configuredWorkers) {
            "requestedWorkers must be within the configured worker range"
        }
        val validHeadroom = thermalHeadroom.isFinite() && thermalHeadroom >= 0f && thermalHeadroom <= 1.5f
        val statusLabel = label(thermalStatus) +
            if (thermalStatus == UNKNOWN && validHeadroom) " · headroom %.2f".format(java.util.Locale.US, thermalHeadroom) else ""
        val maximumAllowed = when {
            thermalStatus >= SEVERE && thermalStatus != UNKNOWN -> 0
            thermalStatus == MODERATE -> maxOf(1, configuredWorkers / 2)
            thermalStatus == UNKNOWN && validHeadroom && thermalHeadroom >= 0.80f -> 0
            thermalStatus == UNKNOWN && validHeadroom && thermalHeadroom >= 0.65f -> maxOf(1, configuredWorkers / 2)
            thermalStatus == UNKNOWN && validHeadroom -> configuredWorkers
            thermalStatus == UNKNOWN -> 1
            else -> configuredWorkers
        }
        val effective = minOf(requestedWorkers, maximumAllowed)
        val reason = when {
            thermalStatus >= SEVERE && thermalStatus != UNKNOWN ->
                "Android thermal $statusLabel; mining paused for device protection"
            thermalStatus == MODERATE ->
                "Android thermal MODERATE; worker cap $maximumAllowed/$configuredWorkers"
            thermalStatus == UNKNOWN && !validHeadroom ->
                "Thermal status/headroom unavailable; safe worker cap 1/$configuredWorkers"
            thermalStatus == UNKNOWN && maximumAllowed == 0 ->
                "Thermal headroom high; mining paused for device protection"
            thermalStatus == UNKNOWN && maximumAllowed < configuredWorkers ->
                "Thermal headroom elevated; worker cap $maximumAllowed/$configuredWorkers"
            else -> ""
        }
        return ThermalWorkerDecision(effective, maximumAllowed, statusLabel, reason)
    }
}
