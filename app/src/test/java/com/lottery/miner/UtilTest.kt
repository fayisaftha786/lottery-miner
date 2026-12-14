package com.lottery.miner

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UtilTest {
    @Test fun configuredTrustWalletPayoutAddressIsValidBitcoinMainnetAddress() {
        assertTrue(Util.isValidBitcoinAddress(MinerDefaults.DEFAULT_PAYOUT_ADDRESS))
        assertEquals("bc1qe4xhqarfw9tqaxaad3cx6ayl0r93ehyqf5uses", MinerDefaults.DEFAULT_PAYOUT_ADDRESS)
    }

    @Test fun acceptsKnownMainnetTaprootAddressFromBip350() {
        val taproot = "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0"
        assertTrue(Util.isValidBitcoinAddress(taproot))
        assertTrue(Util.isValidBitcoinPayoutAddress(taproot))
    }

    @Test fun rejectsUnknownWitnessVersionsAsPayoutDestinations() {
        // Valid Bech32m encodings from BIP350, but the app does not yet
        // support safe wallet-spend templates for witness v2 or v16.
        val futureWitnessAddresses = listOf(
            "bc1zw508d6qejxtdg4y5r3zarvaryvaxxpcs",
            "BC1SW50QGDZ25J"
        )
        futureWitnessAddresses.forEach { address ->
            assertFalse("must reject $address", Util.isValidBitcoinPayoutAddress(address))
        }
    }

    @Test fun rejectsNonTaprootV1WitnessProgramLength() {
        // BIP350-valid v1/40-byte program; Taproot requires a 32-byte program.
        val unsupportedV1 = "bc1pw508d6qejxtdg4y5r3zarvary0c5xw7kw508d6qejxtdg4y5r3zarvary0c5xw7kt5nd6y"
        assertFalse(Util.isValidBitcoinPayoutAddress(unsupportedV1))
    }

    @Test fun directP2pRequiresBareWalletAddressButLegacyStratumMayUseWorkerSuffix() {
        val bare = MinerDefaults.DEFAULT_PAYOUT_ADDRESS
        val workerAddress = "$bare.worker1"

        assertTrue(Util.isValidBitcoinAddress(workerAddress))
        assertTrue(Util.isValidBitcoinPayoutAddress(bare))
        org.junit.Assert.assertFalse(Util.isValidBitcoinPayoutAddress(workerAddress))
    }

    @Test fun difficultyOneProducesPositiveTarget() {
        val target = Util.difficultyToTarget(1.0)
        assertTrue(target.any { it.toInt() != 0 })
    }

    @Test fun stagesDifficultyUntilNextJobAndResetClearsIt() {
        val targets = PoolDifficultyTargets(initialDifficulty = 2.0)
        targets.stage(4.0)
        assertEquals(2.0, targets.activeDifficulty(), 0.0)
        assertArrayEquals(Util.difficultyToTarget(2.0), targets.activeTarget())

        assertArrayEquals(Util.difficultyToTarget(4.0), targets.activateForNextJob())
        assertEquals(4.0, targets.activeDifficulty(), 0.0)

        targets.stage(8.0)
        targets.reset()
        assertEquals(1.0, targets.activeDifficulty(), 0.0)
        assertArrayEquals(Util.difficultyToTarget(1.0), targets.activeTarget())
        assertArrayEquals(Util.difficultyToTarget(1.0), targets.activateForNextJob())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDifficultyThatRoundsTargetToZero() {
        Util.difficultyToTarget(Double.MAX_VALUE)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsCompactTargetThatRoundsToZero() {
        Util.nbitsToTarget("01000001")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNegativeCompactTarget() {
        Util.nbitsToTarget("1d80ffff")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsTargetAboveBitcoinMainnetPowLimit() {
        Util.nbitsToTarget("207fffff")
    }
}
