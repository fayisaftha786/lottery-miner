package com.lottery.miner

import java.io.ByteArrayOutputStream

/**
 * Bitcoin inventory announcements and requested block serving.
 * An inv write is not block acceptance; the complete block is sent only after getdata.
 */
object BitcoinP2pBlockRelay {
    const val MSG_BLOCK = 2L
    const val MSG_WITNESS_BLOCK = 0x40000002L

    data class Inventory(val type: Long, val hashInternal: ByteArray)
    data class Result(
        val blockHash: String,
        val attemptedPeers: Int,
        val announcedPeers: Int,
        val failedPeers: List<Int>
    )

    data class UnsolicitedPushResult(
        val blockHash: String,
        val attemptedPeers: Int,
        val pushedPeers: Int,
        val failedPeers: List<Int>
    )

    internal data class PreparedAnnouncement(val blockHash: String, val payload: ByteArray)
    internal data class PreparedHeadersResponse(val count: Int, val payload: ByteArray)

    internal data class CoinbaseDetails(
        val height: Long,
        val amountSats: Long,
        val payoutScript: ByteArray,
        val txidInternal: ByteArray
    )

    data class VerifiedCandidatePayout(
        val blockHash: String,
        val transactionId: String,
        val height: Long,
        val amountSats: Long,
        val payoutScriptHex: String
    )

    fun announce(found: HundredLaneSha256dScanner.FoundBlock, peers: List<BitcoinP2pPeer>): Result {
        require(peers.isNotEmpty()) { "at least one connected Mainnet peer is required" }
        val prepared = prepareAnnouncement(found.blockBytes)
        val payload = prepared.payload
        var announced = 0
        val failed = ArrayList<Int>()
        peers.forEachIndexed { index, peer ->
            try {
                peer.send("inv", payload)
                announced++
            } catch (_: Exception) {
                failed.add(index)
            }
        }
        return Result(prepared.blockHash, peers.size, announced, failed)
    }

    /**
     * Miner broadcast path: push the exact validated block to full-node peers.
     * A successful socket write is only a relay attempt, never proof of acceptance.
     */
    fun pushUnsolicitedBlock(
        found: HundredLaneSha256dScanner.FoundBlock,
        peers: List<BitcoinP2pPeer>
    ): UnsolicitedPushResult = pushUnsolicitedBlockInternal(
        found.blockBytes,
        peers,
        enforceMainnetPowLimit = true
    )

    /** Isolated regtest-only entry point for Bitcoin Core P2P acceptance tests. */
    internal fun pushUnsolicitedBlockForRegtest(
        found: HundredLaneSha256dScanner.FoundBlock,
        peer: BitcoinP2pPeer
    ): UnsolicitedPushResult = pushUnsolicitedBlockInternal(
        found.blockBytes,
        listOf(peer),
        enforceMainnetPowLimit = false
    )

    private fun pushUnsolicitedBlockInternal(
        blockBytes: ByteArray,
        peers: List<BitcoinP2pPeer>,
        enforceMainnetPowLimit: Boolean
    ): UnsolicitedPushResult {
        require(peers.isNotEmpty()) { "at least one block-serving full-node peer is required" }
        val header = validateCandidateBlock(blockBytes, enforceMainnetPowLimit)
        var pushed = 0
        val failed = ArrayList<Int>()
        peers.forEachIndexed { index, peer ->
            try {
                peer.send("block", blockBytes)
                pushed++
            } catch (_: Exception) {
                failed.add(index)
            }
        }
        return UnsolicitedPushResult(header.hashDisplay, peers.size, pushed, failed)
    }

    /** Validate the exact serialized block and prepare the inventory vector used by production relay. */
    internal fun prepareAnnouncement(
        blockBytes: ByteArray,
        enforceMainnetPowLimit: Boolean = true
    ): PreparedAnnouncement {
        val header = validateCandidateBlock(blockBytes, enforceMainnetPowLimit)
        return PreparedAnnouncement(
            header.hashDisplay,
            buildInventoryPayload(listOf(Inventory(MSG_BLOCK, header.hashInternal)))
        )
    }

    /**
     * Respond to a peer's getheaders locator only when it contains this candidate's
     * exact parent (and its optional stop hash permits the candidate). No unrelated
     * or fabricated chain history is returned.
     */
    internal fun prepareHeadersResponse(
        requestPayload: ByteArray,
        candidateBlock: ByteArray,
        enforceMainnetPowLimit: Boolean = true
    ): PreparedHeadersResponse {
        val request = BitcoinP2pSync.parseGetHeadersRequest(requestPayload)
        val header = validateCandidateBlock(candidateBlock, enforceMainnetPowLimit)
        val zeroStop = request.stopHashInternal.all { it == 0.toByte() }
        val parentKnown = request.locatorHashesInternal.any {
            it.contentEquals(header.previousHash)
        }
        val stopAllowsCandidate = zeroStop || request.stopHashInternal.contentEquals(header.hashInternal)
        val responseHeaders = if (parentKnown && stopAllowsCandidate) listOf(header.raw) else emptyList()
        return PreparedHeadersResponse(
            responseHeaders.size,
            BitcoinP2pSync.buildHeaders(responseHeaders)
        )
    }

    /**
     * Full local audit for the coinbase-only block this phone constructed.
     * Confirms the exact candidate header, SHA256d target, BIP34 height, sole
     * coinbase transaction, Merkle root, expected payout script, and exact
     * subsidy. This does not replace validation by independent Bitcoin full nodes.
     */
    fun verifyCandidatePayout(
        blockBytes: ByteArray,
        expectedHeight: Long,
        expectedHeaderPrefix: ByteArray,
        expectedCoinbaseTransaction: ByteArray,
        payoutAddress: String
    ): VerifiedCandidatePayout = verifyCandidatePayoutInternal(
        blockBytes,
        expectedHeight,
        expectedHeaderPrefix,
        expectedCoinbaseTransaction,
        payoutAddress,
        enforceMainnetPowLimit = true
    )

    /** Regtest-only payout verification; never used by the Mainnet mining service. */
    internal fun verifyCandidatePayoutForRegtest(
        blockBytes: ByteArray,
        expectedHeight: Long,
        expectedHeaderPrefix: ByteArray,
        expectedCoinbaseTransaction: ByteArray,
        payoutAddress: String
    ): VerifiedCandidatePayout = verifyCandidatePayoutInternal(
        blockBytes,
        expectedHeight,
        expectedHeaderPrefix,
        expectedCoinbaseTransaction,
        payoutAddress,
        enforceMainnetPowLimit = false
    )

    private fun verifyCandidatePayoutInternal(
        blockBytes: ByteArray,
        expectedHeight: Long,
        expectedHeaderPrefix: ByteArray,
        expectedCoinbaseTransaction: ByteArray,
        payoutAddress: String,
        enforceMainnetPowLimit: Boolean
    ): VerifiedCandidatePayout {
        require(expectedHeight > 0L)
        require(expectedHeaderPrefix.size == 76) { "candidate header prefix must be 76 bytes" }
        require(blockBytes.size >= 81) { "candidate block is truncated" }
        val header = BitcoinHeader.parseAndCheck(blockBytes.copyOfRange(0, 80), enforceMainnetPowLimit)
        require(header.raw.copyOfRange(0, 76).contentEquals(expectedHeaderPrefix)) {
            "candidate header metadata changed after scanning"
        }
        require(header.version >= BitcoinMainnetHeaderRules.minimumBlockVersion(expectedHeight)) {
            "candidate block version is below the activated Mainnet version floor"
        }

        val (transactionCount, countBytes) = BitcoinP2pCodec.decodeCompactSize(blockBytes, 80)
        require(transactionCount == 1L) { "the phone candidate must contain exactly one coinbase transaction" }
        require(blockBytes.size > 80 + countBytes) { "coinbase transaction is missing" }
        val transaction = blockBytes.copyOfRange(80 + countBytes, blockBytes.size)
        require(transaction.contentEquals(expectedCoinbaseTransaction)) {
            "serialized block coinbase differs from the exact coinbase transaction used to build the candidate header"
        }
        val coinbase = inspectCoinbaseOnlyTransaction(transaction)
        require(coinbase.height == expectedHeight) {
            "coinbase BIP34 height differs from the candidate block height"
        }
        val expectedScript = BitcoinCoinbaseTemplate.payoutScriptForAddress(payoutAddress)
        require(coinbase.payoutScript.contentEquals(expectedScript)) {
            "coinbase output does not pay the configured Bitcoin address"
        }
        val expectedSubsidy = BitcoinCoinbaseTemplate.subsidyForHeight(expectedHeight)
        require(coinbase.amountSats == expectedSubsidy) {
            "coinbase output amount differs from the exact no-fee block subsidy"
        }
        require(coinbase.txidInternal.contentEquals(header.merkleRoot)) {
            "coinbase transaction ID does not match the block header Merkle root"
        }
        return VerifiedCandidatePayout(
            blockHash = header.hashDisplay,
            transactionId = coinbase.txidInternal.reversedArray().joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            },
            height = expectedHeight,
            amountSats = coinbase.amountSats,
            payoutScriptHex = coinbase.payoutScript.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        )
    }

    fun serveGetData(
        peer: BitcoinP2pPeer,
        payload: ByteArray,
        blockBytes: ByteArray
    ): Boolean {
        val header = validateCandidateBlock(blockBytes)
        val requested = parseInventoryPayload(payload)
        val match = requested.any {
            (it.type == MSG_BLOCK || it.type == MSG_WITNESS_BLOCK) &&
                it.hashInternal.contentEquals(header.hashInternal)
        }
        if (match) peer.send("block", blockBytes)
        return match
    }

    fun buildInventoryPayload(items: List<Inventory>): ByteArray {
        require(items.size <= 50_000) { "too many inventory items" }
        require(items.all { it.type in 0..0xffffffffL && it.hashInternal.size == 32 }) {
            "invalid inventory vector"
        }
        val out = ByteArrayOutputStream(9 + items.size * 36)
        out.write(BitcoinP2pCodec.encodeCompactSize(items.size.toLong()))
        items.forEach {
            writeUint32LE(out, it.type)
            out.write(it.hashInternal)
        }
        return out.toByteArray()
    }

    fun parseInventoryPayload(payload: ByteArray): List<Inventory> {
        val (count, countBytes) = BitcoinP2pCodec.decodeCompactSize(payload)
        require(count <= 50_000) { "invalid inventory count" }
        val required = count * 36L
        require(required <= payload.size.toLong() - countBytes) { "truncated inventory payload" }
        require(countBytes + required == payload.size.toLong()) { "trailing inventory bytes" }
        var offset = countBytes
        val result = ArrayList<Inventory>(count.toInt())
        repeat(count.toInt()) {
            val type = readUint32LE(payload, offset)
            offset += 4
            result.add(Inventory(type, payload.copyOfRange(offset, offset + 32)))
            offset += 32
        }
        return result
    }

    private fun validateCandidateBlock(
        block: ByteArray,
        enforceMainnetPowLimit: Boolean = true
    ): BitcoinHeader.Parsed {
        require(block.size in 81..4_000_000) { "serialized block is outside Mainnet size bound" }
        val header = BitcoinHeader.parseAndCheck(block.copyOfRange(0, 80), enforceMainnetPowLimit)
        val (transactionCount, countBytes) = BitcoinP2pCodec.decodeCompactSize(block, 80)
        require(transactionCount == 1L) { "relay path accepts coinbase-only blocks only" }
        require(block.size > 80 + countBytes) { "coinbase transaction is missing" }
        val transaction = block.copyOfRange(80 + countBytes, block.size)
        val txidInternal = validateCoinbaseOnlyTransaction(transaction)
        require(txidInternal.contentEquals(header.merkleRoot)) {
            "coinbase txid does not match the block header Merkle root"
        }
        return header
    }

    /**
     * Strict parser for the coinbase-only transaction format emitted by this app.
     * It checks a single null-prevout input, BIP34-style positive height prefix,
     * bounded scriptSig, one capped payout output, canonical CompactSize fields,
     * locktime and absence of trailing bytes.
     *
     * Returns the txid in Bitcoin internal/wire byte order.
     */
    internal fun validateCoinbaseOnlyTransaction(transaction: ByteArray): ByteArray =
        inspectCoinbaseOnlyTransaction(transaction).txidInternal

    internal fun inspectCoinbaseOnlyTransaction(transaction: ByteArray): CoinbaseDetails {
        require(transaction.size in 10..100_000) { "coinbase transaction size is outside safe bounds" }
        var offset = 0
        require(transaction.size - offset >= 4) { "coinbase transaction version is truncated" }
        offset += 4

        val (inputCount, inputCountBytes) = BitcoinP2pCodec.decodeCompactSize(transaction, offset)
        offset += inputCountBytes
        require(inputCount == 1L) { "coinbase-only transaction must contain exactly one input" }
        require(offset <= transaction.size - 36) { "coinbase prevout is truncated" }
        require(transaction.copyOfRange(offset, offset + 32).all { it == 0.toByte() }) {
            "coinbase prevout hash must be null"
        }
        offset += 32
        require(readUint32LE(transaction, offset) == 0xffffffffL) {
            "coinbase prevout index must be 0xffffffff"
        }
        offset += 4

        val (scriptLength, scriptLengthBytes) = BitcoinP2pCodec.decodeCompactSize(transaction, offset)
        offset += scriptLengthBytes
        require(scriptLength in 2L..100L && scriptLength <= transaction.size - offset) {
            "coinbase scriptSig must be 2..100 bytes and fully present"
        }
        val scriptSig = transaction.copyOfRange(offset, offset + scriptLength.toInt())
        val candidateHeight = validateBip34HeightPrefix(scriptSig)
        offset += scriptLength.toInt()

        require(transaction.size - offset >= 4) { "coinbase sequence is truncated" }
        require(readUint32LE(transaction, offset) == 0xffffffffL) {
            "coinbase sequence must be final"
        }
        offset += 4

        val (outputCount, outputCountBytes) = BitcoinP2pCodec.decodeCompactSize(transaction, offset)
        offset += outputCountBytes
        require(outputCount == 1L) { "coinbase-only candidate must contain exactly one payout output" }
        require(transaction.size - offset >= 8) { "coinbase output value is truncated" }
        val valueSats = readUint64LE(transaction, offset)
        val allowedSubsidy = BitcoinCoinbaseTemplate.subsidyForHeight(candidateHeight)
        require(valueSats in 0L..allowedSubsidy) {
            "coinbase-only output exceeds the subsidy for its BIP34 height"
        }
        offset += 8

        val (scriptPubKeyLength, scriptPubKeyLengthBytes) =
            BitcoinP2pCodec.decodeCompactSize(transaction, offset)
        offset += scriptPubKeyLengthBytes
        require(scriptPubKeyLength in 2L..10_000L &&
            scriptPubKeyLength <= transaction.size - offset
        ) { "coinbase payout script is outside safe bounds" }
        val payoutScript = transaction.copyOfRange(offset, offset + scriptPubKeyLength.toInt())
        require(isSupportedMainnetPayoutScript(payoutScript)) {
            "coinbase payout script is not a supported Mainnet output template"
        }
        offset += scriptPubKeyLength.toInt()

        require(transaction.size - offset == 4) { "coinbase locktime is missing or transaction has trailing data" }
        require(readUint32LE(transaction, offset) == 0L) { "coinbase-only candidate locktime must be zero" }
        offset += 4
        require(offset == transaction.size)
        return CoinbaseDetails(
            height = candidateHeight,
            amountSats = valueSats,
            payoutScript = payoutScript,
            txidInternal = sha256d(transaction)
        )
    }

    private fun validateBip34HeightPrefix(scriptSig: ByteArray): Long {
        require(scriptSig.isNotEmpty()) { "coinbase scriptSig is missing the BIP34 height push" }
        val opcode = scriptSig[0].toInt() and 0xff

        // CScript serializes small positive integers with OP_1..OP_16,
        // not a one-byte data push. Larger heights use a minimal direct push
        // of the minimally encoded positive CScriptNum byte vector.
        if (opcode in 0x51..0x60) return (opcode - 0x50).toLong()

        require(opcode in 1..5) {
            "coinbase scriptSig does not start with a minimally pushed positive BIP34 height"
        }
        val pushLength = opcode
        require(pushLength + 1 <= scriptSig.size) { "BIP34 height push is truncated" }
        val number = scriptSig.copyOfRange(1, pushLength + 1)
        val mostSignificant = number.last().toInt() and 0xff
        require(mostSignificant and 0x80 == 0) { "BIP34 height must be a positive script number" }
        require(!(pushLength > 1 && mostSignificant == 0 &&
            (number[number.lastIndex - 1].toInt() and 0x80) == 0)
        ) { "BIP34 height number is not minimally encoded" }

        val height = number.reversed().fold(0L) { acc, byte ->
            (acc shl 8) or (byte.toLong() and 0xffL)
        }
        require(height > 16L && height <= 0xffffffffL) {
            "BIP34 heights 1..16 must use OP_1..OP_16 and height must fit uint32"
        }
        return height
    }

    private fun isSupportedMainnetPayoutScript(script: ByteArray): Boolean {
        if (script.size == 25) {
            return script[0] == 0x76.toByte() && script[1] == 0xa9.toByte() &&
                script[2] == 0x14.toByte() && script[23] == 0x88.toByte() &&
                script[24] == 0xac.toByte()
        }
        if (script.size == 23) {
            return script[0] == 0xa9.toByte() && script[1] == 0x14.toByte() &&
                script[22] == 0x87.toByte()
        }
        if (script.size !in 4..42) return false
        val versionOpcode = script[0].toInt() and 0xff
        val programLength = script[1].toInt() and 0xff
        val validKnownTemplate = when (versionOpcode) {
            0x00 -> programLength == 20 || programLength == 32
            0x51 -> programLength == 32 // Taproot v1 is defined only for a 32-byte program.
            else -> false // Unknown witness versions are not accepted as payout destinations.
        }
        return validKnownTemplate && script.size == programLength + 2
    }


    private fun readUint64LE(bytes: ByteArray, offset: Int): Long {
        require(offset >= 0 && offset <= bytes.size - 8)
        var value = 0L
        repeat(8) { value = value or ((bytes[offset + it].toLong() and 0xffL) shl (8 * it)) }
        return value
    }

    private fun sha256d(data: ByteArray): ByteArray {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        return digest.digest(digest.digest(data))
    }

    private fun writeUint32LE(out: ByteArrayOutputStream, value: Long) {
        repeat(4) { out.write((value ushr (8 * it)).toInt() and 0xff) }
    }

    private fun readUint32LE(bytes: ByteArray, offset: Int): Long {
        require(offset >= 0 && offset <= bytes.size - 4)
        var value = 0L
        repeat(4) { value = value or ((bytes[offset + it].toLong() and 0xffL) shl (8 * it)) }
        return value
    }
}
