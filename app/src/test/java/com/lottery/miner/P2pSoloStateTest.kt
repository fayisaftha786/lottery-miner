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

    @Test fun candidateLaneCountsMustMatchCandidateTotalAndSurviveStop() {
        P2pSoloState.reset(8)
        val laneCounts = List(NonceLanes.DEFAULT_LANES) { index ->
            if (index % 10 == 0) 10L else 0L
        }

        val workerCounts = listOf(20L, 15L, 15L, 10L, 10L, 10L, 10L, 10L)
        P2pSoloState.updateCandidateProgress(laneCounts.sum(), laneCounts, workerCounts)

        assertEquals(100L, P2pSoloState.currentCandidateHashes)
        assertEquals(100L, P2pSoloState.laneHashes.sum())
        assertEquals(100L, P2pSoloState.workerHashes.sum())
        assertEquals(workerCounts, P2pSoloState.workerHashes)
        assertEquals(10, P2pSoloState.progressedLanes)

        P2pSoloState.stop("Peer quorum lost")
        assertEquals(100L, P2pSoloState.currentCandidateHashes)
        assertEquals(100L, P2pSoloState.laneHashes.sum())
        assertEquals(100L, P2pSoloState.workerHashes.sum())
        assertEquals(10, P2pSoloState.progressedLanes)
    }

    @Test fun candidateIdentityAndScanOutcomeResetBetweenSessions() {
        P2pSoloState.reset(8)
        P2pSoloState.currentCandidateHeight = 978_500L
        P2pSoloState.currentCandidateParentHash = "0123456789abcdef".repeat(4)
        P2pSoloState.currentCandidateExtraNonce = 7L
        P2pSoloState.currentCandidateScanStatus = "STALE_TIP_CANCELLED"

        P2pSoloState.reset(4)

        assertEquals(0L, P2pSoloState.currentCandidateHeight)
        assertEquals("", P2pSoloState.currentCandidateParentHash)
        assertEquals(0L, P2pSoloState.currentCandidateExtraNonce)
        assertEquals(NonceLanes.NONCE_SPACE, P2pSoloState.currentCandidateExpectedHashes)
        assertEquals("NOT_STARTED", P2pSoloState.currentCandidateScanStatus)
        assertEquals(4, P2pSoloState.candidateWorkerCount)
    }

    @Test fun candidateProgressRejectsMismatchedLaneTotals() {
        P2pSoloState.reset(8)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            P2pSoloState.updateCandidateProgress(
                100L,
                List(NonceLanes.DEFAULT_LANES) { 0L },
                List(8) { 0L }
            )
        }
    }

    @Test fun candidateProgressRejectsCountsOutsideTheAssignedNonceDomain() {
        P2pSoloState.reset(8)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            P2pSoloState.updateCandidateProgress(
                NonceLanes.NONCE_SPACE + 1L,
                List(NonceLanes.DEFAULT_LANES) { 0L },
                List(8) { 0L }
            )
        }

        P2pSoloState.reset(8)
        val lanes = NonceLanes()
        val laneCounts = (0 until NonceLanes.DEFAULT_LANES)
            .map(lanes::nonceCount).toMutableList()
        laneCounts[0]++
        laneCounts[1]--
        val workerCounts = List(7) { NonceLanes.NONCE_SPACE / 8L } +
            (NonceLanes.NONCE_SPACE / 8L)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            P2pSoloState.updateCandidateProgress(
                NonceLanes.NONCE_SPACE,
                laneCounts,
                workerCounts
            )
        }
    }

    @Test fun candidateProgressRejectsMismatchedWorkerTotals() {
        P2pSoloState.reset(8)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            P2pSoloState.updateCandidateProgress(
                100L,
                List(NonceLanes.DEFAULT_LANES) { if (it == 0) 100L else 0L },
                List(8) { 0L }
            )
        }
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
