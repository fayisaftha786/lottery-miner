package com.lottery.miner

import java.math.BigInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkHashrateEstimatorTest {
    @Test
    fun difficultyOneTargetGivesDifficultyOne() {
        val d = NetworkHashrateEstimator.difficultyFromTarget(NetworkHashrateEstimator.DIFFICULTY_ONE_TARGET)!!
        assertEquals(1.0, d, 1e-9)
    }

    @Test
    fun impliedHashrateUsesTwoToThe32OverTenMinutes() {
        assertEquals(4_294_967_296.0 / 600.0, NetworkHashrateEstimator.impliedNetworkHashrate(1.0), 1e-3)
    }

    @Test
    fun targetAndDifficultyPathsAgree() {
        val target = NetworkHashrateEstimator.DIFFICULTY_ONE_TARGET.divide(BigInteger.valueOf(1_000_000L))
        val viaTarget = NetworkHashrateEstimator.impliedNetworkHashrateFromTarget(target)!!
        val viaDifficulty = NetworkHashrateEstimator.impliedNetworkHashrate(
            NetworkHashrateEstimator.difficultyFromTarget(target)!!
        )
        assertEquals(viaDifficulty, viaTarget, viaDifficulty * 1e-12)
    }

    @Test
    fun invalidInputsReturnNullInsteadOfNumbers() {
        assertNull(NetworkHashrateEstimator.difficultyFromTarget(null))
        assertNull(NetworkHashrateEstimator.difficultyFromTarget(BigInteger.ZERO))
        assertNull(NetworkHashrateEstimator.difficultyFromTarget(BigInteger.valueOf(-5)))
        assertNull(NetworkHashrateEstimator.deviceSharePercent(0.0, 1e9))
        assertNull(NetworkHashrateEstimator.deviceSharePercent(Double.NaN, 1e9))
        assertNull(NetworkHashrateEstimator.deviceSharePercent(1e6, null))
        assertNull(NetworkHashrateEstimator.deviceSharePercent(1e6, 0.0))
        assertNull(NetworkHashrateEstimator.expectedBlocksPerDay(1e6, null))
        assertThrows(IllegalArgumentException::class.java) { NetworkHashrateEstimator.impliedNetworkHashrate(0.0) }
    }

    @Test
    fun shareIsPercentAndBlocksPerDayIsConsistentWithIt() {
        val share = NetworkHashrateEstimator.deviceSharePercent(1e6, 1e12)!!
        assertEquals(1e-4, share, 1e-12)
        val blocks = NetworkHashrateEstimator.expectedBlocksPerDay(1e6, 1e12)!!
        assertEquals(share / 100.0 * 144.0, blocks, 1e-15)
    }

    @Test
    fun deviceAndNetworkLabelsAreDistinctAndExplicit() {
        assertNotEquals(NetworkHashrateEstimator.LABEL_DEVICE_HASHRATE, NetworkHashrateEstimator.LABEL_NETWORK_FROM_TARGET)
        assertTrue(NetworkHashrateEstimator.LABEL_NETWORK_FROM_TARGET.contains("not a direct measurement"))
        assertTrue(NetworkHashrateEstimator.LABEL_DEVICE_HASHRATE.contains("measured by this phone"))
    }

    @Test
    fun shareFormatKeepsTinyValuesVisible() {
        assertEquals("1.0000e-10%", NetworkHashrateEstimator.formatSharePercent(1e-10))
    }
}
