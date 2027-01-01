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

    @Test fun activeCoolingBypassesOnlyOemLightCap() {
        val thresholds = mapOf(1 to 0.80f, 2 to 0.90f, 3 to 1.00f)
        val active = ThermalWorkerPolicy.evaluate(8, 8, 1, 0.85f, thresholds, true)
        assertEquals(8, active.maximumAllowedWorkers)
        assertEquals(8, active.workerCount)

        // MODERATE headroom and SEVERE thresholds remain hard safeguards.
        assertEquals(4, ThermalWorkerPolicy.evaluate(8, 8, 0, 0.95f, thresholds, true).workerCount)
        assertEquals(0, ThermalWorkerPolicy.evaluate(8, 8, 0, 1.00f, thresholds, true).workerCount)
        assertEquals(0, ThermalWorkerPolicy.evaluate(8, 8, 3, 0.30f, thresholds, true).workerCount)
    }

    @Test fun activeCoolingRecoveryUsesModerateThresholdNotLightThreshold() {
        val thresholds = mapOf(1 to 0.80f, 2 to 0.90f, 3 to 1.00f)
        val governor = ThermalWorkerGovernor()
        assertEquals(4, governor.evaluate(8, 8, 2, 0.95f, 0L, thresholds).workerCount)

        // With active cooling, LIGHT headroom 0.85 is below the MODERATE
        // recovery boundary (0.90 - 0.02), so the 30s stable-cooling timer runs.
        assertEquals(4, governor.evaluate(8, 8, 1, 0.85f, 1_000L, thresholds, true).workerCount)
        assertEquals(4, governor.evaluate(8, 8, 1, 0.85f, 30_999L, thresholds, true).workerCount)
        val recovered = governor.evaluate(8, 8, 1, 0.85f, 31_000L, thresholds, true)
        assertEquals(8, recovered.workerCount)
        assertEquals(8, recovered.maximumAllowedWorkers)
    }

    @Test fun activeCoolingStillHonoursCategoricalModerateAndSevereStates() {
        val thresholds = mapOf(1 to 0.80f, 2 to 0.90f, 3 to 1.00f)
        assertEquals(4, ThermalWorkerPolicy.evaluate(8, 8, 2, 0.30f, thresholds, true).workerCount)
        assertEquals(0, ThermalWorkerPolicy.evaluate(8, 8, 3, 0.30f, thresholds, true).workerCount)
    }

    @Test fun manufacturerLightThresholdCapsWorkersBeforeCategoricalStatusChanges() {
        val thresholds = mapOf(1 to 0.80f, 2 to 0.90f, 3 to 1.00f)
        val forecastOnly = ThermalWorkerPolicy.evaluate(8, 8, 0, 0.84f, thresholds)
        val lightStatus = ThermalWorkerPolicy.evaluate(8, 8, 1, 0.84f, thresholds)

        assertEquals(6, forecastOnly.maximumAllowedWorkers)
        assertEquals(6, forecastOnly.workerCount)
        assertTrue(forecastOnly.reason.contains("LIGHT"))
        assertEquals(6, lightStatus.workerCount)
        assertEquals(4, ThermalWorkerPolicy.evaluate(8, 8, 0, 0.95f, thresholds).workerCount)
        assertEquals(0, ThermalWorkerPolicy.evaluate(8, 8, 0, 1.00f, thresholds).workerCount)
    }

    @Test fun manufacturerLightThresholdAlsoControlsThermalRecoveryHysteresis() {
        val thresholds = mapOf(1 to 0.80f, 2 to 0.90f, 3 to 1.00f)
        val governor = ThermalWorkerGovernor()
        assertEquals(8, governor.evaluate(8, 8, 0, 0.30f, 0L, thresholds).workerCount)
        assertEquals(6, governor.evaluate(8, 8, 1, 0.84f, 1_000L, thresholds).workerCount)

        // Falling below MODERATE is not enough while the OEM LIGHT threshold is
        // still exceeded; the prior worker cap remains in force.
        assertEquals(6, governor.evaluate(8, 8, 1, 0.79f, 2_000L, thresholds).workerCount)
        assertEquals(6, governor.evaluate(8, 8, 0, 0.77f, 3_000L, thresholds).workerCount)
        assertEquals(6, governor.evaluate(8, 8, 0, 0.77f, 32_999L, thresholds).workerCount)
        assertEquals(8, governor.evaluate(8, 8, 0, 0.77f, 33_000L, thresholds).workerCount)
    }

    @Test fun workerRecoveryWaitsForThirtySecondsOfStableCooling() {
        val governor = ThermalWorkerGovernor()
        assertEquals(4, governor.evaluate(8, 8, 2, 0.87f, 1_000L).workerCount)
        assertEquals(4, governor.evaluate(8, 8, 1, 0.87f, 2_000L).workerCount)
        assertEquals(4, governor.evaluate(8, 8, 1, 0.87f, 31_999L).workerCount)
        val recovered = governor.evaluate(8, 8, 1, 0.87f, 32_000L)
        assertEquals(8, recovered.workerCount)
        assertEquals(8, recovered.maximumAllowedWorkers)
    }

    @Test fun renewedModerateThermalStatusResetsRecoveryTimer() {
        val governor = ThermalWorkerGovernor()
        assertEquals(4, governor.evaluate(8, 8, 2, 0.87f, 1_000L).workerCount)
        assertEquals(4, governor.evaluate(8, 8, 1, 0.87f, 2_000L).workerCount)
        assertEquals(4, governor.evaluate(8, 8, 2, 0.87f, 20_000L).workerCount)
        assertEquals(4, governor.evaluate(8, 8, 1, 0.87f, 25_000L).workerCount)
        assertEquals(4, governor.evaluate(8, 8, 1, 0.87f, 54_999L).workerCount)
        assertEquals(8, governor.evaluate(8, 8, 1, 0.87f, 55_000L).workerCount)
    }

    @Test fun recoveryHoldDistinguishesUnderlyingPolicyCeilingFromEffectiveCap() {
        val thresholds = mapOf(1 to 0.80f, 2 to 0.90f, 3 to 1.00f)
        val governor = ThermalWorkerGovernor()
        assertEquals(4, governor.evaluate(8, 8, 2, 0.87f, 1_000L, thresholds).workerCount)

        val held = governor.evaluate(8, 8, 1, 0.85f, 2_000L, thresholds)
        assertEquals(4, held.maximumAllowedWorkers)
        assertEquals(4, held.workerCount)
        assertTrue(held.reason.contains("underlying thermal policy ceiling 6/8"))
        assertTrue(held.reason.contains("effective worker cap 4/8"))
        assertTrue(!held.reason.contains("worker cap 6/8"))
    }

    @Test fun recoveryDiagnosticsDoNotClaimTimerIsRunningBeforeCoolingThresholdIsMet() {
        val thresholds = mapOf(1 to 0.80f, 2 to 0.90f, 3 to 1.00f)
        val governor = ThermalWorkerGovernor()
        assertEquals(4, governor.evaluate(8, 8, 2, 0.87f, 1_000L, thresholds).workerCount)

        // 0.81 is still above the OEM LIGHT threshold's recovery boundary (0.78).
        // The governor must not present a fictitious 30-second countdown.
        val waiting = governor.evaluate(8, 8, 1, 0.81f, 2_000L, thresholds)
        assertEquals(4, waiting.workerCount)
        assertTrue(waiting.reason.contains("WAITING_FOR_COOLING"))
        assertTrue(waiting.reason.contains("timer has not started"))
        assertTrue(!waiting.reason.contains("30s remaining"))

        val cooling = governor.evaluate(8, 8, 1, 0.77f, 3_000L, thresholds)
        assertEquals(4, cooling.workerCount)
        assertTrue(cooling.reason.contains("RECOVERY_TIMER_RUNNING"))
        assertTrue(cooling.reason.contains("30s remaining"))
    }

    @Test fun severeThermalPauseIsImmediateButRecoveryIsDelayed() {
        val governor = ThermalWorkerGovernor()
        assertEquals(8, governor.evaluate(8, 8, 1, 0.30f, 0L).workerCount)
        assertEquals(0, governor.evaluate(8, 8, 3, 1.00f, 1_000L).workerCount)
        assertEquals(0, governor.evaluate(8, 8, 1, 0.30f, 2_000L).workerCount)
        assertEquals(0, governor.evaluate(8, 8, 1, 0.30f, 31_999L).workerCount)
        assertEquals(8, governor.evaluate(8, 8, 1, 0.30f, 32_000L).workerCount)
    }

    @Test fun unknownThermalStatusCanRecoverFromValidCoolHeadroom() {
        val governor = ThermalWorkerGovernor()
        assertEquals(4, governor.evaluate(8, 8, 2, 0.87f, 1_000L).workerCount)
        assertEquals(4, governor.evaluate(8, 8, ThermalWorkerPolicy.UNKNOWN, 0.30f, 2_000L).workerCount)
        assertEquals(8, governor.evaluate(8, 8, ThermalWorkerPolicy.UNKNOWN, 0.30f, 32_000L).workerCount)
    }

    @Test fun headroomMustCrossRecoveryHysteresisMargin() {
        val governor = ThermalWorkerGovernor()
        assertEquals(4, governor.evaluate(8, 8, 2, 0.87f, 1_000L).workerCount)
        assertEquals(4, governor.evaluate(8, 8, 1, 0.89f, 2_000L).workerCount)
        assertEquals(4, governor.evaluate(8, 8, 1, 0.87f, 3_000L).workerCount)
        assertEquals(8, governor.evaluate(8, 8, 1, 0.87f, 33_000L).workerCount)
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
