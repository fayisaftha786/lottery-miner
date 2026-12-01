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
