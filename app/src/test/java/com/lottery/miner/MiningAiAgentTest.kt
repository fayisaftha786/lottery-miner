package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiningAiAgentTest {
    private val target = BitcoinHeader.compactToTarget(0x1d00ffffL)

    private fun input(
        candidate: String = "candidate-a",
        now: Long = 1_000L,
        safety: Int = 8,
        current: Int = 0,
        rate: Double = 0.0,
        candidateElapsedSeconds: Double = 0.0,
        candidateHashes: Long = (rate * candidateElapsedSeconds).toLong(),
        peers: Int = 2,
        relays: Int = 1,
        quorum: Boolean = true,
        forecast: MiningAiDifficultyForecast? = null,
        tipHeight: Long? = null,
        candidateHeight: Long? = null,
        extraNonce: Long? = 0L,
        parentMatches: Boolean? = null,
        txCount: Int? = null,
        feesSats: Long = 0L,
        bestHashDifficulty: Double? = null,
        coveragePercent: Double? = null,
        batteryPercent: Int? = null,
        batteryTemperatureC: Double? = null,
        thermalStatus: String = "LIGHT · headroom 0.83",
        targetOverride: java.math.BigInteger = target,
        coinbaseRewardSats: Long? = null
    ) = MiningAiInput(
        candidateId = candidate,
        elapsedRealtimeMillis = now,
        safetyWorkerLimit = safety,
        currentWorkerCount = current,
        hashrateHps = rate,
        candidateHashes = candidateHashes,
        candidateElapsedSeconds = candidateElapsedSeconds,
        connectedPeers = peers,
        blockServingPeers = relays,
        independentQuorumVerified = quorum,
        target = targetOverride,
        difficultyForecast = forecast,
        coinbaseRewardSats = coinbaseRewardSats,
        selectedTipHeight = tipHeight,
        candidateHeight = candidateHeight,
        candidateExtraNonce = extraNonce,
        candidateParentMatchesSelectedTip = parentMatches,
        templateTransactionCount = txCount,
        templateFeesSats = feesSats,
        bestHashDifficulty = bestHashDifficulty,
        candidateCoveragePercent = coveragePercent,
        batteryPercent = batteryPercent,
        batteryTemperatureC = batteryTemperatureC,
        thermalStatus = thermalStatus
    )

    private fun fastAgent() = MiningAiAgent(
        baselineWindowMillis = 1_000L,
        trialWindowMillis = 1_000L,
        cooldownMillis = 0L,
        minimumImprovementFraction = 0.03,
        minimumBaselineSamples = 3,
        minimumTrialSamples = 3
    )

    private fun establishOneWorkerBaseline(agent: MiningAiAgent): MiningAiDecision {
        var decision = agent.evaluate(input(now = 0L, current = 0))
        assertEquals(1, decision.workerCount)
        for (time in listOf(400L, 800L, 1_200L)) {
            decision = agent.evaluate(
                input(
                    now = time,
                    current = 1,
                    rate = 100.0,
                    candidateElapsedSeconds = time / 1_000.0
                )
            )
        }
        assertEquals("TRIAL_QUEUED", decision.state)
        assertEquals(2, decision.workerCount)
        return decision
    }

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

    @Test fun exposesTheMeasuredBaselineAndQueuedWorkerTrialSeparatelyFromTheManualBenchmark() {
        val decision = establishOneWorkerBaseline(fastAgent())
        assertEquals(1, decision.measuredBestWorkerCount)
        assertEquals(100.0, decision.measuredBestHashrateHps!!, 0.0)
        assertEquals(3, decision.measurementSampleCount)
        assertEquals("WAITING_FOR_TRIAL_CANDIDATE", decision.measurementPhase)
        assertEquals(2, decision.pendingWorkerCount)
    }

    @Test fun trialTimerStartsOnlyWhenANewCandidateActuallyUsesTheProposedWorkerCount() {
        val agent = fastAgent()
        establishOneWorkerBaseline(agent)

        // The current candidate is still using one worker. Queuing two workers
        // must not start or collect a two-worker trial from one-worker samples.
        val stillOldCandidate = agent.evaluate(
            input(
                candidate = "candidate-a",
                now = 2_000L,
                current = 1,
                rate = 500.0,
                candidateElapsedSeconds = 2.0
            )
        )
        assertEquals("TRIAL_QUEUED", stillOldCandidate.state)
        assertEquals(2, stillOldCandidate.workerCount)

        // The trial begins only when the next candidate really starts with two workers.
        var decision = agent.evaluate(
            input(candidate = "candidate-b", now = 2_100L, current = 2, rate = 0.0)
        )
        assertEquals("MEASURING_WORKER_TRIAL", decision.state)
        for (time in listOf(2_500L, 3_000L, 3_500L)) {
            decision = agent.evaluate(
                input(
                    candidate = "candidate-b",
                    now = time,
                    current = 2,
                    rate = 110.0,
                    candidateElapsedSeconds = (time - 2_100L) / 1_000.0
                )
            )
        }
        assertEquals("WORKER_TRIAL_ACCEPTED", decision.state)
        assertEquals(2, decision.workerCount)
    }

    @Test fun rejectsAWorkerTrialThatDoesNotBeatTheMeasuredBaseline() {
        val agent = fastAgent()
        establishOneWorkerBaseline(agent)
        agent.evaluate(input(candidate = "candidate-b", now = 2_100L, current = 2))
        var decision = agent.evaluate(
            input(
                candidate = "candidate-b",
                now = 2_500L,
                current = 2,
                rate = 101.0,
                candidateElapsedSeconds = 0.4
            )
        )
        decision = agent.evaluate(
            input(
                candidate = "candidate-b",
                now = 3_000L,
                current = 2,
                rate = 101.0,
                candidateElapsedSeconds = 0.9
            )
        )
        decision = agent.evaluate(
            input(
                candidate = "candidate-b",
                now = 3_500L,
                current = 2,
                rate = 101.0,
                candidateElapsedSeconds = 1.4
            )
        )
        assertEquals("WORKER_TRIAL_REJECTED", decision.state)
        assertEquals(1, decision.workerCount)

        val nextCandidate = agent.evaluate(
            input(candidate = "candidate-c", now = 3_600L, current = 1)
        )
        assertEquals("MEASURING_BASELINE", nextCandidate.state)
        assertEquals(1, nextCandidate.workerCount)
    }

    @Test fun workerTuningNeverExceedsTheLiveSafetyLimit() {
        val agent = fastAgent()
        establishOneWorkerBaseline(agent)
        agent.evaluate(input(candidate = "candidate-b", now = 2_100L, current = 2))
        val decision = agent.evaluate(
            input(candidate = "candidate-b", now = 2_200L, safety = 1, current = 2, rate = 110.0)
        )
        assertEquals(1, decision.workerCount)
        assertTrue(decision.workerCount <= 1)
    }

    @Test fun difficultyForecastStartsWithoutAnEstimateAtTheGenesisBoundary() {
        val forecast = BitcoinMainnetHeaderChain.fromGenesis().difficultyWindowForecast()
        assertEquals(1.0, forecast.currentDifficulty, 0.0001)
        assertEquals(0, forecast.blocksIntoPeriod)
        assertEquals(2_016, forecast.blocksUntilAdjustment)
        org.junit.Assert.assertNull(forecast.projectedChangePercent)
        org.junit.Assert.assertNull(forecast.projectedNextDifficulty)
    }

    @Test fun lowerDifficultyForecastIsAdvisoryAndDoesNotChangeCurrentTarget() {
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

    @Test fun decisionRetainsExactCandidateCountersAndSampleIdentityForDiagnostics() {
        val decision = MiningAiAgent().evaluate(
            input(
                candidate = "979549:abc123:11",
                now = 12_345L,
                safety = 6,
                current = 6,
                rate = 50_860_000.0,
                candidateElapsedSeconds = 1.0,
                candidateHashes = 50_626_560L,
                candidateHeight = 979_549L,
                extraNonce = 11L
            )
        )

        assertEquals("979549:abc123:11", decision.sampledCandidateId)
        assertEquals(50_626_560L, decision.sampledCandidateHashes)
        assertEquals(1.0, decision.sampledCandidateElapsedSeconds, 0.0)
        assertEquals(12_345L, decision.sampledAtElapsedRealtimeMillis)
        assertEquals(50_860_000.0, decision.sampledHashrateHps, 0.0)
        assertTrue(decision.opportunitySummary.contains("50626560 scanned hashes"))
    }

    @Test fun rejectsCandidateHashCountersOutsideTheUint32NonceDomain() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            MiningAiAgent().evaluate(
                input(candidateHashes = NonceLanes.NONCE_SPACE + 1L)
            )
        }
    }

    @Test fun reportsProbabilityOnlyFromTheActualTargetAndMeasuredRate() {
        val decision = MiningAiAgent().evaluate(input(rate = 1.0))
        assertNotNull(decision.expectedBlockSeconds)
        assertNotNull(decision.chance24hPercent)
        assertTrue(decision.expectedBlockSeconds!! > 0.0)
        assertTrue(decision.chance24hPercent!! > 0.0)
    }

    @Test fun derivesNetworkContextFromTheConsensusTargetAndMeasuredRate() {
        val decision = MiningAiAgent().evaluate(
            input(
                rate = 56_630_000.0,
                candidateElapsedSeconds = 1.0,
                targetOverride = BitcoinHeader.compactToTarget(0x1d00ffffL)
                    .divide(java.math.BigInteger.valueOf(145_089_000_000_000L)),
                tipHeight = 979_132L,
                candidateHeight = 979_133L,
                extraNonce = 25L,
                parentMatches = true,
                txCount = 1,
                feesSats = 0L,
                bestHashDifficulty = 15.9528,
                coveragePercent = 68.0534,
                batteryPercent = 100,
                batteryTemperatureC = 34.3,
                coinbaseRewardSats = 312_500_000L
            )
        )

        assertNotNull(decision.targetDifficulty)
        assertTrue(decision.targetDifficulty!! > 0.0)
        assertNotNull(decision.estimatedNetworkHashrateHps)
        assertTrue(decision.estimatedNetworkHashrateHps!! > 56_630_000.0)
        assertNotNull(decision.estimatedDeviceSharePercent)
        assertTrue(decision.estimatedDeviceSharePercent!! > 0.0)
        assertNotNull(decision.expectedBlocksPerDay)
        assertTrue(decision.expectedBlocksPerDay!! > 0.0)
        assertEquals(68.0534, decision.candidateCoveragePercent!!, 0.0001)
        assertEquals(15.9528, decision.candidateBestHashDifficulty!!, 0.0001)
        assertTrue(decision.opportunitySummary.contains("current candidate best hash"))
        assertTrue(decision.opportunitySummary.contains("ExtraNonce=0x19"))
        assertTrue(!decision.opportunitySummary.contains("candidate coverage"))
        assertEquals(312_500_000L, decision.coinbaseRewardSats)
        assertTrue(decision.candidateChainStatus.contains("matches selected validated Mainnet tip"))
        assertTrue(decision.feeOpportunityStatus.contains("MEMPOOL FEES NOT INCLUDED"))
        assertTrue(decision.opportunitySummary.contains("validated tip 979132"))
        assertTrue(decision.opportunitySummary.contains("coinbase subsidy 3.12500000 BTC"))
        assertTrue(decision.opportunitySummary.contains("battery temp 34.3°C"))
    }

    @Test fun refusesCandidateWhoseParentNoLongerMatchesTheSelectedTip() {
        val decision = MiningAiAgent().evaluate(
            input(current = 8, parentMatches = false, tipHeight = 100L, candidateHeight = 102L)
        )
        assertEquals(0, decision.workerCount)
        assertEquals("STALE_CANDIDATE", decision.state)
        assertTrue(decision.action.contains("Discard stale candidate"))
    }

    @Test fun reportsFeeDataAsUnavailableWhenTheWorkSourceDoesNotSupplyIt() {
        val decision = MiningAiAgent().evaluate(input())
        assertEquals("TEMPLATE FEE DATA NOT AVAILABLE", decision.feeOpportunityStatus)
    }

    @Test fun rejectsInvalidHashrateTelemetry() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            MiningAiAgent().evaluate(input(rate = Double.NaN))
        }
    }
}
