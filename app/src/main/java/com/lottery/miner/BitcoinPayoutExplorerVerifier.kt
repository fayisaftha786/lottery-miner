package com.lottery.miner

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

internal data class PayoutVerification(
    val status: String,
    val confirmations: Int,
    val blockHash: String,
    val blockHeight: Long,
    val sourceAgreement: String,
    val detail: String,
    val checkedAtMillis: Long = System.currentTimeMillis()
)

/**
 * Read-only payout cross-check against two separately operated public Esplora
 * endpoints. A single explorer, a getdata request, or a socket write never marks
 * a payout as confirmed. Only matching transaction/output/block results from
 * both endpoints can advance the record to immature or mature.
 *
 * The request contains only the public transaction ID, never the payout address
 * or any wallet credential.
 */
internal object BitcoinPayoutExplorerVerifier {
    private const val TIMEOUT_MS = 6_000
    private const val MAX_RESPONSE_BYTES = 1_048_576
    private val endpoints = listOf(
        "Blockstream" to "https://blockstream.info/api",
        "mempool.space" to "https://mempool.space/api"
    )

    internal data class SourceSnapshot(
        val source: String,
        val found: Boolean,
        val outputMatches: Boolean,
        val confirmed: Boolean,
        val blockHeight: Long? = null,
        val blockHash: String = "",
        val inBestChain: Boolean? = null,
        val tipHeight: Long? = null,
        val error: String = ""
    )

    fun verify(record: MinedPayoutRecord): PayoutVerification {
        require(isHash(record.transactionId)) { "payout transaction ID must be a 32-byte hexadecimal hash" }
        require(isHash(record.blockHash)) { "candidate block hash must be a 32-byte hexadecimal hash" }
        require(record.blockHeight > 0L && record.amountSats > 0L) { "payout record height and amount must be positive" }
        val results = endpoints.map { (name, base) ->
            try {
                inspect(name, base, record)
            } catch (failure: Exception) {
                SourceSnapshot(
                    source = name,
                    found = false,
                    outputMatches = false,
                    confirmed = false,
                    error = failure.message ?: failure.javaClass.simpleName
                )
            }
        }
        return combine(results[0], results[1], record.blockHeight, record.blockHash)
    }

    private fun inspect(source: String, base: String, record: MinedPayoutRecord): SourceSnapshot {
        val tx = getJson("$base/tx/${record.transactionId}")
            ?: return SourceSnapshot(source, false, false, false)

        val txid = tx.optString("txid", "")
        if (!txid.equals(record.transactionId, ignoreCase = true)) {
            return SourceSnapshot(source, true, false, false, error = "Explorer returned a different txid")
        }

        val outputs = tx.optJSONArray("vout")
            ?: return SourceSnapshot(source, true, false, false, error = "Transaction response has no outputs")
        if (outputs.length() !in 1..2) {
            return SourceSnapshot(source, true, false, false, error = "Coinbase payout has an unsupported output count")
        }
        val matchingPayouts = ArrayList<Int>()
        val extraOutputs = ArrayList<JSONObject>()
        for (index in 0 until outputs.length()) {
            val output = outputs.optJSONObject(index)
                ?: return SourceSnapshot(source, true, false, false, error = "Transaction output is malformed")
            val scriptHex = output.optString("scriptpubkey", "")
            val amount = output.optLong("value", -1L)
            if (scriptHex.equals(record.payoutScriptHex, ignoreCase = true) && amount == record.amountSats) {
                matchingPayouts.add(index)
            } else {
                extraOutputs.add(output)
            }
        }
        if (matchingPayouts.size != 1) {
            return SourceSnapshot(source, true, false, false, error = "Explorer transaction does not contain exactly one output matching the locally verified payout script and amount")
        }
        // Core's SegWit templates add a zero-value BIP141 witness-commitment output
        // beside the configured payout. Phone-only coinbase candidates may have
        // only the payout output. No arbitrary second output is accepted.
        if (extraOutputs.any { output ->
                val script = output.optString("scriptpubkey", "").lowercase()
                val amount = output.optLong("value", -1L)
                amount != 0L || script.length != 76 || !script.startsWith("6a24aa21a9ed")
            }
        ) {
            return SourceSnapshot(source, true, false, false, error = "Additional coinbase output is not a canonical zero-value SegWit witness commitment")
        }

        val txStatus = getJson("$base/tx/${record.transactionId}/status")
            ?: return SourceSnapshot(source, true, true, false, error = "Transaction status is not indexed")
        val confirmed = txStatus.optBoolean("confirmed", false)
        if (!confirmed) return SourceSnapshot(source, true, true, false)

        val blockHeight = txStatus.optLong("block_height", -1L)
        val blockHash = txStatus.optString("block_hash", "")
        if (blockHeight <= 0L || !isHash(blockHash)) {
            return SourceSnapshot(source, true, true, true, error = "Confirmed transaction has incomplete block metadata")
        }

        val blockStatus = getJson("$base/block/$blockHash/status")
            ?: return SourceSnapshot(source, true, true, true, blockHeight, blockHash, error = "Block status is unavailable")
        val inBestChain = blockStatus.optBoolean("in_best_chain", false)
        val tipText = getText("$base/blocks/tip/height").trim()
        val tipHeight = tipText.toLongOrNull()
            ?: return SourceSnapshot(source, true, true, true, blockHeight, blockHash, inBestChain, error = "Explorer tip height is invalid")
        return SourceSnapshot(
            source = source,
            found = true,
            outputMatches = true,
            confirmed = true,
            blockHeight = blockHeight,
            blockHash = blockHash.lowercase(),
            inBestChain = inBestChain,
            tipHeight = tipHeight
        )
    }

    internal fun combine(
        first: SourceSnapshot,
        second: SourceSnapshot,
        expectedBlockHeight: Long,
        expectedBlockHash: String
    ): PayoutVerification {
        require(expectedBlockHeight > 0L) { "expected candidate block height must be positive" }
        require(isHash(expectedBlockHash)) {
            "expected candidate block hash must be a 32-byte hexadecimal hash"
        }
        val checked = System.currentTimeMillis()
        val sources = listOf(first, second)
        val summary = sources.joinToString(" · ") { snapshot ->
            when {
                snapshot.error.isNotBlank() -> "${snapshot.source}: error"
                !snapshot.found -> "${snapshot.source}: transaction not indexed"
                !snapshot.outputMatches -> "${snapshot.source}: payout mismatch"
                snapshot.confirmed && snapshot.inBestChain == true -> "${snapshot.source}: confirmed in best chain"
                snapshot.confirmed && snapshot.inBestChain == false -> "${snapshot.source}: block not in best chain"
                else -> "${snapshot.source}: not confirmed"
            }
        }

        if (sources.any { it.found && !it.outputMatches }) {
            return PayoutVerification(
                MinedPayoutRecord.STATUS_PAYOUT_MISMATCH, 0, "", 0L, summary,
                "Critical mismatch: explorer transaction output differs from the candidate payout script or amount.", checked
            )
        }

        if (first.found && second.found &&
            first.outputMatches && second.outputMatches &&
            first.confirmed != second.confirmed
        ) {
            return PayoutVerification(
                MinedPayoutRecord.STATUS_DISAGREEMENT, 0, "", 0L, summary,
                "The explorers disagree about whether the coinbase transaction is confirmed. No payout confirmation is declared.", checked
            )
        }

        if (sources.all { it.found && it.outputMatches && it.confirmed }) {
            if (first.tipHeight == null || second.tipHeight == null) {
                return PayoutVerification(
                    MinedPayoutRecord.STATUS_UNAVAILABLE, 0, first.blockHash, first.blockHeight ?: 0L,
                    summary, "The explorers found the transaction but could not provide both current best-chain heights.", checked
                )
            }
            val sameBlock = first.blockHeight == second.blockHeight &&
                first.blockHash.equals(second.blockHash, ignoreCase = true)
            if (!sameBlock) {
                return PayoutVerification(
                    MinedPayoutRecord.STATUS_DISAGREEMENT, 0, "", 0L, summary,
                    "The two explorers disagree about the confirmation block. No payout confirmation is declared.", checked
                )
            }
            if (first.blockHeight != expectedBlockHeight || second.blockHeight != expectedBlockHeight) {
                return PayoutVerification(
                    MinedPayoutRecord.STATUS_DISAGREEMENT, 0, first.blockHash, first.blockHeight ?: 0L,
                    summary, "Explorer confirmation height does not match the BIP34 height in the locally audited coinbase.", checked
                )
            }
            if (first.inBestChain == false && second.inBestChain == false) {
                return PayoutVerification(
                    MinedPayoutRecord.STATUS_ORPHANED, 0, first.blockHash, first.blockHeight ?: 0L,
                    summary, "Both explorers report that the containing block is not in their best chain.", checked
                )
            }
            if (first.inBestChain != true || second.inBestChain != true) {
                return PayoutVerification(
                    MinedPayoutRecord.STATUS_DISAGREEMENT, 0, first.blockHash, first.blockHeight ?: 0L,
                    summary, "The explorers do not both confirm that the block is in their best chain.", checked
                )
            }
            if (!first.blockHash.equals(expectedBlockHash, ignoreCase = true) ||
                !second.blockHash.equals(expectedBlockHash, ignoreCase = true)
            ) {
                return PayoutVerification(
                    MinedPayoutRecord.STATUS_BLOCK_HASH_MISMATCH, 0, first.blockHash, first.blockHeight ?: 0L,
                    summary,
                    "Both explorers report the coinbase output in a best-chain block, but its block hash differs from the locally found candidate. The local candidate is not verified as accepted.",
                    checked
                )
            }
            val height = first.blockHeight ?: 0L
            val conservativeTip = minOf(first.tipHeight ?: 0L, second.tipHeight ?: 0L)
            val confirmations = BitcoinPayoutMaturity.confirmations(height, conservativeTip)
            val status = if (BitcoinPayoutMaturity.isSpendable(confirmations)) {
                MinedPayoutRecord.STATUS_MATURE
            } else {
                MinedPayoutRecord.STATUS_IMMATURE
            }
            val detail = if (status == MinedPayoutRecord.STATUS_MATURE) {
                "Both explorers agree. Coinbase has more than 100 confirmations and is mature; wallet ownership and wallet balance must still be checked in the user's wallet."
            } else {
                "Both explorers agree. Coinbase remains immature: ${BitcoinPayoutMaturity.remainingConfirmations(confirmations)} more confirmation(s) are needed before it becomes spendable."
            }
            return PayoutVerification(status, confirmations, first.blockHash, height, summary, detail, checked)
        }

        val validSources = sources.count { it.found && it.outputMatches }
        if (validSources == 1 || (sources.any { it.confirmed } && validSources < 2)) {
            return PayoutVerification(
                MinedPayoutRecord.STATUS_ONE_SOURCE, 0,
                sources.firstOrNull { it.confirmed }?.blockHash.orEmpty(),
                sources.firstOrNull { it.confirmed }?.blockHeight ?: 0L,
                summary, "Only one explorer currently reports the matching transaction. This is not enough to declare a confirmed payout.", checked
            )
        }

        val errors = sources.any { it.error.isNotBlank() }
        val bothIndexedButUnconfirmed = validSources == 2 && sources.none { it.confirmed }
        val status = when {
            errors -> MinedPayoutRecord.STATUS_UNAVAILABLE
            bothIndexedButUnconfirmed -> MinedPayoutRecord.STATUS_UNCONFIRMED
            else -> MinedPayoutRecord.STATUS_NOT_INDEXED
        }
        val detail = when (status) {
            MinedPayoutRecord.STATUS_UNCONFIRMED ->
                "Both explorers found the exact coinbase transaction and payout output, but it is not confirmed in a block yet."
            MinedPayoutRecord.STATUS_UNAVAILABLE ->
                "Independent explorer verification is temporarily unavailable. The local candidate remains unconfirmed."
            else ->
                "The candidate transaction is not yet indexed by both explorers. A local proof-of-work result or peer getdata request is not a payout."
        }
        return PayoutVerification(status, 0, "", 0L, summary, detail, checked)
    }

    private fun getJson(url: String): JSONObject? {
        val body = request(url, allowNotFound = true) ?: return null
        return JSONObject(body)
    }

    private fun getText(url: String): String =
        request(url, allowNotFound = false) ?: throw IOException("Explorer response is empty")

    private fun request(url: String, allowNotFound: Boolean): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json,text/plain")
            setRequestProperty("User-Agent", "LotteryMiner-Android/2.1")
        }
        try {
            val status = connection.responseCode
            if (allowNotFound && status == HttpURLConnection.HTTP_NOT_FOUND) return null
            if (status !in 200..299) throw IOException("Explorer HTTP $status")
            val input = connection.inputStream
            val output = ByteArrayOutputStream()
            input.use {
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = it.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_RESPONSE_BYTES) throw IOException("Explorer response exceeds 1 MiB")
                    output.write(buffer, 0, count)
                }
            }
            return output.toString(Charsets.UTF_8.name())
        } finally {
            connection.disconnect()
        }
    }

    private fun isHash(value: String): Boolean =
        value.length == 64 && value.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }
}
