package com.lottery.miner

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BitcoinHeaderStoreTest {
    private fun tempFile(): File =
        Files.createTempDirectory("lottery-miner-header-store").resolve("mainnet-headers.dat").toFile()

    @Test fun emptyStoreStartsAtTheCompiledMainnetGenesis() {
        val file = tempFile()
        val chain = BitcoinHeaderStore(file).loadChain(1_800_000_000L)
        assertEquals(0L, chain.tip().height)
        assertEquals(
            "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f",
            chain.tip().hashDisplay
        )
        assertFalse(file.exists())
    }

    @Test fun repairsOnlyAnIncompleteTrailingRecord() {
        val file = tempFile()
        file.writeBytes(ByteArray(23) { it.toByte() })

        val chain = BitcoinHeaderStore(file).loadChain(1_800_000_000L)

        assertEquals(0L, chain.tip().height)
        assertEquals(0L, file.length())
    }

    @Test fun batchWriterRequiresExactEightyByteHeaders() {
        val store = BitcoinHeaderStore(tempFile())
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            store.appendValidatedBatch(listOf(ByteArray(79)))
        }
        assertEquals(0L, store.storedHeight())
    }

    @Test fun validatedBatchIsWrittenAsExactHeaderRecords() {
        val file = tempFile()
        val store = BitcoinHeaderStore(file)
        val record = ByteArray(80) { (it * 3).toByte() }

        store.appendValidatedBatch(listOf(record))

        assertEquals(1L, store.storedHeight())
        assertArrayEquals(record, file.readBytes())
    }

    @Test fun invalidConsensusBatchCannotAdvanceChainOrReachDurableStore() {
        val file = tempFile()
        val store = BitcoinHeaderStore(file)
        val chain = BitcoinMainnetHeaderChain.fromGenesis()

        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            chain.appendHeaders(
                listOf(ByteArray(80)),
                1_800_000_000L
            ) { batch -> store.appendValidatedBatch(batch) }
        }

        assertEquals(0L, chain.tip().height)
        assertEquals(0L, store.storedHeight())
        assertFalse(file.exists())
    }

    @Test fun storedHeightRefusesToTreatPartialRecordAsCommitted() {
        val file = tempFile()
        file.writeBytes(ByteArray(5))
        val store = BitcoinHeaderStore(file)

        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            store.storedHeight()
        }
    }
}
