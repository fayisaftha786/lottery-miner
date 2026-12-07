package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiningAiAgentTest {
    private val target = BitcoinHeader.compactToTarget(0x1d00ffffL)

    private fun input(
        now: Long = 1_000L,
        safety: Int = 8,
        current: Int = 0,
        rate: Double = 0.0,
        peers: Int = 2,
        relays: Int = 1,
        quorum: Boolean = true,
        forecast: MiningAiDifficultyForecast? = null
    ) = MiningAiInput(
        elapsedRealtimeMillis = now,
        safetyWorkerLimit = safety,
        currentWorkerCount = current,
        hashrateHps = rate,
        connectedPeers = peers,
        blockServingPeers = relays,
        independentQuorumVerified = quorum,
        target = target,
        difficultyForecast = forecast
    )

    @Test fun refusesToMineWithoutIndependentlyVerifiedPeerQuorum() {
        val decision = MiningAiAgent().evaluate(input(quorum = false))
        assertEquals(0, decision.workerCount)
        assertEquals("WAITING_FOR_QUORUM", decision.state)
    }

    @Test fun refusesToMineWithoutABlockServingPeer() {
        val decision = MiningAiAgent().evaluate(input(relays = 0))
        assertEquals(0, decision.workerCount)
        assertEquals("WAITING_FOR_QUORUM", decision.state)
    }

    @Test fun hardSafetyLimitOverridesTheAgent() {
        val decision = MiningAiAgent().evaluate(input(safety = 0))
        assertEquals(0, decision.workerCount)
        assertEquals("SAFETY_PAUSED", decision.state)
    }

    @Test fun startsWithAConservativeOneWorkerBaseline() {
        val decision = MiningAiAgent().evaluate(input())
        assertEquals(1, decision.workerCount)
        assertEquals("STARTING_BASELINE", decision.state)
    }

    @Test fun workerTuningNeverExceedsTheLiveSafetyLimit() {
        val agent = MiningAiAgent(
            AdaptiveWorkerController(
                rampIntervalMillis = 1_000L,
                measurementWindowMillis = 5_000L,
                minimumImprovementFraction = 0.03
            )
        )
        var decision = agent.evaluate(input(now = 1_000L))
        assertEquals(1, decision.workerCount)

        for (time in listOf(2_000L, 3_000L, 4_000L, 5_000L, 6_000L)) {
            decision = agent.evaluate(input(now = time, current = 1, rate = 100.0))
        }
        assertEquals(2, decision.workerCount)

        for (time in listOf(7_000L, 8_000L, 9_000L, 10_000L, 11_000L)) {
            decision = agent.evaluate(input(now = time, current = 2, rate = 110.0))
        }
        assertEquals(2, decision.workerCount)

        decision = agent.evaluate(input(now = 12_000L, safety = 1, current = 2, rate = 110.0))
        assertEquals(1, decision.workerCount)
        assertTrue(decision.workerCount <= 1)
    }

    @Test fun lowerDifficultyForecastDoesNotInventAnEasierCurrentBlockOrBypassBaseline() {
        val forecast = MiningAiDifficultyForecast(
            currentDifficulty = 100_000.0,
            blocksIntoPeriod = 1_000,
            blocksUntilAdjustment = 1_016,
            elapsedSeconds = 1_000_000L,
            projectedPeriodSeconds = 2_016_000.0,
            projectedNextDifficulty = 50_000.0,
            projectedChangePercent = -50.0
        )
        val decision = MiningAiAgent().evaluate(input(forecast = forecast))
        assertEquals(1, decision.workerCount)
        assertEquals("LOWER DIFFICULTY POSSIBLE · FORECAST ONLY", decision.difficultyForecastLabel)
        assertEquals(-50.0, decision.difficultyChangePercent!!, 0.0)
    }

    @Test fun reportsProbabilityOnlyFromTheActualTargetAndMeasuredRate() {
        val decision = MiningAiAgent().evaluate(input(rate = 1.0))
        assertNotNull(decision.expectedBlockSeconds)
        assertNotNull(decision.chance24hPercent)
        assertTrue(decision.expectedBlockSeconds!! > 0.0)
        assertTrue(decision.chance24hPercent!! > 0.0)
    }

    @Test fun rejectsInvalidHashrateTelemetry() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            MiningAiAgent().evaluate(input(rate = Double.NaN))
        }
    }
}
