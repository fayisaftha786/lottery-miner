package com.lottery.miner

import org.junit.Assert.*
import org.junit.Test

class BitcoinMainnetHeaderChainTest {
    private val payout = "bc1qe4xhqarfw9tqaxaad3cx6ayl0r93ehyqf5uses"

    @Test fun startsFromTheVerifiedMainnetGenesisCheckpoint() {
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        val tip = chain.tip()
        assertEquals(0L, tip.height)
        assertEquals(
            "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f",
            tip.hashDisplay
        )
        assertEquals(0x1d00ffffL, tip.bits)
        assertTrue(tip.cumulativeChainWork.signum() > 0)
    }

    @Test fun doesNotCreateCandidateUntilHeaderSyncMovesPastGenesis() {
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        assertThrows(IllegalArgumentException::class.java) {
            chain.buildCoinbaseCandidate(payout, byteArrayOf(1, 2), 1_800_000_000L)
        }
    }

    @Test fun returnsDefensiveCopyOfTipHash() {
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        val first = chain.tip()
        first.hashInternal.fill(0)
        val second = chain.tip()
        assertEquals(
            "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f",
            second.hashDisplay
        )
        assertFalse(second.hashInternal.all { it == 0.toByte() })
    }
}


class BitcoinMainnetHeaderAnnouncementMergeTest {
    private val genesisRaw = (
        "01000000" +
        "0000000000000000000000000000000000000000000000000000000000000000" +
        "3ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4a" +
        "29ab5f49ffff001d1dac2b7c"
    ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun duplicateAnnouncementOfCurrentTipProducesEmptyExtension() {
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        assertTrue(chain.trimHeadersThroughCurrentTip(listOf(genesisRaw)).isEmpty())
    }

    @Test fun overlappingAnnouncementDropsPrefixThroughKnownTip() {
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        val next = ByteArray(80)
        System.arraycopy(chain.tip().hashInternal, 0, next, 4, 32)

        val extension = chain.trimHeadersThroughCurrentTip(listOf(genesisRaw, next))

        assertEquals(1, extension.size)
        assertArrayEquals(next, extension.single())
    }

    @Test fun directExtensionFromCurrentTipIsKept() {
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        val next = ByteArray(80)
        System.arraycopy(chain.tip().hashInternal, 0, next, 4, 32)

        val extension = chain.trimHeadersThroughCurrentTip(listOf(next))
        assertEquals(1, extension.size)
        assertArrayEquals(next, extension.single())
    }

    @Test fun competingBranchIsNotSilentlyAccepted() {
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        val forkHeader = ByteArray(80)

        org.junit.Assert.assertThrows(CompetingHeaderBranchException::class.java) {
            chain.trimHeadersThroughCurrentTip(listOf(forkHeader))
        }
    }
}
