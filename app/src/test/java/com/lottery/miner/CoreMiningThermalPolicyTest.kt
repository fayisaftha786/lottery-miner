package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Test

class CoreMiningThermalPolicyTest {
    @Test fun oemLightThresholdCapsCoreWorkersBeforeThermalStatusAdvances() {
        val decision = CoreMiningThermalPolicy.evaluate(
            configuredWorkers = 8,
            thermalStatus = 1,
            thermalHeadroom = 0.81f,
            thermalThresholds = mapOf(1 to 0.80f, 2 to 0.90f, 3 to 1.00f)
        )

        assertEquals(6, decision.maximumAllowedWorkers)
        assertEquals(6, decision.workerCount)
        assertEquals(true, decision.reason.contains("LIGHT"))
    }

    @Test fun coreAndDirectPolicyAgreeForSameOemThermalSample() {
        val thresholds = mapOf(1 to 0.80f, 2 to 0.90f, 3 to 1.00f)
        val core = CoreMiningThermalPolicy.evaluate(8, 1, 0.84f, thresholds)
        val direct = ThermalWorkerPolicy.evaluate(8, 8, 1, 0.84f, thresholds)

        assertEquals(direct.workerCount, core.workerCount)
        assertEquals(direct.maximumAllowedWorkers, core.maximumAllowedWorkers)
    }

    @Test fun absentOemThresholdDoesNotInventAnEarlyLightCap() {
        val decision = CoreMiningThermalPolicy.evaluate(
            configuredWorkers = 8,
            thermalStatus = 1,
            thermalHeadroom = 0.81f,
            thermalThresholds = emptyMap()
        )

        assertEquals(8, decision.maximumAllowedWorkers)
        assertEquals(8, decision.workerCount)
    }

    @Test fun moderateAndSevereThermalStatesRemainConservative() {
        val thresholds = mapOf(1 to 0.80f, 2 to 0.90f, 3 to 1.00f)
        assertEquals(4, CoreMiningThermalPolicy.evaluate(8, 2, 0.85f, thresholds).workerCount)
        assertEquals(0, CoreMiningThermalPolicy.evaluate(8, 3, 0.50f, thresholds).workerCount)
    }

    @Test fun unavailableThermalStatusAndHeadroomFailSafeToOneWorker() {
        val decision = CoreMiningThermalPolicy.evaluate(
            configuredWorkers = 8,
            thermalStatus = ThermalWorkerPolicy.UNKNOWN,
            thermalHeadroom = Float.NaN,
            thermalThresholds = emptyMap()
        )
        assertEquals(1, decision.maximumAllowedWorkers)
        assertEquals(1, decision.workerCount)
    }
}
