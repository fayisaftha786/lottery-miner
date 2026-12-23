package com.lottery.miner

object Native {
    init {
        System.loadLibrary("minercore")
    }

    /** Returns 1 if ARM hardware SHA-256 is used, 0 for software, -1 if the built-in self-test failed. */
    external fun initCore(): Int

    /** 2 when the self-tested, measured-faster 2-way interleaved scan loop is active, otherwise 1. */
    external fun interleaveWays(): Int

    /**
     * Scans nonces [start, start+count). Returns number of shares found (nonces in [found]).
     * best[0] = best share difficulty, best[1] = its nonce, best[2] = extra hits beyond found buffer.
     */
    external fun scan(
        header: ByteArray, start: Int, count: Int, target: ByteArray,
        found: IntArray, best: DoubleArray
    ): Int

    /** Scans a non-wrapping arithmetic progression: start, start+stride, ... */
    external fun scanStrided(
        header: ByteArray, start: Long, stride: Long, count: Int, target: ByteArray,
        found: IntArray, best: DoubleArray
    ): Int

    /**
     * Scans a non-wrapping nonce progression and returns its exact best hash
     * in display-order big-endian bytes, alongside the existing difficulty/nonce outputs.
     */
    external fun scanStridedWithBestHash(
        header: ByteArray, start: Long, stride: Long, count: Int, target: ByteArray,
        found: IntArray, best: DoubleArray, bestHashDisplay: ByteArray
    ): Int

    /** Double SHA-256 of an 80 byte header (digest in internal byte order). */
    external fun sha256dHeader(header: ByteArray): ByteArray
}
