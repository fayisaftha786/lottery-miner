package com.lottery.miner

import java.io.ByteArrayOutputStream

/** Bounded Bitcoin P2P getheaders/headers primitives. Hashes use wire/internal byte order. */
object BitcoinP2pSync {
    const val MAX_HEADERS_PER_MESSAGE = 2_000
    const val MSG_BLOCK = 2
    const val PROTOCOL_VERSION = 70_016

    data class GetHeadersRequest(
        val protocolVersion: Long,
        val locatorHashesInternal: List<ByteArray>,
        val stopHashInternal: ByteArray
    )

    fun parseGetHeadersRequest(payload: ByteArray): GetHeadersRequest {
        require(payload.size >= 4) { "getheaders protocol version is truncated" }
        val protocolVersion = readUint32LE(payload, 0)
        val (count, countBytes) = BitcoinP2pCodec.decodeCompactSize(payload, 4)
        require(count <= 101L) { "getheaders locator exceeds the 101-hash limit" }
        var offset = 4 + countBytes
        require(count * 32L <= payload.size.toLong() - offset - 32L) {
            "getheaders locator hashes are truncated"
        }
        val locators = ArrayList<ByteArray>(count.toInt())
        repeat(count.toInt()) {
            locators.add(payload.copyOfRange(offset, offset + 32))
            offset += 32
        }
        require(payload.size - offset == 32) { "getheaders stop hash is missing or has trailing data" }
        return GetHeadersRequest(protocolVersion, locators, payload.copyOfRange(offset, offset + 32))
    }

    /** Build a BIP130 headers message; each entry must end with a zero tx-count CompactSize. */
    fun buildHeaders(headers: List<ByteArray>): ByteArray {
        require(headers.size <= MAX_HEADERS_PER_MESSAGE) { "too many headers in response" }
        require(headers.all { it.size == 80 }) { "each response header must be exactly 80 bytes" }
        val out = ByteArrayOutputStream(9 + headers.size * 81)
        out.write(BitcoinP2pCodec.encodeCompactSize(headers.size.toLong()))
        headers.forEach {
            out.write(it)
            out.write(0) // headers messages always carry a zero transaction count per entry
        }
        return out.toByteArray()
    }

    fun buildGetHeaders(locatorHashesInternal: List<ByteArray>, stopHashInternal: ByteArray = ByteArray(32)): ByteArray {
        require(locatorHashesInternal.isNotEmpty() && locatorHashesInternal.size <= 101) {
            "header locator must contain 1..101 hashes"
        }
        require(locatorHashesInternal.all { it.size == 32 }) { "locator hashes must be 32 bytes" }
        require(stopHashInternal.size == 32) { "stop hash must be 32 bytes" }
        val out = ByteArrayOutputStream(4 + 9 + locatorHashesInternal.size * 32 + 32)
        writeUint32LE(out, PROTOCOL_VERSION.toLong())
        out.write(BitcoinP2pCodec.encodeCompactSize(locatorHashesInternal.size.toLong()))
        locatorHashesInternal.forEach { out.write(it) }
        out.write(stopHashInternal)
        return out.toByteArray()
    }

    /**
     * Checks message bounds, each header's encoded PoW, and the required zero
     * transaction-count field. This does NOT validate linkage, expected nBits,
     * MTP, deployment state, chainwork selection, or reorgs.
     */
    fun parseHeaders(payload: ByteArray, verifyProofOfWork: Boolean = true): List<ByteArray> {
        val (count, countBytes) = BitcoinP2pCodec.decodeCompactSize(payload, 0)
        require(count <= MAX_HEADERS_PER_MESSAGE.toLong()) { "too many headers in one message" }
        var offset = countBytes
        val headers = ArrayList<ByteArray>(count.toInt())
        repeat(count.toInt()) {
            require(offset <= payload.size - 80) { "truncated block header in headers message" }
            val header = payload.copyOfRange(offset, offset + 80)
            if (verifyProofOfWork) BitcoinHeader.parseAndCheck(header)
            offset += 80
            val (txCount, txCountBytes) = BitcoinP2pCodec.decodeCompactSize(payload, offset)
            require(txCount == 0L) { "headers message entries must have zero transaction count" }
            offset += txCountBytes
            headers.add(header)
        }
        require(offset == payload.size) { "trailing bytes in headers message" }
        return headers
    }

    fun buildGetDataForBlock(blockHashInternal: ByteArray): ByteArray {
        require(blockHashInternal.size == 32) { "block hash must be 32 bytes" }
        val out = ByteArrayOutputStream(37)
        out.write(1) // one inventory vector
        writeUint32LE(out, MSG_BLOCK.toLong())
        out.write(blockHashInternal)
        return out.toByteArray()
    }

    private fun readUint32LE(bytes: ByteArray, offset: Int): Long {
        require(offset >= 0 && offset <= bytes.size - 4) { "uint32 is truncated" }
        var value = 0L
        repeat(4) { value = value or ((bytes[offset + it].toLong() and 0xffL) shl (8 * it)) }
        return value
    }

    private fun writeUint32LE(out: ByteArrayOutputStream, value: Long) {
        require(value in 0..0xffffffffL)
        repeat(4) { out.write((value ushr (8 * it)).toInt() and 0xff) }
    }
}
