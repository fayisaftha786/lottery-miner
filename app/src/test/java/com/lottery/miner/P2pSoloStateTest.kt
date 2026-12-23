package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

class P2pSoloStateTest {
    @Test fun aNeverStartedCandidateIsNotReportedAsAnAccountingMismatch() {
        val idle = CandidateProgressSnapshot(
            hashes = 0L,
            expectedHashes = NonceLanes.NONCE_SPACE,
            candidateHeight = 0L,
            candidateParentHash = "",
            extraNonce = 0L,
            laneHashes = emptyList(),
            workerHashes = emptyList(),
            candidateWorkerCount = 8,
            scanStatus = "NOT_STARTED",
            progressedLanes = 0
        )

        assertEquals(CandidateAccountingStatus.NOT_APPLICABLE, idle.laneAccountingStatus())
        assertEquals(CandidateAccountingStatus.NOT_APPLICABLE, idle.workerAccountingStatus())
    }

    @Test fun aStartedCandidateWithZeroProgressHasValidZeroedAccounting() {
        P2pSoloState.reset(4)
        P2pSoloState.beginCandidateProgress(
            candidateHeight = 979_429L,
            candidateParentHash = "ab".repeat(32),
            extraNonce = 1L,
            workerCount = 4
        )
        P2pSoloState.updateCandidateProgress(
            candidateTotal = 0L,
            perLane = List(NonceLanes.DEFAULT_LANES) { 0L },
            perWorker = List(4) { 0L },
            scanStatus = "SCANNING"
        )

        val snapshot = P2pSoloState.candidateProgressSnapshot()
        assertEquals(CandidateAccountingStatus.PASS, snapshot.laneAccountingStatus())
        assertEquals(CandidateAccountingStatus.PASS, snapshot.workerAccountingStatus())
    }

    @Test fun missingCountersAfterCandidateStartAreARealMismatch() {
        val snapshot = CandidateProgressSnapshot(
            hashes = 10L,
            expectedHashes = NonceLanes.NONCE_SPACE,
            candidateHeight = 979_429L,
            candidateParentHash = "ab".repeat(32),
            extraNonce = 1L,
            laneHashes = List(NonceLanes.DEFAULT_LANES) { if (it == 0) 10L else 0L },
            workerHashes = listOf(10L, 0L),
            candidateWorkerCount = 2,
            scanStatus = "SCANNING",
            progressedLanes = 1
        )

        assertEquals(CandidateAccountingStatus.PASS, snapshot.laneAccountingStatus())
        assertEquals(CandidateAccountingStatus.PASS, snapshot.workerAccountingStatus())
        assertEquals(CandidateAccountingStatus.MISMATCH, snapshot.copy(laneHashes = emptyList()).laneAccountingStatus())
        assertEquals(CandidateAccountingStatus.MISMATCH, snapshot.copy(workerHashes = emptyList()).workerAccountingStatus())
    }

    @Test fun p2pLifecycleDistinguishesStartingRecoveryErrorAndStoppedSessions() {
        P2pSoloState.reset(8)
        assertEquals("STARTING", P2pSoloState.sessionLifecycle)
        assertTrue(P2pSoloState.sessionStartedAtMillis > 0L)

        P2pSoloState.updateSessionLifecycle("RECOVERING_PEERS")
        assertEquals("RECOVERING_PEERS", P2pSoloState.sessionLifecycle)
        P2pSoloState.updateSessionLifecycle("ERROR", "peer startup failed")
        P2pSoloState.stop("P2P miner stopped: peer startup failed")

        assertEquals("ERROR", P2pSoloState.sessionLifecycle)
        assertEquals("peer startup failed", P2pSoloState.sessionError)
        assertTrue(P2pSoloState.sessionStoppedAtMillis > 0L)
    }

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

    @Test fun candidateProgressSnapshotReturnsOneConsistentCopy() {
        P2pSoloState.reset(8)
        val parentHash = "ab".repeat(32)
        P2pSoloState.beginCandidateProgress(
            candidateHeight = 979_296L,
            candidateParentHash = parentHash,
            extraNonce = 9L,
            workerCount = 8
        )
        val lanes = List(NonceLanes.DEFAULT_LANES) { if (it == 0) 123L else 0L }
        val workers = listOf(20L, 18L, 17L, 16L, 15L, 14L, 13L, 10L)

        P2pSoloState.updateCandidateProgress(
            candidateTotal = 123L,
            perLane = lanes,
            perWorker = workers,
            scanStatus = "SCANNING"
        )

        val snapshot = P2pSoloState.candidateProgressSnapshot()
        assertEquals(123L, snapshot.hashes)
        assertEquals(NonceLanes.NONCE_SPACE, snapshot.expectedHashes)
        assertEquals(979_296L, snapshot.candidateHeight)
        assertEquals(parentHash, snapshot.candidateParentHash)
        assertEquals(9L, snapshot.extraNonce)
        assertEquals(123L, snapshot.laneHashes.sum())
        assertEquals(123L, snapshot.workerHashes.sum())
        assertEquals(8, snapshot.candidateWorkerCount)
        assertEquals("SCANNING", snapshot.scanStatus)
        assertEquals(1, snapshot.progressedLanes)
    }

    @Test fun candidateProgressSnapshotCannotMixConcurrentScannerUpdates() {
        P2pSoloState.reset(8)
        val start = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)

        val writer = Thread {
            try {
                start.await()
                for (count in 1L..2_000L) {
                    val workers = List(8) { worker ->
                        count / 8L + if (worker < (count % 8L).toInt()) 1L else 0L
                    }
                    P2pSoloState.updateCandidateProgress(
                        candidateTotal = count,
                        perLane = List(NonceLanes.DEFAULT_LANES) { lane ->
                            if (lane == 0) count else 0L
                        },
                        perWorker = workers,
                        scanStatus = "SCANNING"
                    )
                }
            } catch (problem: Throwable) {
                failure.compareAndSet(null, problem)
            } finally {
                finished.countDown()
            }
        }
        writer.start()
        start.countDown()

        while (finished.count > 0L) {
            try {
                val snapshot = P2pSoloState.candidateProgressSnapshot()
                assertEquals(snapshot.hashes, snapshot.laneHashes.sum())
                assertEquals(snapshot.hashes, snapshot.workerHashes.sum())
                assertEquals(snapshot.candidateWorkerCount, snapshot.workerHashes.size)
                assertEquals(NonceLanes.DEFAULT_LANES, snapshot.laneHashes.size)
            } catch (problem: Throwable) {
                failure.compareAndSet(null, problem)
                break
            }
            Thread.yield()
        }
        writer.join()
        failure.get()?.let { throw AssertionError("candidate diagnostics snapshot was inconsistent", it) }
    }

    @Test fun pairedCandidateAndAiSnapshotsCannotShowAFalseCounterRegression() {
        P2pSoloState.reset(1)
        val start = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val parentHash = "ab".repeat(32)
        val target = BitcoinHeader.compactToTarget(0x1d00ffffL)
        val agent = MiningAiAgent()

        val writer = Thread {
            try {
                start.await()
                for (generation in 1L..250L) {
                    val height = 979_000L + generation
                    val candidateId = "${height}:${parentHash}:0x1"
                    P2pSoloState.beginCandidateProgress(
                        candidateHeight = height,
                        candidateParentHash = parentHash,
                        extraNonce = 1L,
                        workerCount = 1
                    )
                    P2pSoloState.updateCandidateProgress(
                        candidateTotal = generation,
                        perLane = List(NonceLanes.DEFAULT_LANES) { if (it == 0) generation else 0L },
                        perWorker = listOf(generation),
                        scanStatus = "SCANNING"
                    )
                    val decision = agent.evaluate(
                        MiningAiInput(
                            candidateId = candidateId,
                            elapsedRealtimeMillis = generation * 1_000L,
                            safetyWorkerLimit = 1,
                            currentWorkerCount = 1,
                            hashrateHps = 100.0,
                            candidateHashes = generation,
                            candidateElapsedSeconds = generation.toDouble(),
                            connectedPeers = 2,
                            blockServingPeers = 1,
                            independentQuorumVerified = true,
                            target = target,
                            difficultyForecast = null,
                            selectedTipHeight = height - 1L,
                            selectedTipHash = parentHash,
                            candidateHeight = height,
                            candidateParentHash = parentHash,
                            candidateParentMatchesSelectedTip = true,
                            candidateExtraNonce = 1L
                        )
                    )
                    synchronized(P2pSoloState) {
                        P2pSoloState.miningAiSnapshot = decision
                        P2pSoloState.miningAiUpdatedAtMillis = generation
                    }
                    Thread.yield()
                }
            } catch (problem: Throwable) {
                failure.compareAndSet(null, problem)
            } finally {
                finished.countDown()
            }
        }
        writer.start()
        start.countDown()

        var comparableSamples = 0
        while (finished.count > 0L) {
            try {
                val snapshot = P2pSoloState.candidateDiagnosticsSnapshot()
                val ai = snapshot.miningAiDecision
                if (ai != null) {
                    val progress = snapshot.progress
                    val liveCandidateId = "${progress.candidateHeight}:${progress.candidateParentHash}:0x${progress.extraNonce.toString(16)}"
                    if (ai.sampledCandidateId == liveCandidateId) {
                        assertTrue(
                            "same-candidate live counter must not precede its published AI sample",
                            progress.hashes >= ai.sampledCandidateHashes
                        )
                        comparableSamples++
                    }
                }
            } catch (problem: Throwable) {
                failure.compareAndSet(null, problem)
                break
            }
            Thread.yield()
        }
        writer.join()
        failure.get()?.let { throw AssertionError("paired candidate/AI snapshot was inconsistent", it) }

        val finalSnapshot = P2pSoloState.candidateDiagnosticsSnapshot()
        val finalAi = finalSnapshot.miningAiDecision
        assertTrue("writer must publish an AI sample", finalAi != null)
        val finalProgress = finalSnapshot.progress
        assertEquals(finalAi!!.sampledCandidateId, "${finalProgress.candidateHeight}:${finalProgress.candidateParentHash}:0x${finalProgress.extraNonce.toString(16)}")
        assertTrue(finalProgress.hashes >= finalAi.sampledCandidateHashes)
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

    @Test fun workerPolicyTelemetryResetsBetweenSessions() {
        P2pSoloState.reset(8)
        P2pSoloState.requestedWorkers = 8
        P2pSoloState.maximumAllowedWorkers = 4
        P2pSoloState.allowedWorkers = 4
        P2pSoloState.workerPolicyReason = "Android thermal MODERATE; worker cap 4/8"

        assertEquals(8, P2pSoloState.configuredWorkers)
        assertEquals(8, P2pSoloState.requestedWorkers)
        assertEquals(4, P2pSoloState.maximumAllowedWorkers)
        assertEquals(4, P2pSoloState.allowedWorkers)
        assertTrue(P2pSoloState.workerPolicyReason.contains("MODERATE"))

        P2pSoloState.reset(8)
        assertEquals(0, P2pSoloState.requestedWorkers)
        assertEquals(0, P2pSoloState.maximumAllowedWorkers)
        assertEquals(0, P2pSoloState.allowedWorkers)
        assertEquals("not evaluated", P2pSoloState.workerPolicyReason)
    }

    @Test fun peerRelayAndRejectDiagnosticsResetBetweenSessions() {
        P2pSoloState.reset(8)
        P2pSoloState.blockRelayPeerCount = 2
        P2pSoloState.blockPayloadPushes = 3
        P2pSoloState.blockRequestsServed = 2
        P2pSoloState.peerRejectMessages = 1
        P2pSoloState.lastPeerReject = "block code=16: bad-prevblk"
        P2pSoloState.peerHeaderObserved = true

        P2pSoloState.reset(8)

        assertEquals(0, P2pSoloState.blockRelayPeerCount)
        assertEquals(0, P2pSoloState.blockPayloadPushes)
        assertEquals(0, P2pSoloState.blockRequestsServed)
        assertEquals(0, P2pSoloState.peerRejectMessages)
        assertEquals("", P2pSoloState.lastPeerReject)
        assertEquals(false, P2pSoloState.peerHeaderObserved)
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

    @Test fun savedHeaderReplayProgressIsMonotonicAndCompletesAtJournalHeight() {
        P2pSoloState.reset(8)
        P2pSoloState.beginHeaderReplay(978_545L)

        assertEquals("RUNNING", P2pSoloState.headerReplayStatus)
        assertEquals(0L, P2pSoloState.headerReplayHeight)
        assertEquals(978_545L, P2pSoloState.headerReplayTotal)

        P2pSoloState.updateHeaderReplay(776_000L)
        assertEquals(776_000L, P2pSoloState.headerReplayHeight)
        P2pSoloState.updateHeaderReplay(978_545L)
        P2pSoloState.completeHeaderReplay(978_545L)

        assertEquals("COMPLETE", P2pSoloState.headerReplayStatus)
        assertEquals(P2pSoloState.headerReplayTotal, P2pSoloState.headerReplayHeight)
        assertEquals("", P2pSoloState.headerReplayError)
    }

    @Test fun reusedSessionCacheIsNotReportedAsAFullDiskReplay() {
        P2pSoloState.reset(8)
        P2pSoloState.markHeaderReplayReused(978_687L, 978_687L)

        assertEquals("REUSED_SESSION_CACHE", P2pSoloState.headerReplayStatus)
        assertEquals(978_687L, P2pSoloState.headerReplayHeight)
        assertEquals(978_687L, P2pSoloState.headerReplayTotal)
    }

    @Test fun savedHeaderReplayRejectsRegressingAndOutOfRangeProgress() {
        P2pSoloState.reset(8)
        P2pSoloState.beginHeaderReplay(100L)
        P2pSoloState.updateHeaderReplay(40L)

        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            P2pSoloState.updateHeaderReplay(39L)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            P2pSoloState.updateHeaderReplay(101L)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            P2pSoloState.completeHeaderReplay(99L)
        }
    }

    @Test fun savedHeaderReplayFailureAndResetAreExplicit() {
        P2pSoloState.reset(8)
        P2pSoloState.beginHeaderReplay(20L)
        P2pSoloState.updateHeaderReplay(10L)
        P2pSoloState.failHeaderReplay("invalid saved header")

        assertEquals("FAILED", P2pSoloState.headerReplayStatus)
        assertEquals("invalid saved header", P2pSoloState.headerReplayError)

        P2pSoloState.reset(4)
        assertEquals("NOT_STARTED", P2pSoloState.headerReplayStatus)
        assertEquals(0L, P2pSoloState.headerReplayHeight)
        assertEquals(0L, P2pSoloState.headerReplayTotal)
        assertEquals("", P2pSoloState.headerReplayError)
    }

    @Test fun savedHeaderReplayCancellationIsNotReportedAsCorruption() {
        P2pSoloState.reset(8)
        P2pSoloState.beginHeaderReplay(200L)
        P2pSoloState.updateHeaderReplay(100L)
        P2pSoloState.cancelHeaderReplay("service stopped")

        assertEquals("CANCELLED", P2pSoloState.headerReplayStatus)
        assertEquals("service stopped", P2pSoloState.headerReplayError)
        assertEquals(100L, P2pSoloState.headerReplayHeight)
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
