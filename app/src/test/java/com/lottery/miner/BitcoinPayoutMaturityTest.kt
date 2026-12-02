package com.lottery.miner

import org.junit.Assert.*
import org.junit.Test

class BitcoinPayoutMaturityTest {
    @Test fun coinbaseIsImmatureThroughOneHundredConfirmations() {
        assertFalse(BitcoinPayoutMaturity.isSpendable(0))
        assertFalse(BitcoinPayoutMaturity.isSpendable(1))
        assertFalse(BitcoinPayoutMaturity.isSpendable(99))
        assertFalse(BitcoinPayoutMaturity.isSpendable(100))
        assertEquals(101, BitcoinPayoutMaturity.remainingConfirmations(0))
        assertEquals(2, BitcoinPayoutMaturity.remainingConfirmations(99))
        assertEquals(1, BitcoinPayoutMaturity.remainingConfirmations(100))
    }

    @Test fun coinbaseBecomesSpendableAfterOneHundredNewBlocks() {
        assertFalse(BitcoinPayoutMaturity.isSpendable(99))
        assertFalse(BitcoinPayoutMaturity.isSpendable(100))
        assertTrue(BitcoinPayoutMaturity.isSpendable(101))
        assertEquals(1, BitcoinPayoutMaturity.remainingConfirmations(100))
        assertEquals(0, BitcoinPayoutMaturity.remainingConfirmations(101))
        assertEquals(0, BitcoinPayoutMaturity.remainingConfirmations(120))
    }

    @Test fun confirmationCountIncludesTheContainingBlock() {
        assertEquals(1, BitcoinPayoutMaturity.confirmations(900_000, 900_000))
        assertEquals(99, BitcoinPayoutMaturity.confirmations(900_000, 900_098))
        assertEquals(100, BitcoinPayoutMaturity.confirmations(900_000, 900_099))
        assertEquals(101, BitcoinPayoutMaturity.confirmations(900_000, 900_100))
        assertEquals(0, BitcoinPayoutMaturity.confirmations(900_001, 900_000))
    }
}
