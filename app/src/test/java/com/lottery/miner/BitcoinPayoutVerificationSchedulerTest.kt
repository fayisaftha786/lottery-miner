package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BitcoinPayoutVerificationSchedulerTest {
    private fun record(
        blockHash: String,
        foundAt: Long,
        checkedAt: Long
    ) = MinedPayoutRecord(
        blockHash = blockHash.repeat(64),
        transactionId = blockHash.reversed().repeat(64),
        blockHeight = 900_000L + foundAt,
        amountSats = 312_500_000L,
        payoutScriptHex = "0014" + "11".repeat(20),
        payoutAddressMasked = "bc1q…uses",
        foundAtMillis = foundAt,
        lastCheckedAtMillis = checkedAt
    )

    @Test fun uncheckedRecordsAreChosenBeforePreviouslyCheckedRecords() {
        val old = record("a", 1L, 0L)
        val middle = record("b", 2L, 0L)
        val recent = record("c", 3L, 5_000L)

        val batch = PayoutVerificationScheduler.nextBatch(listOf(recent, middle, old), 2)

        assertEquals(listOf(old.blockHash, middle.blockHash), batch.map { it.blockHash })
    }

    @Test fun subsequentBatchAdvancesToRecordsNotCheckedInThePriorBatch() {
        val records = listOf(
            record("a", 1L, 0L),
            record("b", 2L, 0L),
            record("c", 3L, 0L),
            record("d", 4L, 0L),
            record("e", 5L, 0L)
        )
        val first = PayoutVerificationScheduler.nextBatch(records, 3)
        val refreshed = records.map { item ->
            if (first.any { it.blockHash == item.blockHash }) item.copy(lastCheckedAtMillis = 10_000L)
            else item
        }
        val second = PayoutVerificationScheduler.nextBatch(refreshed, 3)

        assertTrue(first.map { it.blockHash }.toSet().intersect(second.map { it.blockHash }.toSet()).isEmpty())
        assertEquals(listOf(records[3].blockHash, records[4].blockHash), second.map { it.blockHash })
    }

    @Test fun invalidBatchSizeIsRejected() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            PayoutVerificationScheduler.nextBatch(emptyList(), 0)
        }
    }
}
