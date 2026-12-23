package com.lottery.miner

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.MessageDigest

/**
 * Immutable, witness-aware representation of a Bitcoin Core getblocktemplate response.
 *
 * Transaction order and bytes are preserved exactly as supplied by Core. The assembler
 * independently checks each txid/wtxid, the reported compact target, the witness commitment,
 * the coinbase reward ceiling, and both Merkle trees before exposing a scan-ready header.
 */
class BitcoinCoreBlockTemplate private constructor(
    val height: Long,
    val previousBlockHashDisplay: String,
    private val previousHashInternal: ByteArray,
    val version: Long,
    val timestamp: Long,
    val bits: Long,
    val target: BigInteger,
    val coinbaseValueSats: Long,
    private val coinbaseFlags: ByteArray,
    private val defaultWitnessCommitment: ByteArray?,
    private val transactions: List<TemplateTransaction>,
    private val enforceMainnetPowLimit: Boolean,
    val longPollId: String?
) {
    data class TemplateTransaction internal constructor(
        val data: ByteArray,
        val txidDisplay: String,
        val wtxidDisplay: String,
        val feeSats: Long,
        val weight: Long,
        val depends: List<Int>,
        internal val txidInternal: ByteArray,
        internal val wtxidInternal: ByteArray,
        internal val hasWitness: Boolean,
        internal val strippedSize: Int
    )

    data class Candidate internal constructor(
        val height: Long,
        val coinbaseTransaction: ByteArray,
        val coinbaseTxidDisplay: String,
        val coinbaseValueSats: Long,
        val payoutScriptHex: String,
        override val headerWithoutNonce: ByteArray,
        override val target: BigInteger,
        val transactionCount: Int,
        private val transactions: List<ByteArray>,
        private val strippedBlockSize: Long,
        private val enforceMainnetPowLimit: Boolean
    ) : BitcoinWorkCandidate {
        fun headerForNonce(nonce: Long): ByteArray {
            require(nonce in 0..0xffffffffL) { "nonce must be an unsigned uint32" }
            return headerWithoutNonce.copyOf().also { header ->
                repeat(4) { index -> header[76 + index] = (nonce ushr (8 * index)).toByte() }
            }
        }

        /** Builds the exact block represented by this template and checks its header PoW. */
        override fun serializeBlock(nonce: Long): ByteArray {
            val header = headerForNonce(nonce)
            BitcoinHeader.parseAndCheck(header, enforceMainnetPowLimit)
            return assembleBlock(header)
        }

        /**
         * The exact block bytes with nonce 0 and WITHOUT a proof-of-work check, used only
         * for Bitcoin Core's BIP22 proposal validation (getblocktemplate mode "proposal"),
         * which verifies everything except PoW. Never relayed or submitted.
         */
        internal fun serializeProposalBlock(): ByteArray = assembleBlock(headerForNonce(0L))

        private fun assembleBlock(header: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(header)
            writeCompactSize(out, transactionCount.toLong())
            out.write(coinbaseTransaction)
            transactions.forEach { transaction -> out.write(transaction) }
            val block = out.toByteArray()
            require(block.size <= MAX_BLOCK_BYTES) { "assembled block exceeds the 4 MB wire-size safety limit" }
            val weight = Math.addExact(Math.multiplyExact(strippedBlockSize, 3L), block.size.toLong())
            require(weight <= MAX_BLOCK_WEIGHT) { "assembled block exceeds Bitcoin's 4,000,000 weight-unit limit" }
            return block
        }

        fun hashDisplay(nonce: Long): String =
            BitcoinHeader.parseAndCheck(headerForNonce(nonce), enforceMainnetPowLimit).hashDisplay
    }

    /** Template transactions excluding the coinbase. */
    val transactionCount: Int get() = transactions.size

    /** Sum of node-reported fees of the template transactions (satoshis). */
    val totalFeesSats: Long get() = transactions.fold(0L) { sum, tx -> Math.addExact(sum, tx.feeSats) }

    /** Sum of the template transactions' weight units (excludes the coinbase). */
    val totalTransactionWeight: Long get() = transactions.fold(0L) { sum, tx -> Math.addExact(sum, tx.weight) }

    /** Consensus block subsidy at this height (satoshis); coinbasevalue is subsidy plus fees. */
    val subsidySats: Long get() = BitcoinCoinbaseTemplate.subsidyForHeight(height)

    /**
     * Compares the consensus/template work package. Core's curtime may advance on each
     * request; that alone does not invalidate an older timestamp under the same parent.
     * A changed longpollid alone is also not new mining work; mempool/template changes are.
     */
    fun sameMiningWorkAs(other: BitcoinCoreBlockTemplate): Boolean {
        if (height != other.height ||
            previousBlockHashDisplay != other.previousBlockHashDisplay ||
            version != other.version ||
            bits != other.bits ||
            coinbaseValueSats != other.coinbaseValueSats ||
            !coinbaseFlags.contentEquals(other.coinbaseFlags) ||
            transactions.size != other.transactions.size
        ) return false

        val leftCommitment = defaultWitnessCommitment
        val rightCommitment = other.defaultWitnessCommitment
        if (leftCommitment == null || rightCommitment == null) {
            if (leftCommitment != null || rightCommitment != null) return false
        } else if (!leftCommitment.contentEquals(rightCommitment)) {
            return false
        }

        return transactions.indices.all { index ->
            val left = transactions[index]
            val right = other.transactions[index]
            left.data.contentEquals(right.data) &&
                left.txidInternal.contentEquals(right.txidInternal) &&
                left.wtxidInternal.contentEquals(right.wtxidInternal) &&
                left.feeSats == right.feeSats &&
                left.weight == right.weight &&
                left.depends == right.depends
        }
    }

    fun buildCandidate(
        payoutAddress: String,
        extraNonce: ByteArray,
        tag: String = "LotteryMiner/v3"
    ): Candidate {
        require(extraNonce.isNotEmpty() && extraNonce.size <= 32) { "extraNonce must contain 1..32 bytes" }
        require(tag.isNotEmpty() && tag.length <= 32 && tag.all { it.code in 0x20..0x7e }) {
            "coinbase tag must be 1..32 printable ASCII characters"
        }

        val payoutScript = BitcoinCoinbaseTemplate.payoutScriptForAddress(payoutAddress)
        val hasWitnessTransactions = transactions.any { it.hasWitness }
        val commitment = defaultWitnessCommitment
        require(!hasWitnessTransactions || commitment != null) {
            "template contains witness transactions but has no default witness commitment"
        }

        val scriptSig = ByteArrayOutputStream()
        scriptSig.write(pushScriptNumber(height))
        scriptSig.write(pushData(extraNonce))
        if (coinbaseFlags.isNotEmpty()) scriptSig.write(coinbaseFlags)
        scriptSig.write(pushData(tag.toByteArray(Charsets.US_ASCII)))
        val scriptBytes = scriptSig.toByteArray()
        require(scriptBytes.size in 2..MAX_COINBASE_SCRIPT_BYTES) {
            "assembled coinbase scriptSig must be 2..100 bytes"
        }

        val outputs = ArrayList<Pair<Long, ByteArray>>(2)
        outputs.add(coinbaseValueSats to payoutScript)
        if (commitment != null) {
            val witnessRoot = merkleRoot(listOf(ByteArray(32)) + transactions.map { it.wtxidInternal })
            val expectedCommitment = sha256d(witnessRoot + ByteArray(32))
            require(commitment.size == 38 && commitment.copyOfRange(0, 6).contentEquals(WITNESS_COMMITMENT_PREFIX)) {
                "Core default_witness_commitment is not the canonical BIP141 script"
            }
            require(commitment.copyOfRange(6, 38).contentEquals(expectedCommitment)) {
                "Core default_witness_commitment does not match the supplied witness transaction set"
            }
            outputs.add(0L to commitment)
        }

        val coinbase = serializeCoinbase(scriptBytes, outputs, commitment != null)
        val coinbaseHashes = BitcoinTransactionHash.calculate(coinbase)
        val coinbaseTxid = coinbaseHashes.txidInternal
        val txMerkleRoot = merkleRoot(listOf(coinbaseTxid) + transactions.map { it.txidInternal })

        val header = ByteArray(80)
        putUint32LE(header, 0, version)
        System.arraycopy(previousHashInternal, 0, header, 4, 32)
        System.arraycopy(txMerkleRoot, 0, header, 36, 32)
        putUint32LE(header, 68, timestamp)
        putUint32LE(header, 72, bits)
        return Candidate(
            height = height,
            coinbaseTransaction = coinbase,
            coinbaseTxidDisplay = coinbaseHashes.txidInternal.reversedArray().joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            },
            coinbaseValueSats = coinbaseValueSats,
            payoutScriptHex = payoutScript.joinToString("") { "%02x".format(it.toInt() and 0xff) },
            headerWithoutNonce = header,
            target = target,
            transactionCount = transactions.size + 1,
            transactions = transactions.map { it.data },
            strippedBlockSize = 80L + compactSizeLength(transactions.size + 1) + coinbaseHashes.strippedSize +
                transactions.sumOf { it.strippedSize.toLong() },
            enforceMainnetPowLimit = enforceMainnetPowLimit
        )
    }

    companion object {
        private const val MAX_BLOCK_BYTES = 4_000_000
        private const val MAX_BLOCK_WEIGHT = 4_000_000L
        private const val MAX_TEMPLATE_TRANSACTIONS = 100_000
        private const val MAX_MONEY_SATS = 2_100_000_000_000_000L
        private const val MAX_TRANSACTION_BYTES = 4_000_000
        private const val MAX_COINBASE_SCRIPT_BYTES = 100
        private val WITNESS_COMMITMENT_PREFIX = byteArrayOf(
            0x6a, 0x24, 0xaa.toByte(), 0x21, 0xa9.toByte(), 0xed.toByte()
        )

        /** Parse a production Mainnet template; Mainnet's consensus PoW ceiling is enforced. */
        fun fromJson(json: JSONObject): BitcoinCoreBlockTemplate = parse(json, enforceMainnetPowLimit = true)

        /** Test-only regtest parser. It relaxes only the network PoW ceiling, never block checks. */
        internal fun fromJsonForRegtestTests(json: JSONObject): BitcoinCoreBlockTemplate =
            parse(json, enforceMainnetPowLimit = false)

        private fun parse(json: JSONObject, enforceMainnetPowLimit: Boolean): BitcoinCoreBlockTemplate {
            val height = json.getLong("height")
            require(height > 0L) { "template height must be above genesis" }

            val previousDisplay = json.getString("previousblockhash")
            val previousInternal = decodeHashDisplay(previousDisplay)
            val version = json.getLong("version")
            require(version in 0..0xffffffffL) { "template version is outside uint32" }

            val bitsText = json.getString("bits")
            require(bitsText.matches(Regex("[0-9a-fA-F]{8}"))) { "template bits must be eight hexadecimal digits" }
            val bits = bitsText.toLong(16)
            val target = BitcoinHeader.compactToTarget(bits)
            require(BitcoinHeader.targetToCompact(target) == bits) { "template nBits is not canonically encoded" }
            if (enforceMainnetPowLimit) {
                require(target <= BitcoinHeader.compactToTarget(0x1d00ffffL)) {
                    "template target exceeds the Bitcoin Mainnet proof-of-work limit"
                }
            }
            val reportedTarget = json.optString("target", "")
            if (reportedTarget.isNotBlank()) {
                require(reportedTarget.matches(Regex("[0-9a-fA-F]{64}"))) {
                    "template target must be a 32-byte hexadecimal integer"
                }
                require(BigInteger(reportedTarget, 16) == target) {
                    "template target and compact nBits disagree"
                }
            }

            val timestamp = json.getLong("curtime")
            require(timestamp in 0..0xffffffffL) { "template curtime is outside uint32" }
            val minTime = json.optLong("mintime", 0L)
            val maxTime = json.optLong("maxtime", 0xffffffffL)
            require(minTime in 0..0xffffffffL && maxTime in minTime..0xffffffffL && timestamp in minTime..maxTime) {
                "template curtime is outside the node's permitted time window"
            }

            val coinbaseValue = json.getLong("coinbasevalue")
            require(coinbaseValue in 1..MAX_MONEY_SATS) { "template coinbasevalue is outside Bitcoin's monetary range" }

            val aux = json.optJSONObject("coinbaseaux")
            val flagsHex = aux?.optString("flags", "").orEmpty()
            val flags = if (flagsHex.isBlank()) ByteArray(0) else decodeHex(flagsHex)
            require(flags.size <= 64) { "coinbaseaux flags are unreasonably large" }

            val commitmentText = json.optString("default_witness_commitment", "")
            val commitment = if (commitmentText.isBlank()) null else decodeHex(commitmentText)
            if (commitment != null) {
                require(commitment.size == 38 && commitment.copyOfRange(0, 6).contentEquals(WITNESS_COMMITMENT_PREFIX)) {
                    "default_witness_commitment has an invalid BIP141 script format"
                }
            }

            val transactionArray = json.optJSONArray("transactions") ?: JSONArray()
            require(transactionArray.length() <= MAX_TEMPLATE_TRANSACTIONS) {
                "template contains too many transactions"
            }
            val txs = ArrayList<TemplateTransaction>(transactionArray.length())
            var totalFees = 0L
            var totalRawBytes = 0L
            for (index in 0 until transactionArray.length()) {
                val item = transactionArray.optJSONObject(index)
                    ?: throw IllegalArgumentException("template transaction $index is not an object")
                val data = decodeHex(item.getString("data"))
                require(data.isNotEmpty() && data.size <= MAX_TRANSACTION_BYTES) {
                    "template transaction $index has an invalid serialized size"
                }
                totalRawBytes = Math.addExact(totalRawBytes, data.size.toLong())
                require(totalRawBytes <= MAX_BLOCK_BYTES) { "template transaction payload exceeds 4 MB" }

                val hashes = BitcoinTransactionHash.calculate(data)
                val txid = item.getString("txid")
                val wtxid = item.optString("hash", txid)
                require(hashDisplay(hashes.txidInternal).equals(txid, ignoreCase = true)) {
                    "template transaction $index txid does not match its serialized bytes"
                }
                require(hashDisplay(hashes.wtxidInternal).equals(wtxid, ignoreCase = true)) {
                    "template transaction $index wtxid does not match its serialized bytes"
                }

                val fee = item.getLong("fee")
                require(fee >= 0L) { "template transaction $index has a negative fee" }
                totalFees = Math.addExact(totalFees, fee)
                val actualWeight = hashes.strippedSize.toLong() * 3L + data.size.toLong()
                val weight = item.optLong("weight", actualWeight)
                require(weight == actualWeight && weight in 1L..MAX_BLOCK_WEIGHT) {
                    "template transaction $index weight does not match its serialized bytes"
                }

                val dependsArray = item.optJSONArray("depends") ?: JSONArray()
                val depends = ArrayList<Int>(dependsArray.length())
                for (depIndex in 0 until dependsArray.length()) {
                    val dependency = dependsArray.getInt(depIndex)
                    require(dependency in 1..index) {
                        "template transaction $index has a forward or invalid dependency index"
                    }
                    depends.add(dependency)
                }

                txs.add(
                    TemplateTransaction(
                        data = data,
                        txidDisplay = txid.lowercase(),
                        wtxidDisplay = wtxid.lowercase(),
                        feeSats = fee,
                        weight = weight,
                        depends = depends,
                        txidInternal = hashes.txidInternal,
                        wtxidInternal = hashes.wtxidInternal,
                        hasWitness = hashes.hasWitness,
                        strippedSize = hashes.strippedSize
                    )
                )
            }

            val maximumReward = Math.addExact(BitcoinCoinbaseTemplate.subsidyForHeight(height), totalFees)
            require(coinbaseValue <= maximumReward) {
                "template coinbasevalue exceeds subsidy plus the fees of its transaction set"
            }

            return BitcoinCoreBlockTemplate(
                height = height,
                previousBlockHashDisplay = previousDisplay.lowercase(),
                previousHashInternal = previousInternal,
                version = version,
                timestamp = timestamp,
                bits = bits,
                target = target,
                coinbaseValueSats = coinbaseValue,
                coinbaseFlags = flags,
                defaultWitnessCommitment = commitment,
                transactions = txs,
                enforceMainnetPowLimit = enforceMainnetPowLimit,
                longPollId = json.optString("longpollid", "").takeIf { it.isNotBlank() }
            )
        }

        private fun serializeCoinbase(
            scriptSig: ByteArray,
            outputs: List<Pair<Long, ByteArray>>,
            includeWitness: Boolean
        ): ByteArray {
            val middle = ByteArrayOutputStream()
            writeCompactSize(middle, 1L)
            middle.write(ByteArray(32)) // null prevout hash
            writeUint32LE(middle, 0xffffffffL)
            writeCompactSize(middle, scriptSig.size.toLong())
            middle.write(scriptSig)
            writeUint32LE(middle, 0xffffffffL)
            writeCompactSize(middle, outputs.size.toLong())
            outputs.forEach { (value, script) ->
                require(value in 0..MAX_MONEY_SATS)
                writeUint64LE(middle, value)
                writeCompactSize(middle, script.size.toLong())
                middle.write(script)
            }

            val version = byteArrayOf(2, 0, 0, 0)
            val lockTime = byteArrayOf(0, 0, 0, 0)
            val stripped = ByteArrayOutputStream()
            stripped.write(version)
            stripped.write(middle.toByteArray())
            stripped.write(lockTime)
            if (!includeWitness) return stripped.toByteArray()

            val witness = ByteArrayOutputStream()
            writeCompactSize(witness, 1L) // one witness stack item for the coinbase input
            writeCompactSize(witness, 32L)
            witness.write(ByteArray(32)) // BIP141 reserved value

            val serialized = ByteArrayOutputStream()
            serialized.write(version)
            serialized.write(0) // witness marker
            serialized.write(1) // witness flag
            serialized.write(middle.toByteArray())
            serialized.write(witness.toByteArray())
            serialized.write(lockTime)
            return serialized.toByteArray()
        }

        private fun pushScriptNumber(value: Long): ByteArray {
            require(value >= 0L)
            if (value == 0L) return byteArrayOf(0)
            if (value in 1L..16L) return byteArrayOf((0x50L + value).toByte())
            val out = ByteArrayOutputStream()
            var remaining = value
            while (remaining > 0L) {
                out.write((remaining and 0xffL).toInt())
                remaining = remaining ushr 8
            }
            var encoded = out.toByteArray()
            if ((encoded.last().toInt() and 0x80) != 0) encoded += byteArrayOf(0)
            return pushData(encoded)
        }

        private fun pushData(data: ByteArray): ByteArray {
            require(data.size <= 75) { "coinbase data push exceeds the direct-push range" }
            return byteArrayOf(data.size.toByte()) + data
        }

        private fun merkleRoot(leaves: List<ByteArray>): ByteArray {
            require(leaves.isNotEmpty() && leaves.all { it.size == 32 })
            var level = leaves.map { it.copyOf() }
            while (level.size > 1) {
                val next = ArrayList<ByteArray>((level.size + 1) / 2)
                var index = 0
                while (index < level.size) {
                    val right = if (index + 1 < level.size) level[index + 1] else level[index]
                    next.add(sha256d(level[index] + right))
                    index += 2
                }
                level = next
            }
            return level.single()
        }

        private fun decodeHashDisplay(value: String): ByteArray {
            val decoded = decodeHex(value)
            require(decoded.size == 32) { "block hash must be 32 bytes" }
            return decoded.reversedArray()
        }

        private fun hashDisplay(internal: ByteArray): String =
            internal.reversedArray().joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private fun decodeHex(value: String): ByteArray {
            require(value.length % 2 == 0 && value.all {
                it in '0'..'9' || it.lowercaseChar() in 'a'..'f'
            }) { "invalid hexadecimal field" }
            return ByteArray(value.length / 2) { index ->
                value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        }

        private fun sha256d(data: ByteArray): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            return digest.digest(digest.digest(data))
        }

        private fun putUint32LE(target: ByteArray, offset: Int, value: Long) {
            require(value in 0..0xffffffffL)
            repeat(4) { target[offset + it] = (value ushr (8 * it)).toByte() }
        }

        private fun writeUint32LE(out: ByteArrayOutputStream, value: Long) {
            require(value in 0..0xffffffffL)
            repeat(4) { out.write((value ushr (8 * it)).toInt() and 0xff) }
        }

        private fun writeUint64LE(out: ByteArrayOutputStream, value: Long) {
            require(value >= 0L)
            repeat(8) { out.write((value ushr (8 * it)).toInt() and 0xff) }
        }

        private fun compactSizeLength(value: Int): Long = when {
            value < 253 -> 1L
            value <= 0xffff -> 3L
            else -> 5L
        }

        private fun writeCompactSize(out: ByteArrayOutputStream, value: Long) {
            require(value >= 0L)
            when {
                value < 253L -> out.write(value.toInt())
                value <= 0xffffL -> {
                    out.write(253)
                    out.write(value.toInt() and 0xff)
                    out.write((value ushr 8).toInt() and 0xff)
                }
                value <= 0xffffffffL -> {
                    out.write(254)
                    writeUint32LE(out, value)
                }
                else -> {
                    out.write(255)
                    repeat(8) { out.write((value ushr (8 * it)).toInt() and 0xff) }
                }
            }
        }
    }
}

/** Strict Bitcoin transaction parser used to derive txid from stripped bytes and wtxid from wire bytes. */
private object BitcoinTransactionHash {
    data class Hashes(val txidInternal: ByteArray, val wtxidInternal: ByteArray, val hasWitness: Boolean, val strippedSize: Int)

    fun calculate(raw: ByteArray): Hashes {
        require(raw.size in 10..4_000_000) { "serialized transaction size is invalid" }
        val cursor = Cursor(raw)
        val stripped = ByteArrayOutputStream(raw.size)
        val version = cursor.take(4)
        stripped.write(version)

        val hasWitness = raw.size >= 6 && raw[4] == 0.toByte() && raw[5] != 0.toByte()
        if (hasWitness) {
            val marker = cursor.take(2)
            require(marker[0] == 0.toByte() && marker[1] == 1.toByte()) {
                "transaction uses an unsupported witness flag"
            }
        }

        val inputCount = cursor.copyCompactSize(stripped)
        require(inputCount in 1L..100_000L) { "transaction input count is invalid" }
        repeat(inputCount.toInt()) {
            cursor.copy(36, stripped) // prevout hash and index
            cursor.copyCompactSize(stripped) // scriptSig length
            val scriptLength = cursor.lastCompactSize
            cursor.copy(scriptLength.toInt(), stripped)
            cursor.copy(4, stripped) // sequence
        }

        val outputCount = cursor.copyCompactSize(stripped)
        require(outputCount in 1L..100_000L) { "transaction output count is invalid" }
        repeat(outputCount.toInt()) {
            cursor.copy(8, stripped) // value
            cursor.copyCompactSize(stripped) // scriptPubKey length
            val scriptLength = cursor.lastCompactSize
            cursor.copy(scriptLength.toInt(), stripped)
        }

        if (hasWitness) {
            repeat(inputCount.toInt()) {
                val itemCount = cursor.readCompactSize()
                require(itemCount <= 100_000L) { "transaction witness stack is too large" }
                repeat(itemCount.toInt()) {
                    val itemSize = cursor.readCompactSize()
                    cursor.skip(itemSize.toInt())
                }
            }
        }

        val lockTime = cursor.take(4)
        require(cursor.position == raw.size) { "trailing bytes after serialized transaction" }
        stripped.write(lockTime)
        val strippedBytes = stripped.toByteArray()
        val txid = sha256d(strippedBytes)
        val wtxid = if (hasWitness) sha256d(raw) else txid.copyOf()
        return Hashes(txid, wtxid, hasWitness, strippedBytes.size)
    }

    private class Cursor(private val bytes: ByteArray) {
        var position: Int = 0
            private set
        var lastCompactSize: Long = 0L
            private set

        fun take(count: Int): ByteArray {
            require(count >= 0 && position <= bytes.size - count) { "truncated transaction" }
            return bytes.copyOfRange(position, position + count).also { position += count }
        }

        fun skip(count: Int) { take(count) }

        fun copy(count: Int, output: ByteArrayOutputStream) { output.write(take(count)) }

        fun copyCompactSize(output: ByteArrayOutputStream): Long {
            val start = position
            val value = readCompactSize()
            output.write(bytes, start, position - start)
            lastCompactSize = value
            return value
        }

        fun readCompactSize(): Long {
            val first = take(1)[0].toInt() and 0xff
            val value = when (first) {
                in 0..252 -> first.toLong()
                253 -> {
                    val raw = take(2)
                    val decoded = (raw[0].toInt() and 0xff).toLong() or
                        ((raw[1].toInt() and 0xff).toLong() shl 8)
                    require(decoded >= 253L) { "non-canonical CompactSize integer" }
                    decoded
                }
                254 -> {
                    val raw = take(4)
                    var decoded = 0L
                    repeat(4) { decoded = decoded or ((raw[it].toLong() and 0xffL) shl (8 * it)) }
                    require(decoded > 0xffffL) { "non-canonical CompactSize integer" }
                    decoded
                }
                else -> {
                    val raw = take(8)
                    require((raw[7].toInt() and 0x80) == 0) { "CompactSize value exceeds signed implementation range" }
                    var decoded = 0L
                    repeat(8) { decoded = decoded or ((raw[it].toLong() and 0xffL) shl (8 * it)) }
                    require(decoded > 0xffffffffL) { "non-canonical CompactSize integer" }
                    decoded
                }
            }
            require(value <= Int.MAX_VALUE.toLong()) { "CompactSize value exceeds parser limits" }
            lastCompactSize = value
            return value
        }
    }

    private fun sha256d(data: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(digest.digest(data))
    }
}
