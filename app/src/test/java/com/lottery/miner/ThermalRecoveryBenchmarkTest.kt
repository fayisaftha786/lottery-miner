package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalRecoveryBenchmarkTest {
    private fun s(w: Int, cooled: Boolean, vararg r: Double) =
        ThermalRecoveryBenchmark.Sample(w, r.toList(), cooled)

    @Test
    fun candidateCountsAreFourSixEightLimitedByCap() {
        assertEquals(listOf(4, 6, 8), ThermalRecoveryBenchmark.candidateWorkerCounts(8))
        assertEquals(listOf(4, 6), ThermalRecoveryBenchmark.candidateWorkerCounts(6))
        assertEquals(listOf(4), ThermalRecoveryBenchmark.candidateWorkerCounts(5))
        assertEquals(listOf(1, 2, 3), ThermalRecoveryBenchmark.candidateWorkerCounts(3))
        assertThrows(IllegalArgumentException::class.java) { ThermalRecoveryBenchmark.candidateWorkerCounts(0) }
        assertThrows(IllegalArgumentException::class.java) { ThermalRecoveryBenchmark.candidateWorkerCounts(9) }
    }

    @Test
    fun cooledNeedsKnownTemperaturesNearBaseline() {
        assertTrue(ThermalRecoveryBenchmark.isCooled(36.5, 36.0))
        assertTrue(ThermalRecoveryBenchmark.isCooled(37.0, 36.0))
        assertFalse(ThermalRecoveryBenchmark.isCooled(37.1, 36.0))
        assertFalse(ThermalRecoveryBenchmark.isCooled(null, 36.0))
        assertFalse(ThermalRecoveryBenchmark.isCooled(36.0, null))
        assertFalse(ThermalRecoveryBenchmark.isCooled(Double.NaN, 36.0))
    }

    @Test
    fun sustainedRateUsesLaterHalfMedian() {
        assertEquals(30.0, ThermalRecoveryBenchmark.sustainedRate(listOf(50.0, 40.0, 30.0, 30.0)), 1e-9)
        assertEquals(35.0, ThermalRecoveryBenchmark.sustainedRate(listOf(50.0, 40.0, 30.0)), 1e-9)
        assertEquals(20.0, ThermalRecoveryBenchmark.sustainedRate(listOf(40.0, 20.0)), 1e-9)
    }

    @Test
    fun invalidSamplesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { s(4, true, 10.0) }
        assertThrows(IllegalArgumentException::class.java) { s(4, true, 10.0, Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { s(4, true, 10.0, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { s(9, true, 10.0, 10.0) }
    }

    @Test
    fun eightWorkersThatThrottleLoseToFourWhenFourSustainsMore() {
        val samples = listOf(
            s(4, true, 40.0, 39.0, 39.0, 38.0), s(4, true, 40.0, 39.5, 39.0, 38.5),
            s(6, true, 55.0, 45.0, 36.0, 35.0), s(6, true, 55.0, 44.0, 36.5, 35.5),
            s(8, true, 70.0, 50.0, 32.0, 30.0), s(8, true, 70.0, 51.0, 31.0, 30.5)
        )
        val sel = ThermalRecoveryBenchmark.select(samples)
        assertEquals(4, sel.recommended!!.workers)
        assertTrue(sel.summaries.first { it.workers == 8 }.throttled)
        assertFalse(sel.summaries.first { it.workers == 4 }.throttled)
    }

    @Test
    fun fastestWinsWhenGapExceedsToleranceAndFewestWinsWithin() {
        val samples = listOf(
            s(4, true, 40.0, 40.0), s(4, true, 40.0, 40.0),
            s(6, true, 41.0, 41.0), s(6, true, 41.0, 41.0),   // 2.5% faster: within 3%
            s(8, true, 60.0, 60.0), s(8, true, 60.0, 60.0)
        )
        assertEquals(8, ThermalRecoveryBenchmark.select(samples).recommended!!.workers)
        val close = listOf(
            s(4, true, 40.0, 40.0), s(4, true, 40.0, 40.0),
            s(6, true, 41.0, 41.0), s(6, true, 41.0, 41.0)
        )
        assertEquals(4, ThermalRecoveryBenchmark.select(close).recommended!!.workers)
    }

    @Test
    fun uncooledStagesAreNeverScoredAndCannotRecommend() {
        val hot = listOf(s(4, false, 40.0, 40.0), s(4, false, 40.0, 40.0), s(8, false, 80.0, 80.0), s(8, false, 80.0, 80.0))
        val sel = ThermalRecoveryBenchmark.select(hot)
        assertNull(sel.recommended)
        assertTrue(sel.reason.contains("No setting was changed"))
        assertEquals(0, sel.summaries.first { it.workers == 8 }.cooledSamples)
    }

    @Test
    fun countWithOnlyOneCooledStageIsNotEligible() {
        val samples = listOf(
            s(4, true, 40.0, 40.0), s(4, true, 40.0, 40.0),
            s(8, true, 90.0, 90.0), s(8, false, 90.0, 90.0)
        )
        val sel = ThermalRecoveryBenchmark.select(samples)
        assertEquals(4, sel.recommended!!.workers)
        assertFalse(sel.summaries.first { it.workers == 8 }.eligible)
    }

    @Test
    fun uncooledSamplesDoNotPolluteCooledMedian() {
        val samples = listOf(
            s(4, true, 40.0, 40.0), s(4, true, 40.0, 40.0), s(4, false, 5.0, 5.0)
        )
        val four = ThermalRecoveryBenchmark.summarize(samples).single()
        assertEquals(40.0, four.sustainedHps, 1e-9)
        assertEquals(2, four.cooledSamples)
        assertEquals(3, four.totalSamples)
    }

    @Test
    fun invalidToleranceRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            ThermalRecoveryBenchmark.select(listOf(s(4, true, 1.0, 1.0), s(4, true, 1.0, 1.0)), 0.9)
        }
    }
}
