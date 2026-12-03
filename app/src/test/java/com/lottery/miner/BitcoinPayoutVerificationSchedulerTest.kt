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

    @Test fun repeatedBatchesEventuallyVisitEveryRetainedPayoutRecord() {
        val records = ('a'..'j').mapIndexed { index, key ->
            record(key.toString(), index + 1L, 0L)
        }
        val refreshed = records.toMutableList()
        val visited = LinkedHashSet<String>()

        repeat(4) { round ->
            val batch = PayoutVerificationScheduler.nextBatch(refreshed, 3)
            batch.forEach { selected ->
                visited.add(selected.blockHash)
                val index = refreshed.indexOfFirst { it.blockHash == selected.blockHash }
                refreshed[index] = selected.copy(lastCheckedAtMillis = (round + 1L) * 10_000L)
            }
        }

        assertEquals(records.map { it.blockHash }.toSet(), visited)
    }

    @Test fun olderVerificationCannotOverwriteANewerResult() {
        val latest = record("a", 1L, 20_000L).copy(
            status = MinedPayoutRecord.STATUS_MATURE,
            confirmations = 101
        )
        val stale = latest.copy(
            status = MinedPayoutRecord.STATUS_UNAVAILABLE,
            confirmations = 0,
            lastCheckedAtMillis = 10_000L
        )

        assertEquals(false, PayoutVerificationUpdatePolicy.shouldApply(latest, stale))
    }

    @Test fun equalTimestampDoesNotReplaceAnExistingVerificationResult() {
        val current = record("a", 1L, 20_000L)
        val duplicate = current.copy(status = MinedPayoutRecord.STATUS_UNAVAILABLE)

        assertEquals(false, PayoutVerificationUpdatePolicy.shouldApply(current, duplicate))
    }

    @Test fun newerVerificationCanReplaceAnOlderResult() {
        val current = record("a", 1L, 20_000L)
        val newer = current.copy(
            status = MinedPayoutRecord.STATUS_MATURE,
            confirmations = 101,
            lastCheckedAtMillis = 20_001L
        )

        assertTrue(PayoutVerificationUpdatePolicy.shouldApply(current, newer))
    }

    @Test fun invalidBatchSizeIsRejected() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            PayoutVerificationScheduler.nextBatch(emptyList(), 0)
        }
    }
}
