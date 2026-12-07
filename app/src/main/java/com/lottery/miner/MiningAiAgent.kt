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
    val elapsedRealtimeMillis: Long,
    val safetyWorkerLimit: Int,
    val currentWorkerCount: Int,
    val hashrateHps: Double,
    val connectedPeers: Int,
    val blockServingPeers: Int,
    val independentQuorumVerified: Boolean,
    val target: BigInteger?,
    val difficultyForecast: MiningAiDifficultyForecast?
)

internal data class MiningAiDecision(
    val workerCount: Int,
    val state: String,
    val action: String,
    val reason: String,
    val difficultyForecastLabel: String,
    val difficultyChangePercent: Double?,
    val expectedBlockSeconds: Double?,
    val chance24hPercent: Double?
)

/**
 * On-device adaptive mining decision agent.
 *
 * This is deliberately a deterministic, inspectable policy engine, not a remote
 * LLM. It uses measured SHA256d rate to tune workers, validated P2P quorum and
 * the existing hard battery/thermal limit to gate work, and a header-derived
 * retarget estimate for diagnostics. It cannot alter Bitcoin consensus rules.
 */
internal class MiningAiAgent(
    private val workerController: AdaptiveWorkerController = AdaptiveWorkerController()
) {
    @Synchronized
    fun evaluate(input: MiningAiInput): MiningAiDecision {
        require(input.elapsedRealtimeMillis >= 0L)
        require(input.safetyWorkerLimit in 0..8)
        require(input.currentWorkerCount in 0..8)
        require(input.hashrateHps.isFinite() && input.hashrateHps >= 0.0)
        require(input.connectedPeers >= 0 && input.blockServingPeers >= 0)

        val quorumReady = input.independentQuorumVerified &&
            input.connectedPeers >= MIN_INDEPENDENT_PEERS &&
            input.blockServingPeers >= MIN_BLOCK_SERVING_PEERS

        if (!quorumReady) {
            workerController.selectWorkerCount(
                safetyWorkerLimit = 0,
                currentWorkerCount = input.currentWorkerCount,
                nowMillis = input.elapsedRealtimeMillis,
                currentHashrate = 0.0
            )
            return decision(
                input = input,
                workerCount = 0,
                state = "WAITING_FOR_QUORUM",
                action = "Pause nonce search and wait for independent peer quorum",
                reason = "No mining until at least two independently verified peers and one block-serving peer are available",
                forecastLabel = forecastLabel(input.difficultyForecast)
            )
        }

        if (input.safetyWorkerLimit == 0) {
            workerController.selectWorkerCount(
                safetyWorkerLimit = 0,
                currentWorkerCount = input.currentWorkerCount,
                nowMillis = input.elapsedRealtimeMillis,
                currentHashrate = 0.0
            )
            return decision(
                input = input,
                workerCount = 0,
                state = "SAFETY_PAUSED",
                action = "Pause CPU work; preserve device safety",
                reason = "Battery or Android thermal policy has imposed a zero-worker limit",
                forecastLabel = forecastLabel(input.difficultyForecast)
            )
        }

        val selected = workerController.selectWorkerCount(
            safetyWorkerLimit = input.safetyWorkerLimit,
            currentWorkerCount = input.currentWorkerCount,
            nowMillis = input.elapsedRealtimeMillis,
            currentHashrate = input.hashrateHps
        )
        val action = when {
            input.currentWorkerCount == 0 -> "Start a conservative one-worker baseline"
            selected > input.currentWorkerCount ->
                "Test $selected workers using real rolling SHA256d measurements"
            selected < input.currentWorkerCount ->
                "Return to the best measured worker count: $selected"
            else -> workerController.statusMessage
        }
        val state = when {
            input.currentWorkerCount == 0 -> "STARTING_BASELINE"
            selected != input.currentWorkerCount -> "ADAPTING_WORKERS"
            else -> "MINING_AND_MONITORING"
        }
        return decision(
            input = input,
            workerCount = selected,
            state = state,
            action = action,
            reason = workerController.statusMessage,
            forecastLabel = forecastLabel(input.difficultyForecast)
        )
    }

    private fun decision(
        input: MiningAiInput,
        workerCount: Int,
        state: String,
        action: String,
        reason: String,
        forecastLabel: String
    ): MiningAiDecision {
        val validRate = input.hashrateHps > 0.0 && input.hashrateHps.isFinite()
        val expectedSeconds = if (validRate && input.target != null) {
            BitcoinMiningProbability.expectedSeconds(input.target, input.hashrateHps)
        } else null
        val chance24hPercent = if (validRate && input.target != null) {
            BitcoinMiningProbability.probabilityWithinSeconds(
                input.target, input.hashrateHps, SECONDS_PER_DAY
            ) * 100.0
        } else null
        return MiningAiDecision(
            workerCount = workerCount.coerceIn(0, input.safetyWorkerLimit),
            state = state,
            action = action,
            reason = reason,
            difficultyForecastLabel = forecastLabel,
            difficultyChangePercent = input.difficultyForecast?.projectedChangePercent,
            expectedBlockSeconds = expectedSeconds,
            chance24hPercent = chance24hPercent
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
    }
}
