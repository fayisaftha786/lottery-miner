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

    @Test fun validatedSnapshotCanBeReusedOnlyWhileTheJournalIdentityIsUnchanged() {
        val file = tempFile()
        val store = BitcoinHeaderStore(file)
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        val snapshot = store.captureValidatedSnapshot(chain)!!

        assertTrue(store.matchesValidatedSnapshot(snapshot, chain))

        // A durable journal change invalidates the process-local cache, even if
        // its contents have not yet been replayed into a new chain object.
        file.writeBytes(ByteArray(BitcoinHeaderStore.HEADER_BYTES))
        assertFalse(store.matchesValidatedSnapshot(snapshot, chain))
    }

    @Test fun sameSizeJournalRewriteInvalidatesSnapshotEvenWhenTimestampIsRestored() {
        val file = tempFile()
        assertTrue(file.createNewFile())
        val store = BitcoinHeaderStore(file)
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        val snapshot = store.captureValidatedSnapshot(chain)!!
        val originalTimestamp = snapshot.modifiedAtMillis

        // Mutate through the store, then simulate an out-of-band same-size rewrite
        // that restores filesystem metadata. The in-process generation must catch it.
        store.appendValidatedBatch(listOf(ByteArray(BitcoinHeaderStore.HEADER_BYTES)))
        java.io.RandomAccessFile(file, "rw").use { it.setLength(0L) }
        assertTrue(file.setLastModified(originalTimestamp))

        assertFalse(store.matchesValidatedSnapshot(snapshot, chain))
    }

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

    @Test fun startupHeightCheckDoesNotBlockRepairOfAnIncompleteTrailingRecord() {
        val file = tempFile()
        file.writeBytes(ByteArray(23) { it.toByte() })
        val store = BitcoinHeaderStore(file)

        // This mirrors synchronizeIndependentPeers(): startup checks the record
        // count before loadChain() gets the chance to repair the partial tail.
        assertEquals(0L, store.storedHeight())

        val chain = store.loadChain(1_800_000_000L)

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

    @Test fun storedHeightCountsOnlyCompleteRecordsWhenTailIsPartial() {
        val file = tempFile()
        file.writeBytes(ByteArray(85))
        val store = BitcoinHeaderStore(file)

        assertEquals(1L, store.storedHeight())

        // A subsequent replay discards only the incomplete tail. The complete
        // record is still subjected to full consensus validation and will fail
        // closed here because these test bytes are not a valid Mainnet header.
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            store.loadChain(1_800_000_000L)
        }
        assertEquals(85L, file.length())
    }
}


class BitcoinHeaderStorePrefixTest {
    private fun tempFile(name: String): File =
        Files.createTempDirectory("lottery-header-prefix").resolve(name).toFile()

    @Test fun recognizesExactJournalPrefix() {
        val prefix = BitcoinHeaderStore(tempFile("prefix.dat"))
        val longer = BitcoinHeaderStore(tempFile("longer.dat"))
        val first = ByteArray(80) { it.toByte() }
        val second = ByteArray(80) { (it + 1).toByte() }

        prefix.appendValidatedBatch(listOf(first))
        longer.appendValidatedBatch(listOf(first, second))

        assertTrue(prefix.isPrefixOf(longer))
        assertFalse(longer.isPrefixOf(prefix))
    }

    @Test fun rejectsJournalsThatDivergeAtAnyHeader() {
        val left = BitcoinHeaderStore(tempFile("left.dat"))
        val right = BitcoinHeaderStore(tempFile("right.dat"))

        left.appendValidatedBatch(listOf(ByteArray(80) { 1 }))
        right.appendValidatedBatch(listOf(ByteArray(80) { 2 }))

        assertFalse(left.isPrefixOf(right))
        assertFalse(right.isPrefixOf(left))
    }

    @Test fun emptyGenesisOnlyJournalIsPrefixOfEveryValidJournal() {
        val empty = BitcoinHeaderStore(tempFile("empty.dat"))
        val populated = BitcoinHeaderStore(tempFile("populated.dat"))
        populated.appendValidatedBatch(listOf(ByteArray(80) { it.toByte() }))

        assertTrue(empty.isPrefixOf(populated))
        assertTrue(empty.isPrefixOf(empty))
    }
}


class BitcoinHeaderStoreLocatorTest {
    private fun tempFile(): File =
        Files.createTempDirectory("lottery-header-locator").resolve("headers.dat").toFile()

    @Test fun locatorHeightSequenceUsesDenseRecentAncestorsThenExponentialSteps() {
        assertEquals(
            listOf(100L, 99L, 98L, 97L, 96L, 95L, 94L, 93L, 92L, 91L, 90L, 89L, 87L, 83L, 75L, 59L, 27L, 0L),
            BitcoinHeaderStore.locatorHeights(100L)
        )
        assertEquals(listOf(0L), BitcoinHeaderStore.locatorHeights(0L))
    }

    @Test fun emptyJournalLocatorContainsOnlyTheCompiledMainnetGenesis() {
        val locator = BitcoinHeaderStore(tempFile()).locatorHashes()
        assertEquals(1, locator.size)
        assertArrayEquals(
            BitcoinMainnetHeaderChain.fromGenesis().tip().hashInternal,
            locator.single()
        )
    }

    @Test fun journalLocatorStartsAtItsTipAndAlwaysEndsAtGenesis() {
        val file = tempFile()
        val store = BitcoinHeaderStore(file)
        val genesisHeader = hex(
            "01000000" + "00".repeat(32) +
                "3ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4a" +
                "29ab5f49ffff001d1dac2b7c"
        )
        store.appendValidatedBatch(List(100) { genesisHeader })

        val locator = store.locatorHashes()

        assertEquals(BitcoinHeaderStore.locatorHeights(100L).size, locator.size)
        assertArrayEquals(BitcoinHeader.parseAndCheck(genesisHeader).hashInternal, locator.first())
        assertArrayEquals(BitcoinMainnetHeaderChain.fromGenesis().tip().hashInternal, locator.last())
        assertTrue(locator.all { it.size == 32 })
    }

    @Test fun rejectsJournalRecordsWithoutValidEncodedProofOfWorkWhenBuildingLocator() {
        val store = BitcoinHeaderStore(tempFile())
        store.appendValidatedBatch(listOf(ByteArray(80)))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            store.locatorHashes()
        }
    }

    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
