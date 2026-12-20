package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CandidateTelemetryTest {
    @Test
    fun oneSampleFeedsEveryConsumerIdentically() {
        val t = CandidateTelemetry("c-1", 4, 2_000_000L, 4.0, 4)
        val c = t.toAiCounters()
        assertEquals(2_000_000L, c.candidateHashes)
        assertEquals(4.0, c.candidateElapsedSeconds, 0.0)
        assertEquals(500_000.0, c.hashrateHps, 0.0)
        assertEquals(t.hashesPerSecond, c.hashrateHps, 0.0)
        assertEquals(t.coveragePercent, c.coveragePercent, 0.0)
    }

    @Test
    fun zeroElapsedGivesZeroRateNotInfinity() {
        assertEquals(0.0, CandidateTelemetry.notStarted("c", 2).hashesPerSecond, 0.0)
    }

    @Test
    fun coverageIsPercentOfUint32NonceSpaceAndClamped() {
        assertEquals(50.0, CandidateTelemetry("c", 1, 2_147_483_648L, 1.0, 1).coveragePercent, 1e-9)
        assertEquals(100.0, CandidateTelemetry("c", 1, 9_000_000_000L, 1.0, 1).coveragePercent, 0.0)
    }

    @Test
    fun invalidValuesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { CandidateTelemetry(" ", 1, 0, 0.0, 0) }
        assertThrows(IllegalArgumentException::class.java) { CandidateTelemetry("c", 9, 0, 0.0, 0) }
        assertThrows(IllegalArgumentException::class.java) { CandidateTelemetry("c", 1, -1, 0.0, 0) }
        assertThrows(IllegalArgumentException::class.java) { CandidateTelemetry("c", 1, 0, Double.NaN, 0) }
        assertThrows(IllegalArgumentException::class.java) { CandidateTelemetry("c", 1, 0, -1.0, 0) }
    }
}
