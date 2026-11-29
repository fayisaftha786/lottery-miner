package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class P2pSoloStateTest {
    @Test fun logRevisionChangesOnlyWhenLogSnapshotChanges() {
        P2pSoloState.reset(8)
        val before = P2pSoloState.logVersion

        P2pSoloState.log("startup event")
        assertEquals(before + 1L, P2pSoloState.logVersion)

        P2pSoloState.log("sync event")
        assertEquals(before + 2L, P2pSoloState.logVersion)
    }

    @Test fun screenLogSnapshotCanBeBoundedWithoutTruncatingDiagnosticsLog() {
        P2pSoloState.reset(8)
        repeat(25) { index -> P2pSoloState.log("event-$index") }

        val screenLines = P2pSoloState.logText(8).lines()
        val fullLines = P2pSoloState.logText().lines()

        assertEquals(8, screenLines.size)
        assertEquals(25, fullLines.size)
        assertTrue(screenLines.first().endsWith("event-24"))
        assertTrue(screenLines.last().endsWith("event-17"))
    }
}
