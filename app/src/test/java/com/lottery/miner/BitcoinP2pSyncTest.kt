package com.lottery.miner

import org.junit.Assert.*
import org.junit.Test

class BitcoinP2pSyncTest {
    private val genesisHeader = hex(
        "01000000" + "00".repeat(32) +
            "3ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4a" +
            "29ab5f49ffff001d1dac2b7c"
    )

    @Test fun getHeadersSerializesVersionLocatorAndStopHash() {
        val locator = ByteArray(32) { it.toByte() }
        val stop = ByteArray(32) { (255 - it).toByte() }
        val payload = BitcoinP2pSync.buildGetHeaders(listOf(locator), stop)
        assertEquals(69, payload.size)
        assertEquals(0x80, payload[0].toInt() and 0xff)
        assertEquals(0x11, payload[1].toInt() and 0xff)
        assertEquals(1, payload[4].toInt() and 0xff)
        assertArrayEquals(locator, payload.copyOfRange(5, 37))
        assertArrayEquals(stop, payload.copyOfRange(37, 69))
    }

    @Test fun parsesGetHeadersLocatorAndStopHash() {
        val locatorA = ByteArray(32) { it.toByte() }
        val locatorB = ByteArray(32) { (255 - it).toByte() }
        val stop = ByteArray(32) { (it * 3).toByte() }
        val parsed = BitcoinP2pSync.parseGetHeadersRequest(
            BitcoinP2pSync.buildGetHeaders(listOf(locatorA, locatorB), stop)
        )
        assertEquals(BitcoinP2pSync.PROTOCOL_VERSION.toLong(), parsed.protocolVersion)
        assertEquals(2, parsed.locatorHashesInternal.size)
        assertArrayEquals(locatorA, parsed.locatorHashesInternal[0])
        assertArrayEquals(locatorB, parsed.locatorHashesInternal[1])
        assertArrayEquals(stop, parsed.stopHashInternal)
    }

    @Test fun buildsAndParsesHeadersResponseWithZeroTransactionCount() {
        val response = BitcoinP2pSync.buildHeaders(listOf(genesisHeader))
        val parsed = BitcoinP2pSync.parseHeaders(response)
        assertEquals(1, parsed.size)
        assertArrayEquals(genesisHeader, parsed.single())
        assertArrayEquals(byteArrayOf(0), BitcoinP2pSync.buildHeaders(emptyList()))
    }

    @Test fun parsesEmptyGetHeadersLocatorWithoutReadingPastStopHash() {
        val payload = ByteArray(4) + byteArrayOf(0) + ByteArray(32)
        val parsed = BitcoinP2pSync.parseGetHeadersRequest(payload)
        assertTrue(parsed.locatorHashesInternal.isEmpty())
        assertArrayEquals(ByteArray(32), parsed.stopHashInternal)
    }

    @Test fun rejectsMalformedGetHeadersPayload() {
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pSync.parseGetHeadersRequest(byteArrayOf(1, 2, 3))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pSync.parseGetHeadersRequest(ByteArray(36))
        }
    }

    @Test fun parsesGenesisHeaderWithZeroTransactionCount() {
        val payload = byteArrayOf(1) + genesisHeader + byteArrayOf(0)
        val headers = BitcoinP2pSync.parseHeaders(payload)
        assertEquals(1, headers.size)
        assertArrayEquals(genesisHeader, headers.single())
    }

    @Test fun acceptsEmptyHeadersResponse() {
        assertTrue(BitcoinP2pSync.parseHeaders(byteArrayOf(0)).isEmpty())
    }

    @Test fun rejectsHeaderEntriesWithTransactionsOrTrailingBytes() {
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pSync.parseHeaders(byteArrayOf(1) + genesisHeader + byteArrayOf(1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pSync.parseHeaders(byteArrayOf(0, 0))
        }
    }

    @Test fun rejectsMoreThanTwoThousandHeadersBeforeAllocating() {
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pSync.parseHeaders(byteArrayOf(0xfd.toByte(), 0xd1.toByte(), 0x07))
        }
    }

    @Test fun blockGetDataUsesInventoryTypeTwo() {
        val hash = ByteArray(32) { it.toByte() }
        val payload = BitcoinP2pSync.buildGetDataForBlock(hash)
        assertEquals(37, payload.size)
        assertEquals(1, payload[0].toInt())
        assertEquals(2, payload[1].toInt())
        assertEquals(0, payload[2].toInt())
        assertArrayEquals(hash, payload.copyOfRange(5, 37))
    }

    @Test fun shortHeadersBatchEndsSyncAndFullBatchRequestsAnotherRound() {
        assertFalse(BitcoinP2pHeaderSynchronizer.shouldRequestMoreHeaders(0))
        assertFalse(BitcoinP2pHeaderSynchronizer.shouldRequestMoreHeaders(1))
        assertFalse(BitcoinP2pHeaderSynchronizer.shouldRequestMoreHeaders(1_999))
        assertTrue(BitcoinP2pHeaderSynchronizer.shouldRequestMoreHeaders(2_000))
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pHeaderSynchronizer.shouldRequestMoreHeaders(2_001)
        }
    }


    @Test fun shortSelectedTipEchoMayCompleteWithoutNewHeaders() {
        BitcoinP2pHeaderSynchronizer.requireHeaderSyncProgress(
            receivedHeaderCount = 1,
            continuationHeaderCount = 0
        )
        BitcoinP2pHeaderSynchronizer.requireHeaderSyncProgress(
            receivedHeaderCount = 1_999,
            continuationHeaderCount = 0
        )
    }

    @Test fun fullHeaderBatchMustAdvanceSelectedChain() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pHeaderSynchronizer.requireHeaderSyncProgress(
                receivedHeaderCount = 2_000,
                continuationHeaderCount = 0
            )
        }
        BitcoinP2pHeaderSynchronizer.requireHeaderSyncProgress(
            receivedHeaderCount = 2_000,
            continuationHeaderCount = 1
        )
    }

    @Test fun forkCopyPreservesValidatedGenesisCheckpoint() {
        val original = BitcoinMainnetHeaderChain.fromGenesis()
        val copy = original.forkCopy()
        assertEquals(original.tip().height, copy.tip().height)
        assertEquals(original.tip().hashDisplay, copy.tip().hashDisplay)
        assertEquals(original.tip().cumulativeChainWork, copy.tip().cumulativeChainWork)
    }

    @Test fun genesisLocatorContainsOnlyTheCompiledMainnetGenesisHash() {
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        val locator = chain.locatorHashes()
        assertEquals(1, locator.size)
        assertArrayEquals(chain.tip().hashInternal, locator.single())
    }

    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}


class BitcoinP2pSelectedTipProofLocatorTest {
    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun emptyHeadersCannotBeCountedAsSelectedTipProof() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pHeaderSynchronizer.requireSelectedTipResponse(979_091L, emptyList())
        }
    }

    @Test fun emptyGenesisResponseIsAlsoRejected() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pHeaderSynchronizer.requireSelectedTipResponse(0L, emptyList())
        }
    }

    @Test fun genesisProofLocatorUsesGenesisAsItsParentCheckpoint() {
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        val locator = BitcoinP2pHeaderSynchronizer.selectedTipProofLocator(chain)

        assertEquals(1, locator.size)
        assertArrayEquals(chain.tip().hashInternal, locator.single())
        BitcoinP2pHeaderSynchronizer.requireSelectedTipProofLocator(chain, locator)
    }

    @Test fun synchronizerRejectsAnythingOtherThanTheExactProofLocator() {
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pHeaderSynchronizer.requireSelectedTipProofLocator(chain, listOf(ByteArray(32)))
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pHeaderSynchronizer.requireSelectedTipProofLocator(chain, emptyList())
        }
    }

    @Test fun selectedTipEchoIsTrimmedBeforeAppendingNewHeaders() {
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        val genesis = hex(
            "01000000" + "00".repeat(32) +
                "3ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4a" +
                "29ab5f49ffff001d1dac2b7c"
        )

        val continuation = chain.trimHeadersThroughCurrentTip(listOf(genesis))

        assertTrue(continuation.isEmpty())
        assertEquals(0L, chain.tip().height)
    }
}
