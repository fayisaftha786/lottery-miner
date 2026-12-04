package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BitcoinHeaderAnnouncementValidationTest {
    @Test
    fun duplicateCurrentTipAnnouncementDoesNotAdvanceOrMutateSelectedChain() {
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        val before = chain.tip()

        val announced = chain.validateHeaderAnnouncement(
            listOf(genesisHeader()),
            before.timestamp + 10_000L
        )

        assertEquals(before.height, announced.height)
        assertEquals(before.hashDisplay, announced.hashDisplay)
        assertEquals(before.height, chain.tip().height)
        assertEquals(before.hashDisplay, chain.tip().hashDisplay)
    }

    @Test
    fun invalidDirectExtensionIsRejectedWithoutMutatingSelectedChain() {
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        val before = chain.tip()
        val invalid = ByteArray(80)
        invalid[0] = 1
        before.hashInternal.copyInto(invalid, destinationOffset = 4)
        val timestamp = before.timestamp + 1L
        repeat(4) { index ->
            invalid[68 + index] = ((timestamp ushr (8 * index)) and 0xffL).toByte()
        }
        // A zero nBits field is deterministically invalid; the header is otherwise
        // shaped as a direct child of the selected Mainnet genesis header.
        assertThrows(IllegalArgumentException::class.java) {
            chain.validateHeaderAnnouncement(listOf(invalid), timestamp + 10_000L)
        }

        assertEquals(before.height, chain.tip().height)
        assertEquals(before.hashDisplay, chain.tip().hashDisplay)
        assertTrue(before.cumulativeChainWork == chain.tip().cumulativeChainWork)
    }

    @Test
    fun unrelatedBranchStillRequestsExplicitReorganizationHandling() {
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        val unrelated = ByteArray(80)

        assertThrows(CompetingHeaderBranchException::class.java) {
            chain.validateHeaderAnnouncement(listOf(unrelated), chain.tip().timestamp + 10_000L)
        }

        assertEquals(0L, chain.tip().height)
    }

    private fun genesisHeader(): ByteArray = (
        "01000000" +
            "0000000000000000000000000000000000000000000000000000000000000000" +
            "3ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4a" +
            "29ab5f49ffff001d1dac2b7c"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
