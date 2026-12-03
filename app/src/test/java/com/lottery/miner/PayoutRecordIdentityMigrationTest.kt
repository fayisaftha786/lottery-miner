package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Test

class PayoutRecordIdentityMigrationTest {
    private fun record(status: String, verifiedHash: String) = MinedPayoutRecord(
        blockHash = "a".repeat(64),
        transactionId = "b".repeat(64),
        blockHeight = 900_001L,
        amountSats = 312_500_000L,
        payoutScriptHex = "0014" + "11".repeat(20),
        payoutAddressMasked = "bc1q…uses",
        foundAtMillis = 1L,
        status = status,
        confirmations = 101,
        verifiedBlockHash = verifiedHash,
        verifiedBlockHeight = if (verifiedHash.isNotBlank()) 900_001L else 0L
    )

    @Test fun legacyMatureRecordWithDifferentExplorerBlockIsDowngraded() {
        val migrated = PayoutRecordIdentityMigration.normalize(
            record(MinedPayoutRecord.STATUS_MATURE, "c".repeat(64))
        )
        assertEquals(MinedPayoutRecord.STATUS_RECHECK_REQUIRED, migrated.status)
        assertEquals(0, migrated.confirmations)
    }

    @Test fun legacyImmatureRecordWithoutExplorerHashIsDowngraded() {
        val migrated = PayoutRecordIdentityMigration.normalize(
            record(MinedPayoutRecord.STATUS_IMMATURE, "")
        )
        assertEquals(MinedPayoutRecord.STATUS_RECHECK_REQUIRED, migrated.status)
        assertEquals(0, migrated.confirmations)
    }

    @Test fun recordWithVerifiedHashEqualToLocalCandidateKeepsItsStatus() {
        val migrated = PayoutRecordIdentityMigration.normalize(
            record(MinedPayoutRecord.STATUS_MATURE, "a".repeat(64))
        )
        assertEquals(MinedPayoutRecord.STATUS_MATURE, migrated.status)
        assertEquals(101, migrated.confirmations)
    }

    @Test fun recordWithMatchingHashButDifferentVerifiedHeightIsDowngraded() {
        val migrated = PayoutRecordIdentityMigration.normalize(
            record(MinedPayoutRecord.STATUS_MATURE, "a".repeat(64)).copy(verifiedBlockHeight = 900_000L)
        )
        assertEquals(MinedPayoutRecord.STATUS_RECHECK_REQUIRED, migrated.status)
        assertEquals(0, migrated.confirmations)
    }

    @Test fun nonConfirmedHistoricalStatusesAreNotChanged() {
        val migrated = PayoutRecordIdentityMigration.normalize(
            record(MinedPayoutRecord.STATUS_LOCAL_CANDIDATE, "")
        )
        assertEquals(MinedPayoutRecord.STATUS_LOCAL_CANDIDATE, migrated.status)
    }
}
