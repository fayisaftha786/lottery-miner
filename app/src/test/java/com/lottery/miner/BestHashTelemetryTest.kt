package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BestHashTelemetryTest {
    @Test
    fun comparesDisplayedHashesAsUnsignedBigEndian256BitNumbers() {
        val lower = ByteArray(32).also { it[0] = 0x00; it[31] = 0xff.toByte() }
        val higher = ByteArray(32).also { it[0] = 0x01; it[31] = 0x00 }
        assertTrue(Sha256dHashOrder.compareDisplayOrder(lower, higher) < 0)
        assertTrue(Sha256dHashOrder.compareDisplayOrder(higher, lower) > 0)
        assertEquals(0, Sha256dHashOrder.compareDisplayOrder(lower, lower.copyOf()))
    }

    @Test
    fun formatsHashInConventionalDisplayOrder() {
        val hash = ByteArray(32).also {
            it[0] = 0x00
            it[1] = 0x01
            it[31] = 0xff.toByte()
        }
        assertEquals("0001" + "00".repeat(29) + "ff", Sha256dHashOrder.toHex(hash))
    }

    @Test
    fun sessionBestHashOnlyMovesDownAndResetsWithSession() {
        P2pSoloState.reset(8)
        val higher = "10" + "00".repeat(31)
        val lower = "0f" + "ff".repeat(31)
        val smallest = "00" + "ff".repeat(31)

        assertTrue(P2pSoloState.considerBestHash(higher, 1.0, 7L, 100L, 1L))
        assertFalse(P2pSoloState.considerBestHash(higher, 1.0, 8L, 100L, 1L))
        assertTrue(P2pSoloState.considerBestHash(lower, 2.0, 9L, 100L, 2L))
        assertTrue(P2pSoloState.considerBestHash(smallest, 3.0, 10L, 101L, 1L))
        assertEquals(smallest, P2pSoloState.bestHashDisplay)
        assertEquals(10L, P2pSoloState.bestHashNonce)
        assertEquals(101L, P2pSoloState.bestHashCandidateHeight)
        assertEquals(1L, P2pSoloState.bestHashExtraNonce)

        P2pSoloState.reset(8)
        assertEquals("", P2pSoloState.bestHashDisplay)
        assertEquals(0.0, P2pSoloState.bestHashDiff, 0.0)
        assertEquals(null, P2pSoloState.bestHashNonce)
    }
}
