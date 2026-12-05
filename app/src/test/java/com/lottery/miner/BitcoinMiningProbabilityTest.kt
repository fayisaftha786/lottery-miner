package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

class BitcoinMiningProbabilityTest {
    private val difficultyOneTarget = BitcoinHeader.compactToTarget(0x1d00ffffL)

    @Test fun difficultyOneExpectedWorkIsApproximatelyFourBillionHashes() {
        val expected = BitcoinMiningProbability.expectedHashes(difficultyOneTarget).toDouble()
        // Exact inclusive-target formula: 2^256 / (0x00000000FFFF... + 1).
        assertEquals(4_295_032_833.000015, expected, 0.01)
    }

    @Test fun expectedIntervalHasAboutSixtyThreePercentChanceByOneMeanInterval() {
        val expectedHashes = BitcoinMiningProbability.expectedHashes(difficultyOneTarget).toDouble()
        val probability = BitcoinMiningProbability.probabilityWithinHashes(
            difficultyOneTarget, expectedHashes
        )
        assertEquals(1.0 - Math.exp(-1.0), probability, 1e-8)
    }

    @Test fun probabilityIncreasesWithHashrateAndTime() {
        val slow = BitcoinMiningProbability.probabilityWithinSeconds(
            difficultyOneTarget, 1_000_000.0, 3_600.0
        )
        val fast = BitcoinMiningProbability.probabilityWithinSeconds(
            difficultyOneTarget, 2_000_000.0, 3_600.0
        )
        val longer = BitcoinMiningProbability.probabilityWithinSeconds(
            difficultyOneTarget, 1_000_000.0, 7_200.0
        )
        assertTrue(fast > slow)
        assertTrue(longer > slow)
        assertTrue(slow > 0.0)
    }

    @Test fun expectedSecondsUsesMeasuredHashesPerSecond() {
        val oneHashPerSecond = BitcoinMiningProbability.expectedSeconds(
            difficultyOneTarget, 1.0
        )
        val twoHashesPerSecond = BitcoinMiningProbability.expectedSeconds(
            difficultyOneTarget, 2.0
        )
        assertEquals(oneHashPerSecond / 2.0, twoHashesPerSecond, 1e-6)
    }

    @Test fun zeroWindowHasZeroChanceAndInfiniteAttemptsApproachCertainty() {
        assertEquals(0.0, BitcoinMiningProbability.probabilityWithinSeconds(
            difficultyOneTarget, 1_000_000.0, 0.0
        ), 0.0)
        assertEquals(1.0, BitcoinMiningProbability.probabilityWithinHashes(
            difficultyOneTarget, Double.POSITIVE_INFINITY
        ), 0.0)
    }

    @Test fun rejectsInvalidTargetsAndRates() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinMiningProbability.expectedHashes(BigInteger.ZERO)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinMiningProbability.expectedSeconds(difficultyOneTarget, 0.0)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinMiningProbability.probabilityWithinSeconds(difficultyOneTarget, 1.0, -1.0)
        }
    }

    @Test fun rejectsNaNHashCountsAndTargetsAboveMainnetPowLimit() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinMiningProbability.probabilityWithinHashes(difficultyOneTarget, Double.NaN)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinMiningProbability.expectedHashes(difficultyOneTarget.shiftLeft(1))
        }
    }

    @Test fun probabilityIsBoundedAndMonotonicAtLargeFiniteWork() {
        val pSmall = BitcoinMiningProbability.probabilityWithinHashes(
            difficultyOneTarget, 1.0e12
        )
        val pLarge = BitcoinMiningProbability.probabilityWithinHashes(
            difficultyOneTarget, 1.0e15
        )
        assertTrue(pSmall in 0.0..1.0)
        assertTrue(pLarge in 0.0..1.0)
        assertTrue(pLarge >= pSmall)
    }


    @Test fun rejectsNonFiniteRateAndTimeInputs() {
        for (rate in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                BitcoinMiningProbability.expectedSeconds(difficultyOneTarget, rate)
            }
        }
        for (seconds in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                BitcoinMiningProbability.probabilityWithinSeconds(
                    difficultyOneTarget, 1.0, seconds
                )
            }
        }
    }

    @Test fun intervalFormatterHandlesNonFiniteAndInvalidValuesSafely() {
        assertEquals("N/A", BitcoinMiningProbability.formatExpectedInterval(Double.NaN))
        assertEquals("N/A", BitcoinMiningProbability.formatExpectedInterval(0.0))
        assertEquals("beyond numeric range",
            BitcoinMiningProbability.formatExpectedInterval(Double.POSITIVE_INFINITY))
    }

}
