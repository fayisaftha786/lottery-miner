package com.lottery.miner

import java.math.BigInteger

/**
 * Forecast derived only from the locally validated Mainnet header chain.
 * It is advisory: Bitcoin consensus target changes only when a retarget block
 * is actually validated and its nBits becomes part of the selected chain.
 */
internal data class MiningAiDifficultyForecast(
    val currentDifficulty: Double,
    val blocksIntoPeriod: Int,
    val blocksUntilAdjustment: Int,
    val elapsedSeconds: Long,
    val projectedPeriodSeconds: Double?,
    val projectedNextDifficulty: Double?,
    val projectedChangePercent: Double?
)

internal data class MiningAiInput(
    val candidateId: String,
    val elapsedRealtimeMillis: Long,
    val safetyWorkerLimit: Int,
    val currentWorkerCount: Int,
    val hashrateHps: Double,
    /** Monotonic candidate-local counters from the active SHA256d scanner. */
    val candidateHashes: Long,
    val candidateElapsedSeconds: Double,
    val connectedPeers: Int,
    val blockServingPeers: Int,
    val independentQuorumVerified: Boolean,
    val target: BigInteger?,
    val difficultyForecast: MiningAiDifficultyForecast?,
    /** The selected, consensus-validated parent tip and the candidate built on it. */
    val selectedTipHeight: Long? = null,
    val selectedTipHash: String = "",
    val candidateHeight: Long? = null,
    val candidateParentHash: String = "",
    val candidateParentMatchesSelectedTip: Boolean? = null,
    val candidateExtraNonce: Long? = null,
    /** Direct P2P currently builds a coinbase-only template and therefore has no fee data. */
    val templateTransactionCount: Int? = null,
    val templateFeesSats: Long = 0L,
    val coinbaseRewardSats: Long? = null,
    val bestHashDifficulty: Double? = null,
    val candidateCoveragePercent: Double? = null,
    val batteryPercent: Int? = null,
    val batteryTemperatureC: Double? = null,
    val thermalStatus: String = "UNKNOWN"
)

internal data class MiningAiDecision(
    /** Worker count for the current or next candidate, not a live mid-scan resize. */
    val workerCount: Int,
    val state: String,
    val action: String,
    val reason: String,
    val difficultyForecastLabel: String,
    val difficultyChangePercent: Double?,
    val expectedBlockSeconds: Double?,
    val chance24hPercent: Double?,
    val targetDifficulty: Double?,
    /** Difficulty-derived estimate, not a direct measurement of global ASIC hashrate. */
    val estimatedNetworkHashrateHps: Double?,
    val estimatedDeviceSharePercent: Double?,
    val expectedBlocksPerDay: Double?,
    val candidateCoveragePercent: Double?,
    val candidateBestHashDifficulty: Double?,
    val measuredBestWorkerCount: Int?,
    val measuredBestHashrateHps: Double?,
    val measurementSampleCount: Int,
    val measurementPhase: String,
    val pendingWorkerCount: Int?,
    val coinbaseRewardSats: Long?,
    val feeOpportunityStatus: String,
    val candidateChainStatus: String,
    val opportunitySummary: String,
    /** Exact candidate-local values captured when this decision was evaluated. */
    val sampledCandidateId: String,
    val sampledCandidateHashes: Long,
    val sampledCandidateElapsedSeconds: Double,
    val sampledAtElapsedRealtimeMillis: Long,
    val sampledHashrateHps: Double,
    /** Names the basis of estimatedNetworkHashrateHps so it is never read as a measurement. */
    val networkHashrateBasis: String = ""
)

/**
 * On-device adaptive Mining AI Agent.
 *
 * This is a deterministic, inspectable policy engine, not a remote LLM. It
 * collects measured SHA256d samples per candidate/worker configuration. A new
 * worker count is tested only after a new candidate actually starts with it.
 * The agent cannot override quorum, Bitcoin consensus, or hard device safety.
 */
internal class MiningAiAgent(
    private val baselineWindowMillis: Long = DEFAULT_BASELINE_WINDOW_MILLIS,
    private val trialWindowMillis: Long = DEFAULT_TRIAL_WINDOW_MILLIS,
    private val cooldownMillis: Long = DEFAULT_COOLDOWN_MILLIS,
    private val minimumImprovementFraction: Double = DEFAULT_MINIMUM_IMPROVEMENT,
    private val minimumBaselineSamples: Int = DEFAULT_MINIMUM_BASELINE_SAMPLES,
    private val minimumTrialSamples: Int = DEFAULT_MINIMUM_TRIAL_SAMPLES
) {
    private enum class Phase {
        BASELINE,
        WAITING_FOR_TRIAL_CANDIDATE,
        TRIAL,
        WAITING_FOR_BASELINE_CANDIDATE
    }

    private var phase = Phase.BASELINE
    private var pendingWorkerCount: Int? = null
    private var bestWorkerCount: Int? = null
    private var bestBaselineHashrate = 0.0
    private var lastSafetyLimit: Int? = null

    private var observedCandidateId: String? = null
    private var observedWorkerCount = 0
    private var windowStartedAtMillis = 0L
    private var sampleRateSum = 0.0
    private var sampleCount = 0
    private var lastCandidateHashes = 0L
    private var lastCandidateElapsedSeconds = 0.0
    private var cooldownUntilMillis = 0L

    @Volatile
    var statusMessage: String = "Waiting for a verified Mainnet candidate"
        private set

    init {
        require(baselineWindowMillis > 0L)
        require(trialWindowMillis > 0L)
        require(cooldownMillis >= 0L)
        require(minimumImprovementFraction.isFinite() && minimumImprovementFraction in 0.0..1.0)
        require(minimumBaselineSamples >= 1)
        require(minimumTrialSamples >= 1)
    }

    @Synchronized
    fun evaluate(input: MiningAiInput): MiningAiDecision {
        require(input.candidateId.isNotBlank())
        require(input.elapsedRealtimeMillis >= 0L)
        require(input.safetyWorkerLimit in 0..8)
        require(input.currentWorkerCount in 0..8)
        require(input.hashrateHps.isFinite() && input.hashrateHps >= 0.0)
        require(input.candidateHashes in 0L..NonceLanes.NONCE_SPACE) {
            "candidate hash counter is outside the uint32 nonce domain"
        }
        require(input.candidateElapsedSeconds.isFinite() && input.candidateElapsedSeconds >= 0.0)
        require(input.connectedPeers >= 0 && input.blockServingPeers >= 0)
        require(input.templateFeesSats >= 0L)
        require(input.templateTransactionCount == null || input.templateTransactionCount >= 1)
        require(input.coinbaseRewardSats == null || input.coinbaseRewardSats >= 0L)
        require(input.bestHashDifficulty == null ||
            (input.bestHashDifficulty.isFinite() && input.bestHashDifficulty >= 0.0))
        require(input.candidateCoveragePercent == null ||
            (input.candidateCoveragePercent.isFinite() && input.candidateCoveragePercent in 0.0..100.0))
        require(input.batteryPercent == null || input.batteryPercent in 0..100)
        require(input.batteryTemperatureC == null ||
            (input.batteryTemperatureC.isFinite() && input.batteryTemperatureC >= 0.0))

        val quorumReady = input.independentQuorumVerified &&
            input.connectedPeers >= MIN_INDEPENDENT_PEERS &&
            input.blockServingPeers >= MIN_BLOCK_SERVING_PEERS
        if (!quorumReady) {
            clearObservation()
            statusMessage = "Waiting for independent peer quorum and a block-serving peer"
            return decision(
                input, 0, "WAITING_FOR_QUORUM",
                "Pause nonce search and wait for independent peer quorum",
                statusMessage
            )
        }

        if (input.candidateParentMatchesSelectedTip == false) {
            clearObservation()
            statusMessage = "Candidate parent no longer matches the selected validated Mainnet tip"
            return decision(
                input, 0, "STALE_CANDIDATE",
                "Discard stale candidate and rebuild from the selected chain tip",
                statusMessage
            )
        }

        if (input.safetyWorkerLimit == 0) {
            clearObservation()
            statusMessage = "Battery or Android thermal policy requires a safety pause"
            return decision(
                input, 0, "SAFETY_PAUSED",
                "Pause CPU work; preserve device safety",
                statusMessage
            )
        }

        val safetyLimit = input.safetyWorkerLimit
        val previousLimit = lastSafetyLimit
        lastSafetyLimit = safetyLimit
        if (bestWorkerCount != null && bestWorkerCount!! > safetyLimit) {
            bestWorkerCount = safetyLimit
            bestBaselineHashrate = 0.0
            pendingWorkerCount = null
            phase = Phase.BASELINE
            clearObservation()
        }
        if (pendingWorkerCount != null && pendingWorkerCount!! > safetyLimit) {
            pendingWorkerCount = safetyLimit
            phase = Phase.WAITING_FOR_BASELINE_CANDIDATE
            clearObservation()
        }
        if (previousLimit != null && safetyLimit > previousLimit) {
            cooldownUntilMillis = minOf(cooldownUntilMillis, input.elapsedRealtimeMillis)
        }

        // Recovery from a pause starts with the best known safe configuration,
        // or one conservative worker before a real baseline exists.
        if (input.currentWorkerCount == 0) {
            val startWorkers = (pendingWorkerCount ?: bestWorkerCount ?: 1)
                .coerceIn(1, safetyLimit)
            val startingTrial = phase == Phase.WAITING_FOR_TRIAL_CANDIDATE &&
                pendingWorkerCount == startWorkers &&
                (bestWorkerCount == null || startWorkers > bestWorkerCount!!)
            when {
                startingTrial -> phase = Phase.TRIAL
                phase == Phase.WAITING_FOR_BASELINE_CANDIDATE ||
                    phase == Phase.WAITING_FOR_TRIAL_CANDIDATE ||
                    phase == Phase.TRIAL -> phase = Phase.BASELINE
            }
            pendingWorkerCount = null
            beginCandidateWindow(input.candidateId, startWorkers, input.elapsedRealtimeMillis)
            statusMessage = if (phase == Phase.TRIAL) {
                "Started a real $startWorkers-worker trial on a new candidate"
            } else {
                "Started a conservative $startWorkers-worker measurement window"
            }
            return decision(
                input, startWorkers,
                if (phase == Phase.TRIAL) "STARTING_WORKER_TRIAL" else "STARTING_BASELINE",
                statusMessage,
                statusMessage
            )
        }

        val currentWorkers = input.currentWorkerCount.coerceAtMost(safetyLimit)
        if (input.currentWorkerCount > safetyLimit) {
            bestWorkerCount = minOf(bestWorkerCount ?: safetyLimit, safetyLimit)
            bestBaselineHashrate = 0.0
            pendingWorkerCount = null
            phase = Phase.BASELINE
            beginCandidateWindow(input.candidateId, currentWorkers, input.elapsedRealtimeMillis)
            statusMessage = "Safety cap applied immediately: $currentWorkers workers"
            return decision(input, currentWorkers, "SAFETY_LIMIT_APPLIED", statusMessage, statusMessage)
        }

        if (observedCandidateId != input.candidateId ||
            observedWorkerCount != currentWorkers
        ) {
            when (phase) {
                Phase.WAITING_FOR_TRIAL_CANDIDATE -> {
                    val expected = pendingWorkerCount
                    if (expected == currentWorkers &&
                        (bestWorkerCount == null || currentWorkers > bestWorkerCount!!)
                    ) {
                        phase = Phase.TRIAL
                        pendingWorkerCount = null
                    } else {
                        phase = Phase.BASELINE
                        pendingWorkerCount = null
                    }
                }
                Phase.WAITING_FOR_BASELINE_CANDIDATE -> {
                    phase = Phase.BASELINE
                    pendingWorkerCount = null
                }
                Phase.BASELINE, Phase.TRIAL -> Unit
            }
            val canContinueMeasurement = observedCandidateId != null &&
                observedWorkerCount == currentWorkers &&
                (phase == Phase.BASELINE || phase == Phase.TRIAL)
            if (canContinueMeasurement) {
                // Keep valid samples across consecutive candidates with the same
                // worker count. A quorum/safety pause clears observation separately.
                observedCandidateId = input.candidateId
                lastCandidateHashes = 0L
                lastCandidateElapsedSeconds = 0.0
            } else {
                beginCandidateWindow(input.candidateId, currentWorkers, input.elapsedRealtimeMillis)
            }
            statusMessage = when (phase) {
                Phase.TRIAL -> "Measuring $currentWorkers workers on a new candidate using real hashes"
                else -> "Measuring $currentWorkers workers on a new candidate"
            }
            return decision(
                input, currentWorkers,
                if (phase == Phase.TRIAL) "MEASURING_WORKER_TRIAL" else "MEASURING_BASELINE",
                statusMessage,
                statusMessage
            )
        }

        if (phase == Phase.WAITING_FOR_TRIAL_CANDIDATE) {
            val next = (pendingWorkerCount ?: currentWorkers).coerceAtMost(safetyLimit)
            statusMessage = "Next candidate will test $next workers; current nonce scan is preserved"
            return decision(input, next, "TRIAL_QUEUED", statusMessage, statusMessage)
        }

        if (phase == Phase.WAITING_FOR_BASELINE_CANDIDATE) {
            val next = (pendingWorkerCount ?: bestWorkerCount ?: currentWorkers)
                .coerceIn(1, safetyLimit)
            statusMessage = "Next candidate will return to the best measured setting: $next workers"
            return decision(input, next, "ROLLBACK_QUEUED", statusMessage, statusMessage)
        }

        val intervalRate = candidateIntervalHashrate(input)
        if (intervalRate > 0.0 && intervalRate.isFinite()) {
            sampleRateSum += intervalRate
            sampleCount++
        }
        val elapsed = (input.elapsedRealtimeMillis - windowStartedAtMillis).coerceAtLeast(0L)
        val requiredDuration = if (phase == Phase.TRIAL) trialWindowMillis else baselineWindowMillis
        val requiredSamples = if (phase == Phase.TRIAL) minimumTrialSamples else minimumBaselineSamples
        if (elapsed < requiredDuration || sampleCount < requiredSamples) {
            statusMessage = if (phase == Phase.TRIAL) {
                "Measuring real $currentWorkers-worker trial: $sampleCount samples"
            } else {
                "Gathering real $currentWorkers-worker baseline: $sampleCount samples"
            }
            return decision(
                input, currentWorkers,
                if (phase == Phase.TRIAL) "MEASURING_WORKER_TRIAL" else "MEASURING_BASELINE",
                statusMessage,
                statusMessage
            )
        }

        val averageRate = sampleRateSum / sampleCount
        if (!averageRate.isFinite() || averageRate <= 0.0) {
            resetWindow(input.elapsedRealtimeMillis)
            statusMessage = "No valid non-zero SHA256d rate samples; retaining $currentWorkers workers"
            return decision(input, currentWorkers, "WAITING_FOR_HASHRATE", statusMessage, statusMessage)
        }

        if (phase == Phase.TRIAL) {
            val baseline = bestBaselineHashrate
            val requiredRate = baseline * (1.0 + minimumImprovementFraction)
            if (baseline > 0.0 && averageRate >= requiredRate) {
                bestWorkerCount = currentWorkers
                bestBaselineHashrate = averageRate
                phase = Phase.BASELINE
                pendingWorkerCount = null
                cooldownUntilMillis = input.elapsedRealtimeMillis + cooldownMillis
                resetWindow(input.elapsedRealtimeMillis)
                statusMessage = "Accepted $currentWorkers workers: measured average improved by at least ${(minimumImprovementFraction * 100.0).toInt()}%"
                return decision(input, currentWorkers, "WORKER_TRIAL_ACCEPTED", statusMessage, statusMessage)
            }

            val retained = (bestWorkerCount ?: 1).coerceIn(1, safetyLimit)
            pendingWorkerCount = retained
            phase = Phase.WAITING_FOR_BASELINE_CANDIDATE
            statusMessage = "Trial did not beat the measured baseline; next candidate returns to $retained workers"
            return decision(input, retained, "WORKER_TRIAL_REJECTED", statusMessage, statusMessage)
        }

        // The first full measurement establishes a real baseline. Subsequent
        // baselines are only collected at the currently best measured worker count.
        if (bestWorkerCount == null || currentWorkers <= bestWorkerCount!!) {
            bestWorkerCount = currentWorkers
            bestBaselineHashrate = averageRate
        }

        val bestWorkers = bestWorkerCount ?: currentWorkers
        if (currentWorkers == bestWorkers &&
            currentWorkers < safetyLimit &&
            input.elapsedRealtimeMillis >= cooldownUntilMillis
        ) {
            val proposed = currentWorkers + 1
            pendingWorkerCount = proposed
            phase = Phase.WAITING_FOR_TRIAL_CANDIDATE
            statusMessage = "Next candidate will test $proposed workers; current nonce scan is preserved"
            return decision(input, proposed, "TRIAL_QUEUED", statusMessage, statusMessage)
        }

        cooldownUntilMillis = maxOf(
            cooldownUntilMillis,
            input.elapsedRealtimeMillis + cooldownMillis
        )
        resetWindow(input.elapsedRealtimeMillis)
        statusMessage = "Using best measured setting: $bestWorkers workers"
        return decision(input, bestWorkers, "USING_MEASURED_WORKERS", statusMessage, statusMessage)
    }

    private fun beginCandidateWindow(candidateId: String, workers: Int, nowMillis: Long) {
        observedCandidateId = candidateId
        observedWorkerCount = workers
        lastCandidateHashes = 0L
        lastCandidateElapsedSeconds = 0.0
        resetWindow(nowMillis)
    }

    private fun resetWindow(nowMillis: Long) {
        windowStartedAtMillis = nowMillis
        sampleRateSum = 0.0
        sampleCount = 0
    }

    private fun clearObservation() {
        observedCandidateId = null
        observedWorkerCount = 0
        sampleRateSum = 0.0
        sampleCount = 0
        lastCandidateHashes = 0L
        lastCandidateElapsedSeconds = 0.0
        windowStartedAtMillis = 0L
    }

    /**
     * Convert cumulative scanner counters into a real interval rate. Averaging
     * cumulative H/s snapshots would overweight early work and mislabel trials.
     */
    private fun candidateIntervalHashrate(input: MiningAiInput): Double {
        val deltaHashes = input.candidateHashes - lastCandidateHashes
        val deltaSeconds = input.candidateElapsedSeconds - lastCandidateElapsedSeconds
        lastCandidateHashes = input.candidateHashes
        lastCandidateElapsedSeconds = input.candidateElapsedSeconds
        if (deltaHashes <= 0L || !deltaSeconds.isFinite() || deltaSeconds <= 0.0) return 0.0
        return deltaHashes.toDouble() / deltaSeconds
    }

    private fun decision(
        input: MiningAiInput,
        workerCount: Int,
        state: String,
        action: String,
        reason: String
    ): MiningAiDecision {
        val validRate = input.hashrateHps > 0.0 && input.hashrateHps.isFinite()
        // One shared arithmetic (NetworkHashrateEstimator): device hashrate is the measured
        // candidate rate; network hashrate is implied by the active consensus target.
        val targetDifficulty = NetworkHashrateEstimator.difficultyFromTarget(input.target)
        val estimatedNetworkHashrate = NetworkHashrateEstimator.impliedNetworkHashrateFromTarget(input.target)
        val deviceShare = NetworkHashrateEstimator.deviceSharePercent(input.hashrateHps, estimatedNetworkHashrate)
        val expectedBlocksPerDay =
            NetworkHashrateEstimator.expectedBlocksPerDay(input.hashrateHps, estimatedNetworkHashrate)
        val expectedSeconds = if (validRate && input.target != null) {
            BitcoinMiningProbability.expectedSeconds(input.target, input.hashrateHps)
        } else null
        val chance24hPercent = if (validRate && input.target != null) {
            BitcoinMiningProbability.probabilityWithinSeconds(
                input.target, input.hashrateHps, SECONDS_PER_DAY
            ) * 100.0
        } else null
        val coverage = input.candidateCoveragePercent ?: (
            input.candidateHashes.toDouble() * 100.0 / NonceLanes.NONCE_SPACE.toDouble()
        ).coerceIn(0.0, 100.0)
        val rewardStatus = input.coinbaseRewardSats?.let {
            "coinbase subsidy %.8f BTC (maximum template reward; no fee included)".format(
                java.util.Locale.US, it / 100_000_000.0
            )
        } ?: "coinbase reward not available"
        val chainStatus = when (input.candidateParentMatchesSelectedTip) {
            true -> "candidate parent matches selected validated Mainnet tip"
            false -> "STALE: candidate parent does not match selected validated Mainnet tip"
            null -> "candidate-parent freshness not available"
        }
        val feeStatus = when {
            input.templateTransactionCount == null -> "TEMPLATE FEE DATA NOT AVAILABLE"
            input.templateTransactionCount == 1 && input.templateFeesSats == 0L ->
                "COINBASE-ONLY TEMPLATE · MEMPOOL FEES NOT INCLUDED IN DIRECT P2P MODE"
            else -> "TEMPLATE ${input.templateTransactionCount} TX · FEES ${input.templateFeesSats} SAT"
        }
        val chainContext = if (input.selectedTipHeight != null && input.candidateHeight != null) {
            "validated tip ${input.selectedTipHeight} → candidate ${input.candidateHeight}"
        } else {
            "validated chain context available from local Mainnet header view"
        }
        val peerContext = "P2P ${input.connectedPeers} peers/${input.blockServingPeers} block-serving · " +
            if (input.independentQuorumVerified) "quorum verified" else "quorum not verified"
        val hashContext = input.bestHashDifficulty?.let {
            "current candidate best hash diff1-relative %.6g (telemetry only)".format(java.util.Locale.US, it)
        } ?: "current-candidate best-hash quality not sampled yet"
        val candidateContext = if (input.candidateHeight != null) {
            "candidate ${input.candidateHeight} · ExtraNonce=${input.candidateExtraNonce?.let { "0x" + it.toString(16) } ?: "N/A"} · ${input.candidateHashes} scanned hashes"
        } else {
            "candidate scan identity not available"
        }
        val deviceContext = buildString {
            append("workers ").append(input.currentWorkerCount).append('/').append(input.safetyWorkerLimit)
            input.batteryPercent?.let { append(" · battery ").append(it).append('%') }
            input.batteryTemperatureC?.let {
                append(" · battery temp ").append(String.format(java.util.Locale.US, "%.1f°C", it))
            }
            if (input.thermalStatus.isNotBlank()) append(" · thermal ").append(input.thermalStatus)
        }
        val opportunitySummary = listOf(
            chainContext,
            candidateContext,
            peerContext,
            "target difficulty ${targetDifficulty?.let { String.format(java.util.Locale.US, "%.6g", it) } ?: "N/A"}",
            hashContext,
            deviceContext,
            chainStatus,
            rewardStatus,
            feeStatus
        ).joinToString(" · ")
        return MiningAiDecision(
            workerCount = workerCount.coerceIn(0, input.safetyWorkerLimit),
            state = state,
            action = action,
            reason = reason,
            difficultyForecastLabel = forecastLabel(input.difficultyForecast),
            difficultyChangePercent = input.difficultyForecast?.projectedChangePercent,
            expectedBlockSeconds = expectedSeconds,
            chance24hPercent = chance24hPercent,
            targetDifficulty = targetDifficulty,
            estimatedNetworkHashrateHps = estimatedNetworkHashrate,
            estimatedDeviceSharePercent = deviceShare,
            expectedBlocksPerDay = expectedBlocksPerDay,
            candidateCoveragePercent = coverage,
            candidateBestHashDifficulty = input.bestHashDifficulty,
            measuredBestWorkerCount = bestWorkerCount,
            measuredBestHashrateHps = bestBaselineHashrate.takeIf { it.isFinite() && it > 0.0 },
            measurementSampleCount = sampleCount,
            measurementPhase = phase.name,
            pendingWorkerCount = pendingWorkerCount,
            coinbaseRewardSats = input.coinbaseRewardSats,
            feeOpportunityStatus = feeStatus,
            candidateChainStatus = chainStatus,
            opportunitySummary = opportunitySummary,
            sampledCandidateId = input.candidateId,
            sampledCandidateHashes = input.candidateHashes,
            sampledCandidateElapsedSeconds = input.candidateElapsedSeconds,
            sampledAtElapsedRealtimeMillis = input.elapsedRealtimeMillis,
            sampledHashrateHps = input.hashrateHps,
            networkHashrateBasis = if (estimatedNetworkHashrate != null) {
                NetworkHashrateEstimator.LABEL_NETWORK_FROM_TARGET
            } else {
                "network hashrate unavailable (no active target)"
            }
        )
    }

    private fun forecastLabel(forecast: MiningAiDifficultyForecast?): String {
        val change = forecast?.projectedChangePercent ?: return "INSUFFICIENT RETARGET DATA"
        return when {
            change <= -3.0 -> "LOWER DIFFICULTY POSSIBLE · FORECAST ONLY"
            change >= 3.0 -> "HIGHER DIFFICULTY POSSIBLE · FORECAST ONLY"
            else -> "NEAR STABLE · FORECAST ONLY"
        }
    }

    companion object {
        private const val MIN_INDEPENDENT_PEERS = 2
        private const val MIN_BLOCK_SERVING_PEERS = 1
        private const val SECONDS_PER_DAY = 86_400.0

        const val DEFAULT_BASELINE_WINDOW_MILLIS = 45_000L
        const val DEFAULT_TRIAL_WINDOW_MILLIS = 30_000L
        const val DEFAULT_COOLDOWN_MILLIS = 45_000L
        const val DEFAULT_MINIMUM_IMPROVEMENT = 0.03
        const val DEFAULT_MINIMUM_BASELINE_SAMPLES = 5
        const val DEFAULT_MINIMUM_TRIAL_SAMPLES = 3
    }
}
