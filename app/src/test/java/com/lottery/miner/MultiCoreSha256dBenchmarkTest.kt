package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MultiCoreSha256dBenchmarkTest {
    private fun row(workers: Int, rate: Double) =
        MultiCoreSha256dBenchmark.WorkerResult(
            workers = workers,
            hashes = (rate * 2.0).toLong(),
            elapsedMillis = 2_000L,
            hashesPerSecond = rate
        )

    @Test
    fun choosesFewestWorkersWithinThreePercentOfFastestRate() {
        val selected = MultiCoreSha256dBenchmark.recommendWorkerCount(
            listOf(
                row(1, 8_000_000.0),
                row(2, 15_000_000.0),
                row(3, 22_000_000.0),
                row(4, 29_200_000.0),
                row(5, 29_500_000.0),
                row(6, 29_700_000.0),
                row(7, 29_800_000.0),
                row(8, 29_900_000.0)
            )
        )
        assertEquals(4, selected.workers)
        assertEquals(29_200_000.0, selected.hashesPerSecond, 0.0)
    }

    @Test
    fun selectsEightWorkersWhenTheirGainIsMaterial() {
        val selected = MultiCoreSha256dBenchmark.recommendWorkerCount(
            listOf(row(1, 8_000_000.0), row(2, 14_000_000.0), row(4, 22_000_000.0), row(8, 30_000_000.0))
        )
        assertEquals(8, selected.workers)
    }

    @Test
    fun rejectsMissingOrInvalidMeasurements() {
        assertThrows(IllegalArgumentException::class.java) {
            MultiCoreSha256dBenchmark.recommendWorkerCount(emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            MultiCoreSha256dBenchmark.recommendWorkerCount(listOf(row(1, Double.NaN)))
        }
    }
}


class MultiCoreBenchmarkSafetyPolicyTest {
    @Test fun oemLightThresholdCapsBenchmarkAtSameLimitAsLiveMining() {
        val limit = MultiCoreBenchmarkSafetyPolicy.maximumAllowedWorkers(
            configuredWorkers = 8,
            batteryPercent = 100,
            batteryTemperatureC = 33.4,
            configuredTemperatureLimitC = 42.0,
            thermalStatus = 1,
            thermalHeadroom = 0.84f,
            thermalThresholds = mapOf(1 to 0.80f, 2 to 0.90f, 3 to 1.00f)
        )

        assertEquals(6, limit)
        assertEquals(true, MultiCoreBenchmarkSafetyPolicy.allowsWorkerStage(6, limit))
        assertEquals(false, MultiCoreBenchmarkSafetyPolicy.allowsWorkerStage(7, limit))
        assertEquals(false, MultiCoreBenchmarkSafetyPolicy.allowsWorkerStage(8, limit))
    }

    @Test fun liveThermalIncreaseStopsAStageAboveTheNewCap() {
        val limit = MultiCoreBenchmarkSafetyPolicy.maximumAllowedWorkers(
            configuredWorkers = 8,
            batteryPercent = 100,
            batteryTemperatureC = 33.4,
            configuredTemperatureLimitC = 42.0,
            thermalStatus = 1,
            thermalHeadroom = 0.95f,
            thermalThresholds = mapOf(1 to 0.80f, 2 to 0.90f, 3 to 1.00f)
        )

        assertEquals(0, limit) // Existing benchmark policy stops at the MODERATE forecast.
        assertEquals(false, MultiCoreBenchmarkSafetyPolicy.allowsWorkerStage(6, limit))
    }

    @Test fun lowBatteryUnknownBatteryOrHotDeviceFailClosed() {
        fun limit(battery: Int?, temperature: Double?) =
            MultiCoreBenchmarkSafetyPolicy.maximumAllowedWorkers(
                configuredWorkers = 8,
                batteryPercent = battery,
                batteryTemperatureC = temperature,
                configuredTemperatureLimitC = 42.0,
                thermalStatus = 1,
                thermalHeadroom = 0.30f,
                thermalThresholds = emptyMap()
            )

        assertEquals(0, limit(null, 33.0))
        assertEquals(0, limit(24, 33.0))
        assertEquals(0, limit(100, 42.0))
        assertEquals(8, limit(100, 33.0))
    }

    @Test fun stageGuardRejectsOutOfRangeAndOverLimitWorkerCounts() {
        assertEquals(false, MultiCoreBenchmarkSafetyPolicy.allowsWorkerStage(0, 6))
        assertEquals(false, MultiCoreBenchmarkSafetyPolicy.allowsWorkerStage(7, 6))
        assertEquals(false, MultiCoreBenchmarkSafetyPolicy.allowsWorkerStage(1, 9))
        assertEquals(true, MultiCoreBenchmarkSafetyPolicy.allowsWorkerStage(6, 6))
    }
}
