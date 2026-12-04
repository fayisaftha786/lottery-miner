package com.lottery.miner

import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RegtestMainnetSeparationTest {
    private val payout = "1BoatSLRHtKNngkdXEeobR76b53LETtpyT"

    @Test fun regtestBuilderAcceptsEasyRegtestTargetButMainnetBuilderRejectsIt() {
        val regtest = BitcoinCoinbaseTemplate.buildForRegtestIntegrationTests(
            height = 1L,
            previousHashInternal = ByteArray(32),
            version = 0x20000000L,
            timestamp = 1_800_000_000L,
            bits = 0x207fffffL,
            payoutAddress = payout,
            extraNonce = byteArrayOf(1, 2, 3, 4)
        )
        assertTrue(regtest.target > BitcoinHeader.compactToTarget(0x1d00ffffL))
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinCoinbaseTemplate.build(
                height = 1L,
                previousHashInternal = ByteArray(32),
                version = 0x20000000L,
                timestamp = 1_800_000_000L,
                bits = 0x207fffffL,
                payoutAddress = payout,
                extraNonce = byteArrayOf(1, 2, 3, 4)
            )
        }
    }
}
