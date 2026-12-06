package com.lottery.miner

import java.math.BigInteger

/**
 * Immutable Bitcoin header/block work unit consumed by the shared native nonce scanner.
 * Implementations must serialize the exact same transaction set represented by the header.
 */
interface BitcoinWorkCandidate {
    val headerWithoutNonce: ByteArray
    val target: BigInteger
    fun serializeBlock(nonce: Long): ByteArray
}
