package com.lottery.miner

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BitcoinPayoutExplorerVerifierTest {
    private fun source(
        name: String,
        height: Long = 900_000L,
        hash: String = "a".repeat(64),
        best: Boolean? = true,
        tip: Long = 900_099L,
        found: Boolean = true,
        matched: Boolean = true,
        confirmed: Boolean = true
    ) = BitcoinPayoutExplorerVerifier.SourceSnapshot(
        source = name,
        found = found,
        outputMatches = matched,
        confirmed = confirmed,
        blockHeight = if (confirmed) height else null,
        blockHash = if (confirmed) hash else "",
        inBestChain = if (confirmed) best else null,
        tipHeight = if (confirmed) tip else null
    )

    private fun combine(
        first: BitcoinPayoutExplorerVerifier.SourceSnapshot,
        second: BitcoinPayoutExplorerVerifier.SourceSnapshot,
        expectedBlockHeight: Long = 900_000L,
        expectedBlockHash: String = "a".repeat(64)
    ) = BitcoinPayoutExplorerVerifier.combine(
        first, second, expectedBlockHeight, expectedBlockHash
    )

    @Test fun acceptsLegacySinglePayoutOutput() {
        val outputs = JSONArray().put(
            JSONObject().put("scriptpubkey", "0014" + "11".repeat(20)).put("value", 5_000_000_000L)
        )
        assertTrue(BitcoinPayoutExplorerVerifier.hasMatchingPayoutOutputs(
            outputs, "0014" + "11".repeat(20), 5_000_000_000L
        ))
    }

    @Test fun acceptsPayoutPlusZeroValueSegwitWitnessCommitment() {
        val outputs = JSONArray()
            .put(JSONObject().put("scriptpubkey", "0014" + "11".repeat(20)).put("value", 5_000_000_000L))
            .put(JSONObject().put("scriptpubkey", "6a24aa21a9ed" + "ab".repeat(32)).put("value", 0L))
        assertTrue(BitcoinPayoutExplorerVerifier.hasMatchingPayoutOutputs(
            outputs, "0014" + "11".repeat(20), 5_000_000_000L
        ))
    }

    @Test fun rejectsUnknownAdditionalCoinbaseOutput() {
        val outputs = JSONArray()
            .put(JSONObject().put("scriptpubkey", "0014" + "11".repeat(20)).put("value", 5_000_000_000L))
            .put(JSONObject().put("scriptpubkey", "6a04deadbeef").put("value", 0L))
        assertFalse(BitcoinPayoutExplorerVerifier.hasMatchingPayoutOutputs(
            outputs, "0014" + "11".repeat(20), 5_000_000_000L
        ))
    }

    @Test fun rejectsDuplicatePayoutOutputs() {
        val outputs = JSONArray()
            .put(JSONObject().put("scriptpubkey", "0014" + "11".repeat(20)).put("value", 5_000_000_000L))
            .put(JSONObject().put("scriptpubkey", "0014" + "11".repeat(20)).put("value", 5_000_000_000L))
        assertFalse(BitcoinPayoutExplorerVerifier.hasMatchingPayoutOutputs(
            outputs, "0014" + "11".repeat(20), 5_000_000_000L
        ))
    }

    @Test fun bothExplorersAgreeAtNinetyNineConfirmationsMeansStillImmature() {
        val result = combine(
            source("Blockstream", tip = 900_098L),
            source("mempool.space", tip = 900_098L)
        )
        assertEquals(MinedPayoutRecord.STATUS_IMMATURE, result.status)
        assertEquals(99, result.confirmations)
    }

    @Test fun bothExplorersAgreeAtOneHundredConfirmationsMeansStillImmature() {
        val result = combine(
            source("Blockstream", tip = 900_099L),
            source("mempool.space", tip = 900_099L)
        )
        assertEquals(MinedPayoutRecord.STATUS_IMMATURE, result.status)
        assertEquals(100, result.confirmations)
    }

    @Test fun oneHundredAndOneConfirmationsMeansMature() {
        val result = combine(
            source("Blockstream", tip = 900_100L),
            source("mempool.space", tip = 900_100L)
        )
        assertEquals(MinedPayoutRecord.STATUS_MATURE, result.status)
        assertEquals(101, result.confirmations)
    }

    @Test fun differentBlockHashesNeverProduceConfirmedPayout() {
        val result = combine(
            source("Blockstream"),
            source("mempool.space", hash = "b".repeat(64))
        )
        assertEquals(MinedPayoutRecord.STATUS_DISAGREEMENT, result.status)
        assertEquals(0, result.confirmations)
    }

    @Test fun oneExplorerAloneIsNotEnoughToDeclareConfirmation() {
        val result = combine(
            source("Blockstream"),
            source("mempool.space", found = false, matched = false, confirmed = false)
        )
        assertEquals(MinedPayoutRecord.STATUS_ONE_SOURCE, result.status)
        assertEquals(0, result.confirmations)
    }

    @Test fun payoutOutputMismatchIsCriticalAndNeverMature() {
        val result = combine(
            source("Blockstream", matched = false),
            source("mempool.space")
        )
        assertEquals(MinedPayoutRecord.STATUS_PAYOUT_MISMATCH, result.status)
        assertEquals(0, result.confirmations)
    }

    @Test fun bothExplorersReportingNonBestChainMarksCandidateOrphaned() {
        val result = combine(
            source("Blockstream", best = false),
            source("mempool.space", best = false)
        )
        assertEquals(MinedPayoutRecord.STATUS_ORPHANED, result.status)
        assertEquals(0, result.confirmations)
    }

    @Test fun twoNotIndexedExplorersKeepCandidatePending() {
        val result = combine(
            source("Blockstream", found = false, matched = false, confirmed = false),
            source("mempool.space", found = false, matched = false, confirmed = false)
        )
        assertEquals(MinedPayoutRecord.STATUS_NOT_INDEXED, result.status)
    }

    @Test fun twoIndexedButUnconfirmedExplorersUseDistinctUnconfirmedStatus() {
        val result = combine(
            source("Blockstream", confirmed = false),
            source("mempool.space", confirmed = false)
        )
        assertEquals(MinedPayoutRecord.STATUS_UNCONFIRMED, result.status)
        assertEquals(0, result.confirmations)
    }

    @Test fun bothExplorersAgreeOnBestChainButNotTheLocallyFoundBlockHash() {
        val result = combine(
            source("Blockstream", hash = "a".repeat(64), tip = 900_100L),
            source("mempool.space", hash = "a".repeat(64), tip = 900_100L),
            expectedBlockHeight = 900_000L,
            expectedBlockHash = "b".repeat(64)
        )
        assertEquals(MinedPayoutRecord.STATUS_BLOCK_HASH_MISMATCH, result.status)
        assertEquals(0, result.confirmations)
        assertEquals("a".repeat(64), result.blockHash)
    }

    @Test fun exactCandidateBlockHashFromBothExplorersCanMature() {
        val expectedHash = "a".repeat(64)
        val result = combine(
            source("Blockstream", hash = expectedHash, tip = 900_100L),
            source("mempool.space", hash = expectedHash, tip = 900_100L),
            expectedBlockHeight = 900_000L,
            expectedBlockHash = expectedHash.uppercase()
        )
        assertEquals(MinedPayoutRecord.STATUS_MATURE, result.status)
        assertEquals(101, result.confirmations)
    }

    @Test fun confirmationAtWrongCoinbaseHeightIsRejected() {
        val result = combine(
            source("Blockstream", height = 900_001L),
            source("mempool.space", height = 900_001L),
            expectedBlockHeight = 900_000L
        )
        assertEquals(MinedPayoutRecord.STATUS_DISAGREEMENT, result.status)
        assertEquals(0, result.confirmations)
    }
}
