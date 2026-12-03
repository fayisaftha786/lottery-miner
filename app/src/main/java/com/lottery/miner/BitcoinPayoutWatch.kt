package com.lottery.miner

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Public payout metadata only. Never stores a seed, private key, wallet password,
 * or signing material. The payout script is enough to verify the candidate output.
 */
internal data class MinedPayoutRecord(
    val blockHash: String,
    val transactionId: String,
    val blockHeight: Long,
    val amountSats: Long,
    val payoutScriptHex: String,
    val payoutAddressMasked: String,
    val foundAtMillis: Long,
    val status: String = STATUS_LOCAL_CANDIDATE,
    val confirmations: Int = 0,
    val verifiedBlockHash: String = "",
    val verifiedBlockHeight: Long = 0L,
    val sourceAgreement: String = "Not yet checked",
    val lastCheckedAtMillis: Long = 0L,
    val detail: String = "Local proof-of-work candidate only; network acceptance is pending"
) {
    companion object {
        const val STATUS_LOCAL_CANDIDATE = "LOCAL_CANDIDATE"
        const val STATUS_NOT_INDEXED = "NOT_INDEXED"
        const val STATUS_UNCONFIRMED = "UNCONFIRMED"
        const val STATUS_ONE_SOURCE = "ONE_SOURCE"
        const val STATUS_DISAGREEMENT = "SOURCE_DISAGREEMENT"
        const val STATUS_PAYOUT_MISMATCH = "PAYOUT_MISMATCH"
        const val STATUS_BLOCK_HASH_MISMATCH = "BLOCK_HASH_MISMATCH"
        const val STATUS_RECHECK_REQUIRED = "RECHECK_REQUIRED"
        const val STATUS_IMMATURE = "IMMATURE"
        const val STATUS_MATURE = "MATURE"
        const val STATUS_ORPHANED = "ORPHANED"
        const val STATUS_UNAVAILABLE = "UNAVAILABLE"
    }
}

internal object BitcoinPayoutMaturity {
    const val COINBASE_MATURITY = 100

    /** Bitcoin Core treats coinbase outputs with 100 or fewer confirmations as immature. */
    fun confirmations(blockHeight: Long, tipHeight: Long): Int {
        require(blockHeight > 0L && tipHeight >= 0L)
        if (tipHeight < blockHeight) return 0
        return (tipHeight - blockHeight + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    fun isSpendable(confirmations: Int): Boolean {
        require(confirmations >= 0)
        return confirmations > COINBASE_MATURITY
    }

    fun remainingConfirmations(confirmations: Int): Int {
        require(confirmations >= 0)
        return (COINBASE_MATURITY + 1 - confirmations).coerceAtLeast(0)
    }
}

/** Small durable history. SharedPreferences commit is synchronous because a found block is rare. */
internal object PayoutWatchStore {
    private const val PREFS = "mined_payout_watch_v1"
    private const val KEY_RECORDS = "records"
    private const val MAX_RECORDS = 10

    @Synchronized
    fun all(context: Context): List<MinedPayoutRecord> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_RECORDS, null) ?: return emptyList()
        return try {
            val json = JSONArray(raw)
            buildList {
                for (index in 0 until json.length()) {
                    val item = json.optJSONObject(index) ?: continue
                    decode(item)?.let(::add)
                }
            }.sortedByDescending { it.foundAtMillis }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun latest(context: Context): MinedPayoutRecord? = all(context).firstOrNull()

    @Synchronized
    fun saveCandidate(context: Context, record: MinedPayoutRecord): Boolean {
        require(isValidHash(record.blockHash) && isValidHash(record.transactionId))
        require(record.blockHeight > 0L && record.amountSats > 0L)
        require(record.payoutScriptHex.matches(Regex("(?i)([0-9a-f]{2}){2,100}")))
        val retained = all(context).filterNot { it.blockHash.equals(record.blockHash, true) }
        val json = JSONArray()
        (listOf(record) + retained).take(MAX_RECORDS).forEach { json.put(encode(it)) }
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_RECORDS, json.toString()).commit()
    }

    @Synchronized
    fun update(context: Context, updated: MinedPayoutRecord): Boolean {
        val records = all(context)
        if (records.none { it.blockHash.equals(updated.blockHash, true) }) return false
        val json = JSONArray()
        records.map { if (it.blockHash.equals(updated.blockHash, true)) updated else it }
            .sortedByDescending { it.foundAtMillis }
            .take(MAX_RECORDS)
            .forEach { json.put(encode(it)) }
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_RECORDS, json.toString()).commit()
    }

    private fun encode(record: MinedPayoutRecord): JSONObject = JSONObject().apply {
        put("blockHash", record.blockHash)
        put("transactionId", record.transactionId)
        put("blockHeight", record.blockHeight)
        put("amountSats", record.amountSats)
        put("payoutScriptHex", record.payoutScriptHex)
        put("payoutAddressMasked", record.payoutAddressMasked)
        put("foundAtMillis", record.foundAtMillis)
        put("status", record.status)
        put("confirmations", record.confirmations)
        put("verifiedBlockHash", record.verifiedBlockHash)
        put("verifiedBlockHeight", record.verifiedBlockHeight)
        put("sourceAgreement", record.sourceAgreement)
        put("lastCheckedAtMillis", record.lastCheckedAtMillis)
        put("detail", record.detail)
    }

    private fun decode(json: JSONObject): MinedPayoutRecord? = try {
        val record = MinedPayoutRecord(
            blockHash = json.getString("blockHash"),
            transactionId = json.getString("transactionId"),
            blockHeight = json.getLong("blockHeight"),
            amountSats = json.getLong("amountSats"),
            payoutScriptHex = json.getString("payoutScriptHex"),
            payoutAddressMasked = json.optString("payoutAddressMasked", ""),
            foundAtMillis = json.getLong("foundAtMillis"),
            status = json.optString("status", MinedPayoutRecord.STATUS_LOCAL_CANDIDATE),
            confirmations = json.optInt("confirmations", 0),
            verifiedBlockHash = json.optString("verifiedBlockHash", ""),
            verifiedBlockHeight = json.optLong("verifiedBlockHeight", 0L),
            sourceAgreement = json.optString("sourceAgreement", "Not yet checked"),
            lastCheckedAtMillis = json.optLong("lastCheckedAtMillis", 0L),
            detail = json.optString("detail", "")
        )
        if (!isValidHash(record.blockHash) || !isValidHash(record.transactionId) ||
            record.blockHeight <= 0L || record.amountSats <= 0L ||
            !record.payoutScriptHex.matches(Regex("(?i)([0-9a-f]{2}){2,100}")) ||
            record.confirmations < 0
        ) null else PayoutRecordIdentityMigration.normalize(record)
    } catch (_: Exception) {
        null
    }

    private fun isValidHash(value: String): Boolean =
        value.length == 64 && value.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }
}


/**
 * Fair bounded payout-monitor scheduling. Oldest/never-checked records go first,
 * so a stream of newer candidates cannot starve an older payout record forever.
 */
internal object PayoutVerificationScheduler {
    const val DEFAULT_BATCH_SIZE = 3

    fun nextBatch(
        records: List<MinedPayoutRecord>,
        batchSize: Int = DEFAULT_BATCH_SIZE
    ): List<MinedPayoutRecord> {
        require(batchSize > 0) { "payout verification batch size must be positive" }
        return records.sortedWith(
            compareBy<MinedPayoutRecord> { it.lastCheckedAtMillis }
                .thenBy { it.foundAtMillis }
                .thenBy { it.blockHash }
        ).take(batchSize)
    }
}


/**
 * v2.4 requires a best-chain block hash to match the local candidate exactly.
 * Older IMMATURE/MATURE records were persisted without this candidate-identity
 * check, so they are downgraded until a fresh verification passes the new gate.
 */
internal object PayoutRecordIdentityMigration {
    fun normalize(record: MinedPayoutRecord): MinedPayoutRecord {
        if (record.status != MinedPayoutRecord.STATUS_IMMATURE &&
            record.status != MinedPayoutRecord.STATUS_MATURE
        ) return record

        val storedHashIsValid = record.verifiedBlockHash.length == 64 &&
            record.verifiedBlockHash.all {
                it in '0'..'9' || it.lowercaseChar() in 'a'..'f'
            }
        if (storedHashIsValid &&
            record.verifiedBlockHash.equals(record.blockHash, ignoreCase = true)
        ) return record

        return record.copy(
            status = MinedPayoutRecord.STATUS_RECHECK_REQUIRED,
            confirmations = 0,
            detail = "A previous app version stored this confirmation without checking the exact local candidate block hash. Recheck required before treating it as a reward."
        )
    }
}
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
        verifiedBlockHash = verifiedHash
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

    @Test fun nonConfirmedHistoricalStatusesAreNotChanged() {
        val migrated = PayoutRecordIdentityMigration.normalize(
            record(MinedPayoutRecord.STATUS_LOCAL_CANDIDATE, "")
        )
        assertEquals(MinedPayoutRecord.STATUS_LOCAL_CANDIDATE, migrated.status)
    }
}
