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
        assertEquals(4, ThermalWorkerPolicy.evaluate(8, 8, ThermalWorkerPolicy.UNKNOWN, 0.70f).workerCount)
    }
    @Test fun hotHeadroomPauses() {
        assertEquals(0, ThermalWorkerPolicy.evaluate(8, 8, ThermalWorkerPolicy.UNKNOWN, 0.90f).workerCount)
    }
    @Test fun missingThermalApiIsReported() {
        assertEquals("NOT AVAILABLE", ThermalWorkerPolicy.label(null))
    }
}
