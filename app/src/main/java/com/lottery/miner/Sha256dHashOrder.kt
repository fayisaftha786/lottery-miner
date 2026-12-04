package com.lottery.miner

/**
 * Exact unsigned comparison helpers for SHA256d hashes in the conventional
 * display order (most-significant byte first). No BigInteger or floating-point
 * conversion is used to decide which hash is smaller.
 */
internal object Sha256dHashOrder {
    fun compareDisplayOrder(left: ByteArray, right: ByteArray): Int {
        require(left.size == 32 && right.size == 32) { "SHA256d hashes must be 32 bytes" }
        for (index in 0 until 32) {
            val a = left[index].toInt() and 0xff
            val b = right[index].toInt() and 0xff
            if (a != b) return a.compareTo(b)
        }
        return 0
    }

    fun toHex(displayOrderHash: ByteArray): String {
        require(displayOrderHash.size == 32) { "SHA256d hash must be 32 bytes" }
        val chars = CharArray(64)
        val alphabet = "0123456789abcdef"
        displayOrderHash.forEachIndexed { index, value ->
            val unsigned = value.toInt() and 0xff
            chars[index * 2] = alphabet[unsigned ushr 4]
            chars[index * 2 + 1] = alphabet[unsigned and 0x0f]
        }
        return String(chars)
    }
}
