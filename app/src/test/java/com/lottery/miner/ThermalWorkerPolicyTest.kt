package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalWorkerPolicyTest {
    @Test fun normalAndLightAllowConfiguredWorkers() {
        assertEquals(8, ThermalWorkerPolicy.evaluate(8, 8, 0).workerCount)
        assertEquals(8, ThermalWorkerPolicy.evaluate(8, 8, 1).workerCount)
    }
    @Test fun moderateCapsAtHalf() {
        val d = ThermalWorkerPolicy.evaluate(8, 8, 2)
        assertEquals(4, d.maximumAllowedWorkers)
        assertEquals(4, d.workerCount)
        assertTrue(d.reason.contains("4/8"))
    }
    @Test fun severeAndHigherPause() {
        for (status in 3..6) assertEquals(0, ThermalWorkerPolicy.evaluate(8, 8, status).workerCount)
    }
    @Test fun unknownWithoutHeadroomFailsSafeToOne() {
        assertEquals(1, ThermalWorkerPolicy.evaluate(8, 8, ThermalWorkerPolicy.UNKNOWN).workerCount)
    }
    @Test fun unknownWithCoolHeadroomAllowsEight() {
        assertEquals(8, ThermalWorkerPolicy.evaluate(8, 8, ThermalWorkerPolicy.UNKNOWN, 0.30f).workerCount)
    }
    @Test fun warmHeadroomCapsAtHalf() {
        assertEquals(4, ThermalWorkerPolicy.evaluate(8, 8, ThermalWorkerPolicy.UNKNOWN, 0.95f).workerCount)
    }
    @Test fun hotHeadroomPauses() {
        assertEquals(0, ThermalWorkerPolicy.evaluate(8, 8, ThermalWorkerPolicy.UNKNOWN, 1.00f).workerCount)
    }

    @Test fun lightStatusAnd085HeadroomDoNotStopMining() {
        assertEquals(8, ThermalWorkerPolicy.evaluate(8, 8, 1, 0.85f).workerCount)
    }

    @Test fun moderateFallbackCapsWorkersBeforeSevereStop() {
        assertEquals(4, ThermalWorkerPolicy.evaluate(8, 8, 0, 0.95f).workerCount)
        assertEquals(0, ThermalWorkerPolicy.evaluate(8, 8, 0, 1.00f).workerCount)
    }

    @Test fun headroomAboveOnePointFiveStillPauses() {
        assertEquals(0, ThermalWorkerPolicy.evaluate(8, 8, ThermalWorkerPolicy.UNKNOWN, 1.80f).workerCount)
    }

    @Test fun highHeadroomOverridesAStaleNoneThermalStatus() {
        assertEquals(0, ThermalWorkerPolicy.evaluate(8, 8, 0, 1.00f).workerCount)
    }

    @Test fun elevatedHeadroomCapsWorkersEvenWhenStatusIsNone() {
        assertEquals(4, ThermalWorkerPolicy.evaluate(8, 8, 0, 0.95f).workerCount)
    }

    @Test fun manufacturerThresholdsOverrideGenericHeadroomFallbacks() {
        val thresholds = mapOf(2 to 0.55f, 3 to 0.75f)
        assertEquals(4, ThermalWorkerPolicy.evaluate(8, 8, 0, 0.60f, thresholds).workerCount)
        assertEquals(0, ThermalWorkerPolicy.evaluate(8, 8, 0, 0.76f, thresholds).workerCount)
    }

    @Test fun malformedManufacturerThresholdsAreIgnored() {
        val thresholds = mapOf(2 to Float.NaN, 3 to -0.5f)
        assertEquals(4, ThermalWorkerPolicy.evaluate(8, 8, 0, 0.95f, thresholds).workerCount)
    }
    @Test fun missingThermalApiIsReported() {
        assertEquals("NOT AVAILABLE", ThermalWorkerPolicy.label(null))
    }
}


class ThermalHeadroomSamplerTest {
    @Test fun doesNotPollMoreOftenThanTenSeconds() {
        val sampler = ThermalHeadroomSampler()
        var calls = 0
        val read = { calls++; 0.30f }

        assertEquals(0.30f, sampler.sample(1_000L, read), 0.0001f)
        assertEquals(0.30f, sampler.sample(2_000L, read), 0.0001f)
        assertEquals(0.30f, sampler.sample(10_999L, read), 0.0001f)
        assertEquals(1, calls)

        assertEquals(0.30f, sampler.sample(11_000L, read), 0.0001f)
        assertEquals(2, calls)
    }

    @Test fun retriesUnavailableNaNSampleOnlyAfterTenSeconds() {
        val sampler = ThermalHeadroomSampler()
        var calls = 0
        val read = {
            calls++
            if (calls == 1) Float.NaN else 0.25f
        }

        assertTrue(sampler.sample(0L, read).isNaN())
        assertTrue(sampler.sample(9_999L, read).isNaN())
        assertEquals(1, calls)
        assertEquals(0.25f, sampler.sample(10_000L, read), 0.0001f)
        assertEquals(2, calls)
    }

    @Test fun rejectsInvalidSampleTimes() {
        val sampler = ThermalHeadroomSampler()
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            sampler.sample(-1L) { 0.2f }
        }
    }
}
