package com.lottery.miner

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.io.EOFException
import java.io.File
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Phone-only direct Bitcoin Mainnet P2P solo-mining attempt.
 *
 * Header PoW, linkage, timestamp and difficulty rules are checked from genesis
 * using two independent peers. This is NOT a full validating node: historical
 * block bodies/UTXO state and a reorg-capable fork DAG are not maintained.
 */
class BitcoinP2pSoloEngine(
    private val context: Context,
    private val payoutAddress: String,
    private val configuredWorkers: Int,
    private val maxTemperatureC: Double,
    private val maximumBatteryPercent: Int
) {
    companion object {
        private const val MIN_INDEPENDENT_PEERS = 2
        private const val MAX_PEERS = 5
        // Bound one recovery pass: a blocked TCP/8333 route must not cause
        // dozens of serial 10s+12s handshakes and drain the phone battery.
        private const val MAX_PEER_CONNECTION_ATTEMPTS = 24
        private const val MAX_CACHED_PEER_CONNECTION_ATTEMPTS = 4
        private const val PEER_FAILURE_FALLBACK_COOLDOWN_MS = 120_000L
        private const val MAX_PEER_NETWORK_GROUPS = 12
        private const val NONCE_BATCH = 32_768
        private const val MAX_CACHED_BLOCKS = 8
        private const val PEER_HEARTBEAT_INTERVAL_MS = 20_000L
        private const val PEER_HEARTBEAT_TIMEOUT_MS = 45_000L
        // Peer version start_height is advisory only; never use it instead of headers/PoW.
        private const val MAX_ADVERTISED_HEIGHT_LAG = 144L
        private const val MAX_REORG_ADVERTISED_HEIGHT_LAG = 12L
    }

    private data class Safety(
        val workers: Int,
        val requestedWorkers: Int,
        val maximumAllowedWorkers: Int,
        val reason: String,
        val battery: Int?,
        val temperatureC: Double?,
        val plugged: Boolean,
        val thermalLabel: String
    )

    private data class ReorgRecoveryResult(
        val chain: BitcoinMainnetHeaderChain,
        val confirmingPeer: BitcoinP2pPeer,
        val agreeingPeers: Int
    )

    private val headerStore = BitcoinHeaderStore(File(context.filesDir, "bitcoin-mainnet-headers.dat"))
    private val peerAddressCache = BitcoinP2pPeerAddressCache(File(context.filesDir, "bitcoin-mainnet-peer-cache.txt"))
    private val thermalHeadroomSampler = ThermalHeadroomSampler()
    private val thermalWorkerGovernor = ThermalWorkerGovernor()
    private val miningAiAgent = MiningAiAgent()
    private val running = AtomicBoolean(false)
    private val peers = CopyOnWriteArrayList<BitcoinP2pPeer>()
    private val blockRelayPeers = ConcurrentHashMap.newKeySet<BitcoinP2pPeer>()
    private val peerAddressByConnection = ConcurrentHashMap<BitcoinP2pPeer, String>()
    private val peerRetryAfterElapsedMs = ConcurrentHashMap<String, Long>()
    private val peerStartHeightByConnection = ConcurrentHashMap<BitcoinP2pPeer, Long>()
    private val readerThreads = CopyOnWriteArrayList<Thread>()
    private val heartbeatThreads = CopyOnWriteArrayList<Thread>()
    private val expectedPongs = ConcurrentHashMap<BitcoinP2pPeer, AtomicReference<ByteArray?>>()
    private val readerPeers = ConcurrentHashMap.newKeySet<BitcoinP2pPeer>()
    private val quorumLost = AtomicBoolean(false)
    private val blockCache = ConcurrentHashMap<String, ByteArray>()
    private val totalHashes = AtomicLong(0L)
    private val scannerRef = AtomicReference<HundredLaneSha256dScanner?>(null)
    private val tipChanged = AtomicBoolean(false)
    private val payoutWatchSignal = Object()
    @Volatile private var payoutMonitorThread: Thread? = null
    @Volatile private var chain: BitcoinMainnetHeaderChain? = null
    /** Session-only cache; never trusted after process restart or journal mutation. */
    @Volatile private var validatedJournalChain: BitcoinMainnetHeaderChain? = null
    @Volatile private var validatedJournalSnapshot: BitcoinHeaderStore.ValidatedSnapshot? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var temperatureHot = false
    @Volatile private var batteryLimitHit = false
    @Volatile private var lowBatteryLimitHit = false
    @Volatile private var cachedThermalThresholds: Map<Int, Float>? = null
    @Volatile private var cachedThermalThresholdsAtMs = Long.MIN_VALUE
    @Volatile private var lastWorkerPolicySignature: String? = null
    @Volatile private var lastMiningAiSignature: String? = null

    init {
        require(Util.isValidBitcoinPayoutAddress(payoutAddress)) {
            "valid bare Bitcoin Mainnet payout address required; Stratum .worker suffixes are not payout destinations"
        }
        require(configuredWorkers in 1..8) { "choose 1..8 phone workers" }
        require(maxTemperatureC in 30.0..45.0)
        require(maximumBatteryPercent in 10..100)
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        P2pSoloState.reset(configuredWorkers)
        lastWorkerPolicySignature = null
        lastMiningAiSignature = null
        PayoutWatchStore.latest(context)?.let(P2pSoloState::applyPayoutRecord)
        MinerState.reset()
        MinerState.running = true
        MinerState.totalThreads = configuredWorkers
        worker = Thread({ runMiningLoop() }, "bitcoin-p2p-solo").also { it.start() }
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)
        if (wasRunning) P2pSoloState.updateSessionLifecycle("STOPPING")
        scannerRef.getAndSet(null)?.cancel()
        synchronized(payoutWatchSignal) { payoutWatchSignal.notifyAll() }
        payoutMonitorThread?.interrupt()
        peers.forEach { try { it.close() } catch (_: Exception) { } }
        worker?.let { thread ->
            if (thread !== Thread.currentThread()) {
                // Wake the mining loop immediately when it is in a retry backoff,
                // safety wait, or peer synchronization read. Closing sockets alone
                // does not wake Thread.sleep() and can delay shutdown for 30 seconds.
                thread.interrupt()
                try { thread.join(6_000L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            }
        }
        readerThreads.forEach { it.interrupt() }
        heartbeatThreads.forEach { it.interrupt() }
        blockRelayPeers.clear()
        peers.clear()
        peerAddressByConnection.clear()
        peerStartHeightByConnection.clear()
        readerPeers.clear()
        P2pSoloState.blockRelayPeerCount = 0
        P2pSoloState.peerCount = 0
        P2pSoloState.peerAddresses = ""
        // Service teardown may call stop() again after the mining loop already
        // stopped itself. Preserve the useful failure/quorum/reorg status in that case.
        P2pSoloState.stop(if (wasRunning) "Stopped" else P2pSoloState.status)
        MinerState.running = false
        MinerState.connected = false
        MinerState.activeThreads = 0
        MinerState.hashrate = 0.0
    }

    private fun runMiningLoop() {
        try {
            P2pSoloState.updateSessionLifecycle("INITIALIZING_NATIVE")
            val hardware = Native.initCore()
            check(hardware >= 0) { "native SHA256d self-test failed" }
            MinerState.hwSha = hardware == 1
            // Use the same retry + independent-quorum path on cold start as after
            // a later disconnect. A temporary DNS/mobile-network failure must not
            // permanently kill the foreground mining service before its loop begins.
            quorumLost.set(true)
            recoverPeerQuorum()
            check(running.get() && !quorumLost.get() && peers.size >= MIN_INDEPENDENT_PEERS && chain != null) {
                "Bitcoin Mainnet peer quorum could not be established"
            }
            startPayoutMonitor()

            var extraNonce = 1L
            var aiSelectedWorkers = 0
            while (running.get()) {
                if (quorumLost.get() || !hasMiningPeerRequirements()) {
                    recoverPeerQuorum()
                    if (!running.get()) break
                    if (!hasMiningPeerRequirements()) continue
                }
                // Clear the previous candidate's invalidation before taking the next
                // chain snapshot. Never clear it after template construction: a peer
                // tip arriving during construction must remain visible to the scanner.
                tipChanged.set(false)
                val safety = readSafety()
                applySafety(safety)
                if (safety.workers == 0) {
                    P2pSoloState.updateSessionLifecycle("SAFETY_PAUSED", safety.reason)
                    val pauseDecision = miningAiAgent.evaluate(
                        MiningAiInput(
                            candidateId = "safety-pause",
                            elapsedRealtimeMillis = SystemClock.elapsedRealtime(),
                            safetyWorkerLimit = 0,
                            currentWorkerCount = aiSelectedWorkers,
                            hashrateHps = 0.0,
                            candidateHashes = 0L,
                            candidateElapsedSeconds = 0.0,
                            connectedPeers = peers.size,
                            blockServingPeers = blockRelayPeers.size,
                            independentQuorumVerified = !quorumLost.get(),
                            target = null,
                            difficultyForecast = chain?.difficultyWindowForecast()
                        )
                    )
                    aiSelectedWorkers = 0
                    publishMiningAiDecision(pauseDecision)
                    MinerState.activeThreads = 0
                    Thread.sleep(2_000L)
                    continue
                }

                val activeChain = chain ?: error("validated header chain is unavailable")
                val candidate = activeChain.buildCoinbaseCandidate(
                    payoutAddress = payoutAddress,
                    extraNonce = encodeExtraNonce(extraNonce),
                    nowSeconds = System.currentTimeMillis() / 1000L
                )
                val candidateParentHash = candidate.headerWithoutNonce
                    .copyOfRange(4, 36)
                    .reversedArray()
                    .joinToString("") { String.format(java.util.Locale.US, "%02x", it.toInt() and 0xff) }
                val aiCandidateId = candidate.height.toString() + ":" + candidateParentHash + ":0x" + extraNonce.toString(16)
                val startDecision = miningAiAgent.evaluate(
                    MiningAiInput(
                        candidateId = aiCandidateId,
                        elapsedRealtimeMillis = SystemClock.elapsedRealtime(),
                        safetyWorkerLimit = safety.workers,
                        currentWorkerCount = aiSelectedWorkers,
                        hashrateHps = 0.0,
                        candidateHashes = 0L,
                        candidateElapsedSeconds = 0.0,
                        connectedPeers = peers.size,
                        blockServingPeers = blockRelayPeers.size,
                        independentQuorumVerified = !quorumLost.get(),
                        target = candidate.target,
                        difficultyForecast = activeChain.difficultyWindowForecast(),
                        selectedTipHeight = activeChain.tip().height,
                        selectedTipHash = activeChain.tip().hashDisplay,
                        candidateHeight = candidate.height,
                        candidateParentHash = candidateParentHash,
                        candidateParentMatchesSelectedTip =
                            candidate.height == activeChain.tip().height + 1L &&
                                candidateParentHash.equals(activeChain.tip().hashDisplay, ignoreCase = true),
                        candidateExtraNonce = extraNonce,
                        templateTransactionCount = 1,
                        templateFeesSats = 0L,
                        coinbaseRewardSats = BitcoinCoinbaseTemplate.subsidyForHeight(candidate.height),
                        candidateCoveragePercent = 0.0,
                        batteryPercent = safety.battery,
                        batteryTemperatureC = safety.temperatureC,
                        thermalStatus = safety.thermalLabel
                    )
                )
                aiSelectedWorkers = startDecision.workerCount
                publishMiningAiDecision(startDecision)
                if (aiSelectedWorkers == 0) {
                    MinerState.activeThreads = 0
                    Thread.sleep(2_000L)
                    continue
                }
                val candidateWorkers = aiSelectedWorkers
                P2pSoloState.updateSessionLifecycle("MINING")
                val pendingAiWorkers = AtomicLong(candidateWorkers.toLong())
                P2pSoloState.currentBlockTarget = candidate.target
                P2pSoloState.currentNetworkDifficulty =
                    Util.DIFF1.toDouble() / candidate.target.toDouble()
                P2pSoloState.status = "Mining candidate at Mainnet height " + candidate.height
                P2pSoloState.log("New coinbase candidate at height " + candidate.height +
                    " with " + NonceLanes.DEFAULT_LANES + " logical nonce lanes on " +
                    candidateWorkers + " physical CPU thread(s); Mining AI Agent selected " +
                    candidateWorkers + "/" + safety.workers + " allowed worker(s)")

                P2pSoloState.allowedWorkers = safety.workers
                P2pSoloState.activeWorkers = 0
                P2pSoloState.beginCandidateProgress(
                    candidateHeight = candidate.height,
                    candidateParentHash = candidateParentHash,
                    extraNonce = extraNonce,
                    workerCount = candidateWorkers
                )
                val scanner = HundredLaneSha256dScanner(
                    workerCount = candidateWorkers,
                    batchSize = NONCE_BATCH,
                    laneCount = NonceLanes.DEFAULT_LANES
                )
                scannerRef.set(scanner)
                val lastProgressHashes = AtomicLong(0L)
                val lastPolicyCheck = AtomicLong(0L)
                val nonceSpaceCompleted = AtomicBoolean(false)
                val candidateCancelReason = AtomicReference<String?>(null)
                var scanFailure: Exception? = null
                val found = try {
                    scanner.scan(candidate) { progress ->
                        lastProgressHashes.set(progress.totalHashes)
                        nonceSpaceCompleted.set(progress.nonceSpaceCompleted)
                        P2pSoloState.updateCandidateProgress(
                            progress.totalHashes,
                            progress.laneHashes,
                            progress.workerHashes,
                            scanStatus = if (progress.nonceSpaceCompleted) {
                                "FULL_NONCE_SPACE_EXHAUSTED"
                            } else {
                                "SCANNING"
                            }
                        )
                        val bestNonce = progress.bestHashNonce
                        val bestHash = progress.bestHashDisplay
                        if (bestNonce != null && bestHash != null) {
                            P2pSoloState.considerBestHash(
                                hashDisplay = bestHash,
                                difficulty = progress.bestHashDifficulty,
                                nonce = bestNonce,
                                candidateHeight = candidate.height,
                                extraNonce = extraNonce
                            )
                        }
                        val sessionHashes = totalHashes.get() + progress.totalHashes
                        P2pSoloState.totalHashes = sessionHashes
                        MinerState.totalHashes = sessionHashes
                        val externalCancelReason = when {
                            tipChanged.get() -> "Mainnet tip changed; stale candidate cancelled"
                            blockRelayPeers.isEmpty() ->
                                "no block-serving peer remains; relay-capable peer recovery required"
                            quorumLost.get() || peers.size < MIN_INDEPENDENT_PEERS ->
                                "peer quorum lost; independent ancestry revalidation required"
                            !running.get() -> "miner stop requested"
                            else -> null
                        }
                        if (externalCancelReason != null) {
                            candidateCancelReason.compareAndSet(null, externalCancelReason)
                            scanner.cancel()
                        } else {
                            val now = SystemClock.elapsedRealtime()
                            val previousPolicyCheck = lastPolicyCheck.get()
                            if (now - previousPolicyCheck >= 1_000L &&
                                lastPolicyCheck.compareAndSet(previousPolicyCheck, now)
                            ) {
                                val nextSafety = readSafety()
                                applySafety(nextSafety)
                                // A thermal/power policy reduction must stop this scan immediately.
                                // A policy increase is safe to defer until the next candidate:
                                // restarting here would discard already searched nonce work.
                                if (nextSafety.workers < candidateWorkers) {
                                    val detail = "Worker policy reduced physical workers " +
                                        candidateWorkers + " -> " + nextSafety.workers +
                                        ": " + nextSafety.reason.ifBlank { "safety limit changed" }
                                    candidateCancelReason.compareAndSet(null, detail)
                                    scanner.cancel()
                                }
                                val aiDecision = miningAiAgent.evaluate(
                                    MiningAiInput(
                                        candidateId = aiCandidateId,
                                        elapsedRealtimeMillis = now,
                                        safetyWorkerLimit = nextSafety.workers,
                                        currentWorkerCount = candidateWorkers,
                                        hashrateHps = progress.hashesPerSecond,
                                        candidateHashes = progress.totalHashes,
                                        candidateElapsedSeconds = progress.elapsedSeconds,
                                        connectedPeers = peers.size,
                                        blockServingPeers = blockRelayPeers.size,
                                        independentQuorumVerified = !quorumLost.get(),
                                        target = candidate.target,
                                        difficultyForecast = chain?.difficultyWindowForecast(),
                                        selectedTipHeight = chain?.tip()?.height,
                                        selectedTipHash = chain?.tip()?.hashDisplay.orEmpty(),
                                        candidateHeight = candidate.height,
                                        candidateParentHash = candidateParentHash,
                                        candidateParentMatchesSelectedTip = !tipChanged.get() &&
                                            chain?.tip()?.let { tip ->
                                                candidate.height == tip.height + 1L &&
                                                    candidateParentHash.equals(tip.hashDisplay, ignoreCase = true)
                                            } == true,
                                        candidateExtraNonce = extraNonce,
                                        templateTransactionCount = 1,
                                        templateFeesSats = 0L,
                                        coinbaseRewardSats = BitcoinCoinbaseTemplate.subsidyForHeight(candidate.height),
                                        bestHashDifficulty = progress.bestHashDifficulty,
                                        candidateCoveragePercent =
                                            (progress.totalHashes.toDouble() * 100.0 /
                                                NonceLanes.NONCE_SPACE.toDouble()).coerceIn(0.0, 100.0),
                                        batteryPercent = nextSafety.battery,
                                        batteryTemperatureC = nextSafety.temperatureC,
                                        thermalStatus = nextSafety.thermalLabel
                                    )
                                )
                                pendingAiWorkers.set(aiDecision.workerCount.toLong())
                                publishMiningAiDecision(aiDecision)
                            }
                            MinerState.hashrate = progress.hashesPerSecond
                            MinerState.activeThreads = progress.activeExecutionWorkers
                            MinerState.totalThreads = configuredWorkers
                            P2pSoloState.hashrate = progress.hashesPerSecond
                            // Physical CPU execution threads and logical nonce lanes
                            // are separate counters. A lane is not an extra CPU core.
                            P2pSoloState.activeWorkers = progress.activeExecutionWorkers
                            P2pSoloState.status = if (progress.nonceSpaceCompleted) {
                                "Nonce space completed; rotating ExtraNonce"
                            } else {
                                "Searching SHA256d nonce lanes"
                            }
                        }
                    }
                } catch (failure: Exception) {
                    scanFailure = failure
                    null
                } finally {
                    scannerRef.compareAndSet(scanner, null)
                }

                // Commit every completed hash batch before any stop/peer-loss exit.
                // The previous order dropped the last candidate's hashes if stop() or
                // a competing-header reader cleared running while scan() was returning.
                // The scanner's final callback includes any worker batches that
                // completed after the first worker found a target hit.
                aiSelectedWorkers = pendingAiWorkers.get().toInt().coerceIn(0, configuredWorkers)
                val candidateHashes = lastProgressHashes.get()
                totalHashes.addAndGet(candidateHashes)
                MinerState.totalHashes = totalHashes.get()
                P2pSoloState.totalHashes = totalHashes.get()

                val terminalScanStatus = when {
                    found != null -> "BLOCK_CANDIDATE_FOUND"
                    nonceSpaceCompleted.get() -> "FULL_NONCE_SPACE_EXHAUSTED"
                    tipChanged.get() -> "STALE_TIP_CANCELLED"
                    blockRelayPeers.isEmpty() -> "BLOCK_RELAY_UNAVAILABLE"
                    quorumLost.get() || peers.size < MIN_INDEPENDENT_PEERS -> "PEER_QUORUM_PAUSED"
                    !running.get() -> "STOPPED"
                    P2pSoloState.pauseReason.isNotBlank() -> "SAFETY_PAUSED"
                    candidateCancelReason.get()?.startsWith("Worker policy reduced") == true -> "WORKER_POLICY_REDUCED"
                    scanFailure != null -> "SCAN_FAILED"
                    else -> "INTERRUPTED"
                }
                P2pSoloState.updateCandidateScanStatus(terminalScanStatus)
                val coveragePercent = candidateHashes.toDouble() * 100.0 /
                    P2pSoloState.currentCandidateExpectedHashes.toDouble()
                val candidateIdentity = "height=" + candidate.height +
                    " parent=" + candidateParentHash +
                    " extraNonce=0x" + extraNonce.toString(16)
                val cancellationDetail = candidateCancelReason.get()?.let { " · reason=" + it }.orEmpty()
                P2pSoloState.log(
                    "Candidate scan result (" + candidateIdentity + "): " + terminalScanStatus + " · " +
                        candidateHashes + "/" + P2pSoloState.currentCandidateExpectedHashes + " hashes · " +
                        String.format(java.util.Locale.US, "%.4f%%", coveragePercent) + cancellationDetail
                )

                if (!running.get()) break
                scanFailure?.let { throw it }

                if (tipChanged.get()) {
                    extraNonce = 1L
                    P2pSoloState.log("Stale candidate discarded after Mainnet tip change (" + candidateIdentity + ")")
                    continue
                }
                if (found == null) {
                    val scanReason = candidateCancelReason.get()
                        ?: P2pSoloState.pauseReason.ifBlank {
                            if (terminalScanStatus == "PEER_QUORUM_PAUSED") "peer quorum loss"
                            else if (terminalScanStatus == "STALE_TIP_CANCELLED") "stale Mainnet tip"
                            else if (terminalScanStatus == "BLOCK_RELAY_UNAVAILABLE") "block-serving peer loss"
                            else "unclassified scan interruption"
                        }
                    if (nonceSpaceCompleted.get()) {
                        P2pSoloState.log(
                            "Full uint32 nonce space exhausted without a block (" + candidateIdentity + "); " +
                                candidateHashes + "/" + NonceLanes.NONCE_SPACE + " hashes verified; rotating ExtraNonce"
                        )
                    } else {
                        P2pSoloState.log(
                            "Candidate scan interrupted before full uint32 exhaustion (" + candidateIdentity + "; " +
                                candidateHashes + "/" + NonceLanes.NONCE_SPACE + " hashes; " + scanReason + "); rotating ExtraNonce"
                        )
                    }
                    if (extraNonce == Long.MAX_VALUE) error("coinbase ExtraNonce counter exhausted")
                    extraNonce++
                    if (P2pSoloState.pauseReason.isNotEmpty()) {
                        P2pSoloState.status = P2pSoloState.pauseReason
                    }
                    continue
                }

                // A valid block hit must still be relayed when thermal/battery policy
                // pauses further hashing. Relay is not another mining scan.
                val foundBlock = requireNotNull(found) {
                    "scanner returned neither a block nor an exhausted/interrupted scan"
                }
                // A new peer tip may arrive in the narrow interval after the
                    // scanner's last progress callback. Never announce a candidate
                    // whose previous-hash field no longer matches the active chain.
                    val currentTip = chain?.tip()
                    val candidatePreviousHash = foundBlock.blockBytes.copyOfRange(4, 36)
                    val currentCandidateIsFresh = currentTip != null &&
                        candidate.height == currentTip.height + 1L &&
                        candidatePreviousHash.contentEquals(currentTip.hashInternal)
                    if (tipChanged.get() || quorumLost.get() ||
                        !hasMiningPeerRequirements() || !currentCandidateIsFresh
                    ) {
                        extraNonce = 1L
                        val reason = when {
                            blockRelayPeers.isEmpty() -> "no block-serving peer remained; relay was unavailable"
                            peers.size < MIN_INDEPENDENT_PEERS || quorumLost.get() -> "independent peer quorum was lost"
                            tipChanged.get() || !currentCandidateIsFresh -> "selected Mainnet tip changed"
                            else -> "peer/relay safety gate was not satisfied"
                        }
                        P2pSoloState.log("Candidate discarded before relay: $reason")
                        continue
                    }
                    // Audit every payout-critical field before announcing anything:
                    // exact candidate header, Mainnet PoW, BIP34 height, sole coinbase,
                    // Merkle root, configured address script, and full no-fee subsidy.
                    val verifiedPayout = BitcoinP2pBlockRelay.verifyCandidatePayout(
                        blockBytes = foundBlock.blockBytes,
                        expectedHeight = candidate.height,
                        expectedHeaderPrefix = candidate.headerWithoutNonce.copyOfRange(0, 76),
                        expectedCoinbaseTransaction = candidate.coinbaseTransaction,
                        payoutAddress = payoutAddress
                    )
                    // Payout auditing allocates and hashes transaction data. A new header may
                    // arrive while that work is in progress, so re-check the parent/quorum
                    // immediately before persisting or relaying this candidate.
                    val postAuditTip = chain?.tip()
                    if (tipChanged.get() || quorumLost.get() ||
                        !hasMiningPeerRequirements() || postAuditTip == null ||
                        candidate.height != postAuditTip.height + 1L ||
                        !candidatePreviousHash.contentEquals(postAuditTip.hashInternal)
                    ) {
                        extraNonce = 1L
                        P2pSoloState.log("Stale candidate discarded after payout audit; no payout record or relay created")
                        continue
                    }
                    val payoutRecord = MinedPayoutRecord(
                        blockHash = verifiedPayout.blockHash,
                        transactionId = verifiedPayout.transactionId,
                        blockHeight = verifiedPayout.height,
                        amountSats = verifiedPayout.amountSats,
                        payoutScriptHex = verifiedPayout.payoutScriptHex,
                        payoutAddressMasked = maskBitcoinAddress(payoutAddress),
                        foundAtMillis = System.currentTimeMillis(),
                        status = MinedPayoutRecord.STATUS_LOCAL_CANDIDATE,
                        confirmations = 0,
                        sourceAgreement = "Independent explorers not checked yet",
                        detail = "Local coinbase-only block and payout output passed checks. Network acceptance is pending."
                    )
                    val saved = PayoutWatchStore.saveCandidate(context, payoutRecord)
                    P2pSoloState.applyPayoutRecord(
                        if (saved) payoutRecord else payoutRecord.copy(
                            detail = "Local payout output verified, but durable payout-watch storage failed. Relay will still be attempted."
                        )
                    )
                    if (!saved) {
                        P2pSoloState.log("WARNING: could not persist mined payout watch record; block relay continues")
                    }
                    synchronized(payoutWatchSignal) { payoutWatchSignal.notifyAll() }

                    MinerState.blockCandidateDetected = true
                    P2pSoloState.lastBlockHash = verifiedPayout.blockHash
                    blockCache[verifiedPayout.blockHash] = foundBlock.blockBytes
                    while (blockCache.size > MAX_CACHED_BLOCKS) {
                        blockCache.keys.firstOrNull()?.let { blockCache.remove(it) } ?: break
                    }
                    val relayPeers = blockRelayPeers.toList()
                    if (relayPeers.isEmpty()) {
                        P2pSoloState.status = "Local PoW found; no connected peer advertises block-serving service"
                        P2pSoloState.log(
                            "WARNING: candidate passed local checks but no connected peer advertises NODE_NETWORK " +
                                "or NODE_NETWORK_LIMITED; no block payload could be relayed"
                        )
                    } else {
                        val relay = BitcoinP2pBlockRelay.pushUnsolicitedBlock(foundBlock, relayPeers)
                        P2pSoloState.blockPayloadPushes += relay.pushedPeers
                        P2pSoloState.status = "Local PoW found; block payload pushed to " +
                            relay.pushedPeers + "/" + relay.attemptedPeers + " full-node peer(s); acceptance pending"
                        P2pSoloState.log("Network-target block candidate " + relay.blockHash +
                            "; coinbase pays " + verifiedPayout.amountSats + " satoshis to the configured address; " +
                            "unsolicited block payload pushed to " + relay.pushedPeers + "/" + relay.attemptedPeers +
                            " advertised block-serving peer(s); network acceptance pending")
                    }
                MinerState.status = P2pSoloState.status

                if (extraNonce == Long.MAX_VALUE) error("coinbase ExtraNonce counter exhausted")
                extraNonce++
            }
        } catch (t: Throwable) {
            if (running.get()) {
                P2pSoloState.status = "P2P miner stopped: " + (t.message ?: t.javaClass.simpleName)
                P2pSoloState.updateSessionLifecycle("ERROR", P2pSoloState.status)
                P2pSoloState.log(P2pSoloState.status)
                MinerState.status = P2pSoloState.status
                MinerState.pauseReason = P2pSoloState.status
            }
        } finally {
            running.set(false)
            scannerRef.getAndSet(null)?.cancel()
            synchronized(payoutWatchSignal) { payoutWatchSignal.notifyAll() }
            payoutMonitorThread?.interrupt()
            peers.forEach { try { it.close() } catch (_: Exception) { } }
            blockRelayPeers.clear()
            peers.clear()
            peerAddressByConnection.clear()
        peerStartHeightByConnection.clear()
            P2pSoloState.blockRelayPeerCount = 0
            P2pSoloState.peerCount = 0
            P2pSoloState.peerAddresses = ""
            MinerState.running = false
            MinerState.connected = false
            MinerState.activeThreads = 0
            MinerState.hashrate = 0.0
            val finalStatus = if (
                P2pSoloState.status.startsWith("P2P miner stopped") ||
                P2pSoloState.status.contains("reorganization", ignoreCase = true) ||
                P2pSoloState.status.contains("reorg", ignoreCase = true) ||
                P2pSoloState.status.contains("quorum lost", ignoreCase = true)
            ) P2pSoloState.status else "Stopped"
            P2pSoloState.stop(finalStatus)
        }
    }

    /**
     * Keep the phone's battery and thermal safeguards active during potentially
     * long header download/revalidation. No mining workers are reported as active
     * here; a pause preserves every already-fsynced 2,000-header batch.
     */
    private fun waitForSyncSafety(stage: String) {
        var pauseLogged = false
        while (running.get()) {
            val safety = readSafety()
            applySafety(safety)

            if (safety.workers > 0) {
                if (pauseLogged) {
                    P2pSoloState.log("Safety pause cleared; resuming $stage from the validated checkpoint")
                }
                return
            }

            val reason = safety.reason.ifBlank { "Device safety policy requested a pause" }
            P2pSoloState.pauseReason = reason
            P2pSoloState.status = "$stage paused: $reason"
            if (!pauseLogged) {
                P2pSoloState.log("$stage paused without discarding saved validated headers: $reason")
                pauseLogged = true
            }
            Thread.sleep(5_000L)
        }
        error("Stopped during $stage")
    }

    private fun hasMiningPeerRequirements(): Boolean = P2pMiningPeerGate.hasRequiredPeers(
        connectedPeerCount = peers.size,
        minimumIndependentPeers = MIN_INDEPENDENT_PEERS,
        blockServingPeerCount = blockRelayPeers.size
    )

    /** Prefer peers whose advisory height is closest to the validated cached tip. */
    private fun peersNearestToHeight(selectedTipHeight: Long): List<BitcoinP2pPeer> =
        peers.sortedBy { peer ->
            peerStartHeightByConnection[peer]?.let {
                P2pPeerHeightGate.heightDistance(it, selectedTipHeight)
            } ?: Long.MAX_VALUE
        }

    private fun connectToPeers() {
        P2pSoloState.updateSessionLifecycle("CONNECTING_PEERS")
        P2pSoloState.status = "Discovering Bitcoin Mainnet peers"
        val usedNetworkGroups = HashSet<String>()
        val attemptedAddresses = HashSet<String>()
        var attempted = 0

        fun hasRequiredConnectionSet(): Boolean =
            P2pMiningPeerGate.hasRequiredPeers(
                peers.size,
                MIN_INDEPENDENT_PEERS,
                blockRelayPeers.size
            )

        fun attemptCandidates(addresses: List<java.net.InetAddress>, source: String) {
            for (address in addresses) {
                if (
                    !running.get() ||
                    peers.size >= MAX_PEERS ||
                    attempted >= MAX_PEER_CONNECTION_ATTEMPTS ||
                    hasRequiredConnectionSet()
                ) break

                val addressKey = address.hostAddress ?: continue
                if (!attemptedAddresses.add(addressKey)) continue
                if (isPeerCoolingDown(addressKey)) {
                    P2pSoloState.log(source + " peer " + addressKey + " skipped; failure cooldown is active")
                    continue
                }
                val networkGroup = BitcoinP2pPeer.networkGroupKey(address)
                // A failed first address releases the group so its next fallback
                // can be tried. A successful peer reserves the group and cannot
                // inflate independent-peer quorum.
                if (!usedNetworkGroups.add(networkGroup)) continue

                val peer = BitcoinP2pPeer(connectTimeoutMs = 5_000, handshakeTimeoutMs = 8_000)
                attempted++
                try {
                    val handshake = peer.connectAndHandshake(address)
                    peers.add(peer)
                    peerAddressByConnection[peer] = handshake.peerAddress
                    peerStartHeightByConnection[peer] = handshake.peerStartHeight
                    if (handshake.supportsBlockServing) {
                        peerRetryAfterElapsedMs.remove(addressKey)
                        peerRetryAfterElapsedMs.remove(handshake.peerAddress)
                        if (!peerAddressCache.remember(handshake.peerAddress)) {
                            P2pSoloState.log("Peer cache update skipped or cooldown cleanup failed; live DNS discovery remains available")
                        }
                        blockRelayPeers.add(peer)
                    } else {
                        // Header-only peers may help ancestry checks, but must not be
                        // selected repeatedly as the only remembered peers on recovery.
                        markPeerFailed(
                            handshake.peerAddress,
                            IllegalStateException("peer lacks block-serving service capability")
                        )
                        P2pSoloState.log("Peer " + handshake.peerAddress +
                            " can serve headers but is not a NODE_NETWORK/NODE_NETWORK_LIMITED block relay")
                    }
                    P2pSoloState.peerCount = peers.size
                    P2pSoloState.blockRelayPeerCount = blockRelayPeers.size
                    P2pSoloState.peerAddresses = peerAddressByConnection.values.sorted().joinToString()
                    P2pSoloState.status = "Connected to " + peers.size + " direct Mainnet peer(s)"
                    P2pSoloState.log(
                        source + " P2P handshake " + handshake.peerAddress +
                            ":" + BitcoinP2pPeer.MAINNET_PORT + " protocol " + handshake.peerVersion +
                            ", services=0x" + java.lang.Long.toHexString(handshake.peerServices) +
                            ", advertised-start-height=" + handshake.peerStartHeight +
                            ", block-serving=" + handshake.supportsBlockServing
                    )
                } catch (e: Exception) {
                    usedNetworkGroups.remove(networkGroup)
                    val cooldownMs = markPeerFailed(addressKey, e)
                    peer.close()
                    P2pSoloState.log(
                        source + " peer " + addressKey + " (" + networkGroup + ") failed; retry in " +
                            (cooldownMs / 1_000L) + "s: " + (e.message ?: e.javaClass.simpleName)
                    )
                }
            }
        }

        // Try the small persistent numeric-IP cache before performing any DNS
        // lookups. This keeps recovery useful when a carrier or resolver is having
        // trouble. Cached addresses remain hints and pass all normal live gates.
        val cachedCandidates = peerAddressCache.load()
            .take(MAX_CACHED_PEER_CONNECTION_ATTEMPTS)
        if (cachedCandidates.isNotEmpty()) {
            P2pSoloState.status = "Trying previously verified Bitcoin peers"
            P2pSoloState.log(
                "Trying " + cachedCandidates.size +
                    " previously handshaken numeric peer IP(s) before DNS discovery"
            )
            attemptCandidates(cachedCandidates, "Cached")
        }

        // Resolve DNS seeds only when the cache did not produce at least two
        // network-group-distinct peers including one block-serving peer.
        if (running.get() && !hasRequiredConnectionSet() &&
            attempted < MAX_PEER_CONNECTION_ATTEMPTS
        ) {
            P2pSoloState.status = "Resolving Bitcoin Mainnet DNS seed fallbacks"
            P2pSoloState.log(
                "Cached peers were insufficient; resolving DNS seeds for the remaining " +
                    (MAX_PEER_CONNECTION_ATTEMPTS - attempted) + " connection attempt(s)"
            )
            val remainingAttempts = MAX_PEER_CONNECTION_ATTEMPTS - attempted
            val discoveredCandidates = BitcoinP2pPeer.discoverCandidates(
                max = remainingAttempts,
                maxNetworkGroups = minOf(
                    (MAX_PEER_NETWORK_GROUPS - usedNetworkGroups.size).coerceAtLeast(1),
                    remainingAttempts
                ),
                maxPerNetworkGroup = 2
            )
            val dnsCandidates = discoveredCandidates.filterNot { isPeerCoolingDown(it.hostAddress) }
            val skippedCoolingDown = discoveredCandidates.size - dnsCandidates.size
            val dnsGroups = dnsCandidates.map { BitcoinP2pPeer.networkGroupKey(it) }.distinct().size
            P2pSoloState.log(
                "DNS seed discovery produced " + discoveredCandidates.size +
                    " candidate address(es); skipped " + skippedCoolingDown +
                    " quarantined endpoint(s); " + dnsCandidates.size +
                    " remain across " + dnsGroups + " network group(s)"
            )
            attemptCandidates(dnsCandidates, "DNS")
        }

        check(peers.size >= MIN_INDEPENDENT_PEERS) {
            "Could not connect to two independent Bitcoin Mainnet peers; connected " + peers.size +
                " after " + attempted + " TCP/" + BitcoinP2pPeer.MAINNET_PORT + " attempt(s). " +
                "A mobile carrier, Wi-Fi router, firewall, or DNS resolver may block/restrict direct Bitcoin P2P. " +
                "Try another network; mining remains paused without two independent peers."
        }
        check(hasRequiredConnectionSet()) {
            "Connected peers do not provide both the independent header quorum and at least one " +
                "NODE_NETWORK/NODE_NETWORK_LIMITED block-serving peer. Mining remains paused until both are available."
        }
        P2pSoloState.blockRelayPeerCount = blockRelayPeers.size
        MinerState.connected = true
    }

    /**
     * Mobile-friendly quorum sync: download the historical header chain once.
     * Each additional independent peer is asked to prove that it knows the selected
     * tip or can extend it. This avoids downloading the full ~million-header history
     * separately from every peer on a metered/mobile connection.
     */
    private fun synchronizeIndependentPeers(): BitcoinMainnetHeaderChain {
        P2pSoloState.status = "Validating Mainnet headers from independent peers"
        P2pSoloState.peerAgreement = "checking distinct network-prefix peers; quorum not yet established"

        var sourcePeer: BitcoinP2pPeer? = null
        var selectedChain: BitcoinMainnetHeaderChain? = null
        var reorgConfirmedPeer: BitcoinP2pPeer? = null

        // Keep one validated in-memory chain across peer attempts. A mobile peer
        // may disconnect after sending many 2,000-header batches; restarting the
        // next peer from genesis discards hours of verified work and can loop forever.
        // Each batch is transactionally validated before append, so a failed peer
        // cannot leave a partially-applied batch in this resume chain.
        waitForSyncSafety("Saved header revalidation")
        P2pSoloState.status = "Revalidating saved Mainnet headers from private storage"
        val savedJournalRecords = try {
            headerStore.storedHeight()
        } catch (failure: Exception) {
            P2pSoloState.failHeaderReplay(failure.message ?: failure.javaClass.simpleName)
            throw failure
        }
        val cachedChain = validatedJournalChain
        val cachedSnapshot = validatedJournalSnapshot
        val resumeChain = if (
            cachedChain != null &&
            cachedSnapshot != null &&
            headerStore.matchesValidatedSnapshot(cachedSnapshot, cachedChain)
        ) {
            // Same process + same exact journal: reuse the chain state that was
            // already replayed from genesis and successfully quorum-confirmed.
            P2pSoloState.markHeaderReplayReused(
                savedJournalRecords,
                cachedChain.tip().height
            )
            P2pSoloState.log(
                "Reused session-validated Mainnet header chain at height " +
                    cachedChain.tip().height + "; journal identity and tip matched"
            )
            cachedChain.forkCopy()
        } else {
            // Cold start, modified journal, or mismatched tip: retain the strict
            // full genesis replay path. Never trust an unverified disk snapshot.
            validatedJournalChain = null
            validatedJournalSnapshot = null
            P2pSoloState.beginHeaderReplay(savedJournalRecords)
            val replayed = try {
                headerStore.loadChain(
                    nowSeconds = System.currentTimeMillis() / 1000L
                ) { tip ->
                    waitForSyncSafety("Saved header revalidation")
                    P2pSoloState.updateHeaderReplay(tip.height)
                    P2pSoloState.status = "Revalidating saved Mainnet headers: " +
                        tip.height + "/" + savedJournalRecords
                }
            } catch (failure: Exception) {
                val detail = failure.message ?: failure.javaClass.simpleName
                if (!running.get() || failure is InterruptedException) {
                    P2pSoloState.cancelHeaderReplay(detail)
                } else {
                    P2pSoloState.failHeaderReplay(detail)
                }
                throw failure
            }
            P2pSoloState.completeHeaderReplay(replayed.tip().height)
            P2pSoloState.log(
                "Revalidated " + replayed.tip().height +
                    " saved Mainnet headers from app-private storage"
            )
            replayed
        }
        for ((index, peer) in peersNearestToHeight(resumeChain.tip().height).withIndex()) {
            if (!running.get()) error("Mining stopped during header synchronization")
            try {
                P2pSoloState.status = "Syncing Mainnet headers from peer " + (index + 1) +
                    " · resume height " + resumeChain.tip().height
                val synced = BitcoinP2pHeaderSynchronizer.synchronize(
                    peer = peer,
                    chain = resumeChain,
                    locatorHashes = { syncingChain -> BitcoinP2pHeaderSynchronizer.selectedTipProofLocator(syncingChain) },
                    onProgress = { tip, count ->
                        P2pSoloState.headerHeight = tip.height
                        P2pSoloState.headerHash = tip.hashDisplay
                        P2pSoloState.status = "Validated and saved Mainnet headers: height " +
                            tip.height + " (" + count + " this connection)"
                    },
                    onValidatedHeaders = { batch ->
                        waitForSyncSafety("Bitcoin Mainnet header sync")
                        headerStore.appendValidatedBatch(batch)
                    }
                )
                requirePeerHeightIsNearValidatedTip(peer, synced.tip().height)
                sourcePeer = peer
                selectedChain = synced
                P2pSoloState.log("Full header sync completed at height " +
                    synced.tip().height + "; checking independent peers against this tip")
                break
            } catch (e: Exception) {
                val branchMismatch = resumeChain.tip().height > 0L && (
                    e is CompetingHeaderBranchException ||
                        e.message?.contains("header does not link to the selected previous block", ignoreCase = true) == true ||
                        e.message?.contains("did not prove the selected chain tip", ignoreCase = true) == true
                    )
                val advertisedHeight = peerStartHeightByConnection[peer]
                val worthInvestigating = branchMismatch && advertisedHeight != null &&
                    P2pPeerHeightGate.couldBeAtOrAheadOfTip(
                        advertisedHeight,
                        resumeChain.tip().height,
                        MAX_REORG_ADVERTISED_HEIGHT_LAG
                    )
                if (branchMismatch && !worthInvestigating) {
                    P2pSoloState.log(
                        "Peer failed selected-tip proof but advertised height " +
                            (advertisedHeight?.toString() ?: "unknown") +
                            " is more than $MAX_REORG_ADVERTISED_HEIGHT_LAG blocks behind; skipping full-genesis fork scan"
                    )
                }
                if (worthInvestigating) {
                    P2pSoloState.log(
                        "Peer failed selected-tip proof; independently checking possible competing higher-work ancestry"
                    )
                    val recovery = try {
                        attemptHigherWorkReorgRecovery(peer, resumeChain)
                    } catch (recoveryFailure: Exception) {
                        P2pSoloState.log(
                            "Higher-work reorganization recovery rejected; old journal retained: " +
                                (recoveryFailure.message ?: recoveryFailure.javaClass.simpleName)
                        )
                        null
                    }
                    if (recovery != null) {
                        sourcePeer = peer
                        selectedChain = recovery.chain
                        reorgConfirmedPeer = recovery.confirmingPeer
                        P2pSoloState.peerAgreement =
                            recovery.agreeingPeers.toString() +
                                " network-prefix-diverse peers independently confirmed the promoted higher-work ancestry"
                        P2pSoloState.log(
                            "Higher-work header chain atomically promoted at height " +
                                recovery.chain.tip().height
                        )
                        break
                    }
                }
                removePeer(peer, e)
                P2pSoloState.headerHeight = resumeChain.tip().height
                P2pSoloState.headerHash = resumeChain.tip().hashDisplay
                P2pSoloState.log("Peer sync interrupted; retained " + resumeChain.tip().height +
                    " validated headers and will resume with another peer: " +
                    (e.message ?: e.javaClass.simpleName))
            }
        }

        val trustedSource = sourcePeer
            ?: error("No peer completed Mainnet header synchronization from genesis")
        var bestChain = selectedChain ?: error("validated header chain missing")
        // Reorg recovery already synchronized both peers from genesis and proved
        // that one complete 80-byte header journal is an exact prefix of the other.
        // Keep that independent confirmation instead of asking a lagging verifier
        // to extend a tip it has not reached yet.
        var agreeingPeers = if (reorgConfirmedPeer != null) 2 else 1

        // The selected-tip parent proof locator requires a peer to echo the exact
        // selected tip before any continuation can count toward quorum. Empty replies
        // and peers on a different ancestry are rejected, not treated as agreement.
        for (peer in peersNearestToHeight(bestChain.tip().height)) {
            if (peer === trustedSource || peer === reorgConfirmedPeer) continue
            if (!running.get()) error("Mining stopped during independent peer verification")
            try {
                val continued = BitcoinP2pHeaderSynchronizer.synchronize(
                    peer = peer,
                    chain = bestChain.forkCopy(),
                    locatorHashes = { syncingChain -> BitcoinP2pHeaderSynchronizer.selectedTipProofLocator(syncingChain) },
                    onProgress = { tip, count ->
                        val progress = if (count == 0L) {
                            "selected tip echoed; no newer headers"
                        } else {
                            count.toString() + " continuation header(s)"
                        }
                        P2pSoloState.status = "Verifying peer ancestry: height " + tip.height +
                            " (" + progress + ")"
                    },
                    onValidatedHeaders = { batch ->
                        waitForSyncSafety("Independent peer verification")
                        headerStore.appendValidatedBatch(batch)
                    }
                )
                val checkedTip = continued.tip()
                requirePeerHeightIsNearValidatedTip(peer, checkedTip.height)
                val currentTip = bestChain.tip()
                require(checkedTip.height >= currentTip.height &&
                    checkedTip.cumulativeChainWork >= currentTip.cumulativeChainWork) {
                    "peer did not confirm the selected best-work header tip"
                }
                agreeingPeers++
                if (checkedTip.cumulativeChainWork > currentTip.cumulativeChainWork) {
                    bestChain = continued
                    updateTipState(bestChain)
                }
                P2pSoloState.log("Independent peer verified selected chain ancestry at height " +
                    checkedTip.height)
            } catch (e: Exception) {
                removePeer(peer, e)
                P2pSoloState.log("Independent peer verification failed; peer removed: " +
                    (e.message ?: e.javaClass.simpleName))
            }
        }

        // A peer may extend the selected tip while this pass is running. Such a
        // continuation can increase chainwork, but the peers counted for the old tip
        // have not necessarily confirmed the newly selected tip. Recheck every live
        // peer against the final best-work tip and count only exact tip matches.
        var finalAgreement = 0
        var confirmationRound = 0
        while (confirmationRound < 3) {
            finalAgreement = 0
            var chainAdvanced = false
            for (peer in peersNearestToHeight(bestChain.tip().height)) {
                if (!running.get()) error("Mining stopped during final peer-quorum confirmation")
                try {
                    val confirmedChain = BitcoinP2pHeaderSynchronizer.synchronize(
                        peer = peer,
                        chain = bestChain.forkCopy(),
                        locatorHashes = { syncingChain -> BitcoinP2pHeaderSynchronizer.selectedTipProofLocator(syncingChain) },
                        onProgress = { tip, count ->
                            val progress = if (count == 0L) {
                                "selected tip echoed; no newer headers"
                            } else {
                                count.toString() + " continuation header(s)"
                            }
                            P2pSoloState.status = "Final quorum check: height " + tip.height +
                                " (" + progress + ")"
                        },
                        onValidatedHeaders = { batch ->
                            waitForSyncSafety("Final peer-quorum confirmation")
                            headerStore.appendValidatedBatch(batch)
                        }
                    )
                    val checkedTip = confirmedChain.tip()
                    requirePeerHeightIsNearValidatedTip(peer, checkedTip.height)
                    val selectedTip = bestChain.tip()
                    if (checkedTip.cumulativeChainWork > selectedTip.cumulativeChainWork) {
                        bestChain = confirmedChain
                        updateTipState(bestChain)
                        chainAdvanced = true
                        P2pSoloState.log(
                            "Higher-work continuation found during final quorum check; " +
                                "rechecking peers against the newly selected tip"
                        )
                        break
                    }
                    require(
                        checkedTip.height == selectedTip.height &&
                            checkedTip.hashDisplay == selectedTip.hashDisplay &&
                            checkedTip.cumulativeChainWork == selectedTip.cumulativeChainWork
                    ) {
                        "peer did not confirm the exact selected best-work header tip"
                    }
                    finalAgreement++
                } catch (e: Exception) {
                    removePeer(peer, e)
                    P2pSoloState.log(
                        "Peer did not confirm the final selected tip: " +
                            (e.message ?: e.javaClass.simpleName)
                    )
                }
            }
            if (chainAdvanced) {
                confirmationRound++
                continue
            }
            break
        }
        agreeingPeers = finalAgreement
        require(agreeingPeers >= MIN_INDEPENDENT_PEERS) {
            "Only " + agreeingPeers + " peer(s) confirmed the exact final best-work Mainnet tip; " +
                "two network-prefix-diverse peers are required before mining"
        }
        val tip = bestChain.tip()
        P2pSoloState.peerAgreement = agreeingPeers.toString() +
            " network-prefix-diverse peers verified selected header ancestry"
        P2pSoloState.log("Mobile sync quorum passed: " + agreeingPeers +
            " network-prefix-diverse peers; selected height " + tip.height)
        val validatedSnapshot = headerStore.captureValidatedSnapshot(bestChain)
        if (validatedSnapshot != null) {
            validatedJournalChain = bestChain.forkCopy()
            validatedJournalSnapshot = validatedSnapshot
            P2pSoloState.log(
                "Cached session-validated Mainnet header chain at height " +
                    tip.height + " for fast reconnect recovery"
            )
        } else {
            // A journal/chain mismatch is not a reason to relax validation. It only
            // disables the optimization, so the next recovery performs full replay.
            validatedJournalChain = null
            validatedJournalSnapshot = null
            P2pSoloState.log(
                "Session header cache disabled: durable journal does not exactly match the selected chain tip"
            )
        }
        return bestChain
    }

    /**
     * Rebuild a conflicting saved-checkpoint chain from Mainnet genesis using two
     * network-prefix-diverse peers. The candidate journal is never promoted unless
     * a second peer independently produces a linear header journal that is an exact
     * prefix/extension of the first and the selected chain has strictly greater
     * cumulative chainwork than the previously saved chain.
     */
    private fun attemptHigherWorkReorgRecovery(
        sourcePeer: BitcoinP2pPeer,
        savedChain: BitcoinMainnetHeaderChain
    ): ReorgRecoveryResult? {
        val savedWork = savedChain.tip().cumulativeChainWork
        val sourceFile = File.createTempFile(
            "lottery-mainnet-reorg-source-", ".dat", context.filesDir
        )
        val sourceStore = BitcoinHeaderStore(sourceFile)
        try {
            P2pSoloState.status = "Rebuilding alternate Mainnet ancestry from genesis"
            val sourceChain = synchronizeFromGenesis(
                sourcePeer, sourceStore, "Reorg candidate source peer"
            )
            require(sourceChain.tip().cumulativeChainWork > savedWork) {
                "candidate source peer does not have greater chainwork than the saved checkpoint"
            }

            for (verifier in peers.toList()) {
                if (verifier === sourcePeer) continue
                if (!running.get()) error("Mining stopped during independent reorganization verification")
                val verifierFile = File.createTempFile(
                    "lottery-mainnet-reorg-verifier-", ".dat", context.filesDir
                )
                val verifierStore = BitcoinHeaderStore(verifierFile)
                try {
                    P2pSoloState.status = "Independently rebuilding candidate ancestry from genesis"
                    val verifierChain = synchronizeFromGenesis(
                        verifier, verifierStore, "Reorg candidate verifier peer"
                    )
                    val sourcePrefix = sourceStore.isPrefixOf(verifierStore)
                    val verifierPrefix = verifierStore.isPrefixOf(sourceStore)
                    require(sourcePrefix || verifierPrefix) {
                        "independent peers returned different header branches; no atomic promotion"
                    }

                    val sourceTip = sourceChain.tip()
                    val verifierTip = verifierChain.tip()
                    require(
                        sourceTip.height == verifierTip.height &&
                            sourceTip.hashDisplay == verifierTip.hashDisplay &&
                            sourceTip.cumulativeChainWork == verifierTip.cumulativeChainWork &&
                            sourceStore.isPrefixOf(verifierStore) &&
                            verifierStore.isPrefixOf(sourceStore)
                    ) {
                        "independent peers do not agree on the same current best-work tip; " +
                            "higher-work journal will not be promoted"
                    }
                    val chosenStore: BitcoinHeaderStore = sourceStore
                    val chosenChain: BitcoinMainnetHeaderChain = sourceChain
                    require(chosenChain.tip().cumulativeChainWork > savedWork) {
                        "independently verified chain does not exceed saved cumulative chainwork"
                    }
                    require(chosenStore.storedHeight() == chosenChain.tip().height) {
                        "candidate journal height does not match its independently validated chain state"
                    }

                    // Keep the old journal intact unless both peers agreed on one
                    // exact linear ancestry and the candidate has strictly more work.
                    headerStore.promoteFrom(chosenStore)
                    updateTipState(chosenChain)
                    P2pSoloState.headerHeight = chosenChain.tip().height
                    P2pSoloState.headerHash = chosenChain.tip().hashDisplay
                    P2pSoloState.log(
                        "Reorg recovery verified by two network-prefix-diverse peers; " +
                            "higher-work journal promoted atomically"
                    )
                    return ReorgRecoveryResult(chosenChain, verifier, 2)
                } catch (verificationFailure: Exception) {
                    removePeer(verifier, verificationFailure)
                    P2pSoloState.log(
                        "Reorg verifier did not confirm the same higher-work ancestry: " +
                            (verificationFailure.message ?: verificationFailure.javaClass.simpleName)
                    )
                } finally {
                    if (verifierFile.exists()) verifierFile.delete()
                }
            }
            return null
        } finally {
            if (sourceFile.exists()) sourceFile.delete()
        }
    }

    /** Full, independently validated Genesis-to-tip sync into the specified journal. */
    private fun synchronizeFromGenesis(
        peer: BitcoinP2pPeer,
        destinationStore: BitcoinHeaderStore,
        stage: String
    ): BitcoinMainnetHeaderChain {
        val genesisChain = BitcoinMainnetHeaderChain.fromGenesis()
        val synced = BitcoinP2pHeaderSynchronizer.synchronize(
            peer = peer,
            chain = genesisChain,
            locatorHashes = { syncingChain -> BitcoinP2pHeaderSynchronizer.selectedTipProofLocator(syncingChain) },
            onProgress = { tip, count ->
                P2pSoloState.headerHeight = tip.height
                P2pSoloState.headerHash = tip.hashDisplay
                P2pSoloState.status =
                    "$stage: validated height ${tip.height} ($count headers received)"
            },
            onValidatedHeaders = { batch ->
                waitForSyncSafety(stage)
                destinationStore.appendValidatedBatch(batch)
            }
        )
        require(destinationStore.storedHeight() == synced.tip().height) {
            "Genesis sync finished but persisted candidate journal height differs from validated tip"
        }
        return synced
    }

    /**
     * start_height is untrusted peer metadata, not a consensus checkpoint. It is used
     * only as a conservative stale-tip guard after the actual header stream has been
     * validated. A peer claiming a much higher height but ending its header stream far
     * behind is not counted toward Mainnet quorum.
     */
    private fun requirePeerHeightIsNearValidatedTip(
        peer: BitcoinP2pPeer,
        validatedTipHeight: Long
    ) {
        val advertisedHeight = peerStartHeightByConnection[peer] ?: return
        require(P2pPeerHeightGate.hasAcceptableLag(
            advertisedHeight,
            validatedTipHeight,
            MAX_ADVERTISED_HEIGHT_LAG
        )) {
            "peer advertised start height $advertisedHeight but its validated header stream ends at " +
                "$validatedTipHeight (more than $MAX_ADVERTISED_HEIGHT_LAG blocks behind); refusing stale tip"
        }
    }

    private fun maskBitcoinAddress(address: String): String =
        if (address.length >= 12) address.take(5) + "…" + address.takeLast(5) else "provided (masked)"

    /**
     * Runs off the mining and Android UI threads. Public explorers receive only
     * the public coinbase txid and are used as a cross-check, not as a mining pool.
     * If the app is stopped, the record remains durable and is rechecked next start
     * or through the dashboard's manual verification action.
     */
    private fun startPayoutMonitor() {
        if (payoutMonitorThread?.isAlive == true) return
        payoutMonitorThread = Thread({
            while (running.get()) {
                // Keep checking mature outputs too: deep confirmations reduce reorg
                // risk but never make the record immune to a later chain reorganization.
                val records = PayoutVerificationScheduler.nextBatch(PayoutWatchStore.all(context))
                for (record in records) {
                    if (!running.get()) break
                    try {
                        val verification = BitcoinPayoutExplorerVerifier.verify(record)
                        val updated = record.copy(
                            status = verification.status,
                            confirmations = verification.confirmations,
                            verifiedBlockHash = verification.blockHash,
                            verifiedBlockHeight = verification.blockHeight,
                            sourceAgreement = verification.sourceAgreement,
                            lastCheckedAtMillis = verification.checkedAtMillis,
                            detail = verification.detail
                        )
                        val saved = PayoutWatchStore.update(context, updated)
                        val latest = PayoutWatchStore.latest(context)
                        val authoritative = if (saved) {
                            PayoutWatchStore.all(context).firstOrNull {
                                it.blockHash.equals(updated.blockHash, ignoreCase = true)
                            }
                        } else null
                        if (latest?.blockHash.equals(updated.blockHash, ignoreCase = true) &&
                            authoritative != null
                        ) {
                            // UI/state must reflect the store's accepted result, not a
                            // possibly stale explorer response that lost the timestamp race.
                            P2pSoloState.applyPayoutRecord(authoritative)
                            P2pSoloState.log("Payout watch: " + authoritative.status +
                                " · " + authoritative.confirmations + " confirmation(s) · " +
                                authoritative.sourceAgreement)
                        }
                    } catch (failure: Exception) {
                        P2pSoloState.log("Payout watch check unavailable: " +
                            (failure.message ?: failure.javaClass.simpleName))
                    }
                }
                synchronized(payoutWatchSignal) {
                    if (running.get()) {
                        try {
                            payoutWatchSignal.wait(120_000L)
                        } catch (_: InterruptedException) {
                            if (!running.get()) break
                        }
                    }
                }
            }
        }, "bitcoin-payout-watch").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
            start()
        }
    }

    /** Record a bounded retry cooldown after a peer fails transport or chain verification. */
    private fun markPeerFailed(address: String, failure: Throwable? = null): Long {
        val nowElapsed = SystemClock.elapsedRealtime()
        // Bound the session-only fallback map even when many DNS endpoints fail.
        peerRetryAfterElapsedMs.entries.forEach { entry ->
            if (entry.value <= nowElapsed) peerRetryAfterElapsedMs.remove(entry.key, entry.value)
        }
        val existingRetryAfter = peerRetryAfterElapsedMs[address]
        if (existingRetryAfter != null && existingRetryAfter > nowElapsed) {
            return existingRetryAfter - nowElapsed
        }
        if (peerRetryAfterElapsedMs.size >= 128) {
            peerRetryAfterElapsedMs.entries.minByOrNull { it.value }?.let { oldest ->
                peerRetryAfterElapsedMs.remove(oldest.key, oldest.value)
            }
        }
        val persistedCooldown = peerAddressCache.markFailed(address)
        val cooldownMs = persistedCooldown ?: PEER_FAILURE_FALLBACK_COOLDOWN_MS
        peerRetryAfterElapsedMs[address] = nowElapsed + cooldownMs
        val category = when {
            failure?.message?.contains("block-serving", ignoreCase = true) == true -> "service-capability"
            failure is SocketTimeoutException -> "timeout"
            failure is SocketException || failure is EOFException -> "transport"
            failure is CompetingHeaderBranchException -> "chain-ancestry"
            failure == null -> "peer-disconnected"
            else -> "protocol-or-validation"
        }
        P2pSoloState.log(
            "Peer endpoint " + address + " quarantined for " + (cooldownMs / 1_000L) +
                "s (" + category + "); cached entry evicted and DNS retries will skip it during cooldown"
        )
        return cooldownMs
    }

    private fun isPeerCoolingDown(address: String): Boolean {
        val retryAfter = peerRetryAfterElapsedMs[address]
        if (retryAfter != null) {
            if (SystemClock.elapsedRealtime() < retryAfter) return true
            peerRetryAfterElapsedMs.remove(address, retryAfter)
        }
        return peerAddressCache.isQuarantined(address)
    }

    /** Remove one socket and refresh connection-derived diagnostics atomically enough for UI snapshots. */
    private fun removePeer(peer: BitcoinP2pPeer, failure: Throwable? = null) {
        val failedAddress = peerAddressByConnection[peer]
        if (failedAddress != null) markPeerFailed(failedAddress, failure)
        try { peer.close() } catch (_: Exception) { }
        readerPeers.remove(peer)
        expectedPongs.remove(peer)
        blockRelayPeers.remove(peer)
        peers.remove(peer)
        peerAddressByConnection.remove(peer)
        peerStartHeightByConnection.remove(peer)
        P2pSoloState.blockRelayPeerCount = blockRelayPeers.size
        P2pSoloState.peerCount = peers.size
        P2pSoloState.peerAddresses = peerAddressByConnection.values.sorted().joinToString()
        if (running.get() && blockRelayPeers.isEmpty()) {
            quorumLost.set(true)
            P2pSoloState.status =
                "No block-serving peer remains; mining paused until a relay-capable peer reconnects"
            P2pSoloState.peerAgreement =
                "header quorum may remain, but no NODE_NETWORK/NODE_NETWORK_LIMITED block relay peer is connected"
            scannerRef.get()?.cancel()
            P2pSoloState.log("Last block-serving peer disconnected; stopping nonce search and rebuilding peer quorum")
        }
        refreshPeerAgreementAfterDisconnect()
    }

    /** Keep peer-agreement telemetry aligned with the peers still connected. */
    private fun refreshPeerAgreementAfterDisconnect() {
        val count = peers.size
        P2pSoloState.peerAgreement = when {
            count < MIN_INDEPENDENT_PEERS ->
                "only $count connected peer(s) remain; independent quorum unavailable"
            quorumLost.get() ->
                "$count peer(s) connected; selected-tip revalidation is pending"
            else ->
                "$count peer(s) remain from the last independent selected-tip verification"
        }
    }

    private fun startPeerReaders() {
        peers.forEach { peer ->
            if (readerPeers.add(peer)) {
                val index = peers.indexOf(peer)
                val expectedPong = AtomicReference<ByteArray?>(null)
                expectedPongs[peer] = expectedPong

                val reader = Thread(
                    { peerReadLoop(index, peer, expectedPong) },
                    "bitcoin-p2p-peer-" + index
                ).apply {
                    isDaemon = true
                    readerThreads.add(this)
                    start()
                }
                val heartbeat = Thread(
                    { peerHeartbeatLoop(peer, expectedPong) },
                    "bitcoin-p2p-heartbeat-" + index
                ).apply {
                    isDaemon = true
                    heartbeatThreads.add(this)
                    start()
                }
            }
        }
    }

    /**
     * Mobile networks can silently black-hole an established TCP socket without
     * delivering FIN/RST. A ping must receive its matching pong within the timeout;
     * otherwise close the socket so the normal peer-reader path drops quorum and
     * triggers independent-chain revalidation before mining resumes.
     */
    private fun peerHeartbeatLoop(
        peer: BitcoinP2pPeer,
        expectedPong: AtomicReference<ByteArray?>
    ) {
        try {
            while (running.get() && peers.contains(peer)) {
                val nonceValue = System.nanoTime() xor peer.hashCode().toLong()
                val nonce = ByteArray(8) { index ->
                    (nonceValue ushr (index * 8)).toByte()
                }
                expectedPong.set(nonce)
                peer.send("ping", nonce)

                val sentAt = SystemClock.elapsedRealtime()
                while (running.get() && peers.contains(peer) &&
                    expectedPong.get() != null &&
                    SystemClock.elapsedRealtime() - sentAt < PEER_HEARTBEAT_TIMEOUT_MS
                ) {
                    Thread.sleep(500L)
                }
                if (expectedPong.get() != null && running.get() && peers.contains(peer)) {
                    P2pSoloState.log("Peer heartbeat timed out; closing stale P2P socket")
                    peer.close()
                    return
                }
                Thread.sleep(PEER_HEARTBEAT_INTERVAL_MS)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (failure: Exception) {
            if (running.get() && peers.contains(peer)) {
                P2pSoloState.log(
                    "Peer heartbeat failed; closing socket: " +
                        (failure.message ?: failure.javaClass.simpleName)
                )
                try { peer.close() } catch (_: Exception) { }
            }
        } finally {
            expectedPongs.remove(peer, expectedPong)
            heartbeatThreads.remove(Thread.currentThread())
        }
    }

    /**
     * Retry transient mobile-network failures, but never mine on a stale or
     * uncorroborated chain. All sockets are closed before synchronization restarts.
     */
    private fun recoverPeerQuorum() {
        if (!running.get()) return
        P2pSoloState.updateSessionLifecycle("RECOVERING_PEERS")
        scannerRef.get()?.cancel()
        quorumLost.set(true)
        val quorumWaitDecision = miningAiAgent.evaluate(
            MiningAiInput(
                candidateId = "quorum-recovery",
                elapsedRealtimeMillis = SystemClock.elapsedRealtime(),
                safetyWorkerLimit = 0,
                currentWorkerCount = P2pSoloState.miningAiWorkerCount,
                hashrateHps = 0.0,
                candidateHashes = 0L,
                candidateElapsedSeconds = 0.0,
                connectedPeers = peers.size,
                blockServingPeers = blockRelayPeers.size,
                independentQuorumVerified = false,
                target = null,
                difficultyForecast = chain?.difficultyWindowForecast()
            )
        )
        publishMiningAiDecision(quorumWaitDecision)
        P2pSoloState.status = "Peer quorum lost; reconnecting before mining resumes"
        P2pSoloState.hashrate = 0.0
        P2pSoloState.activeWorkers = 0
        // Preserve the last candidate's coherent lane/hash snapshot for diagnostics.
        // No worker is active while quorum is being rebuilt; a new candidate resets it.
        P2pSoloState.currentBlockTarget = null
        P2pSoloState.currentNetworkDifficulty = 0.0
        MinerState.hashrate = 0.0
        MinerState.activeThreads = 0
        MinerState.connected = false
        peers.forEach { try { it.close() } catch (_: Exception) { } }
        blockRelayPeers.clear()
        peers.clear()
        peerAddressByConnection.clear()
        peerStartHeightByConnection.clear()
        P2pSoloState.blockRelayPeerCount = 0
        readerPeers.clear()
        heartbeatThreads.forEach { it.interrupt() }
        expectedPongs.clear()
        P2pSoloState.peerCount = 0
        P2pSoloState.peerAddresses = ""
        P2pSoloState.peerAgreement = "quorum lost; mining paused until two independent peers revalidate the selected chain"

        var delayMs = 2_000L
        while (running.get() && (quorumLost.get() || !hasMiningPeerRequirements())) {
            try {
                P2pSoloState.status = "Recovering Bitcoin Mainnet peer connections"
                connectToPeers()
                P2pSoloState.updateSessionLifecycle("SYNCING_HEADERS")
                val recoveredChain = synchronizeIndependentPeers()
                check(hasMiningPeerRequirements()) {
                    "Independent header quorum passed, but no block-serving peer survived ancestry verification; retrying peer discovery"
                }
                chain = recoveredChain
                updateTipState(recoveredChain)
                peers.forEach { it.requestHeadersAnnouncements() }
                quorumLost.set(false)
                P2pSoloState.updateSessionLifecycle("READY")
                startPeerReaders()
                P2pSoloState.log("Peer quorum restored after independent ancestry revalidation; mining may resume")
                P2pSoloState.status = "Peer quorum restored; resuming SHA256d search"
                return
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (failure: Exception) {
                P2pSoloState.log("Peer recovery attempt failed: " + (failure.message ?: failure.javaClass.simpleName))
                peers.forEach { try { it.close() } catch (_: Exception) { } }
                blockRelayPeers.clear()
                peers.clear()
                peerAddressByConnection.clear()
        peerStartHeightByConnection.clear()
                readerPeers.clear()
                P2pSoloState.blockRelayPeerCount = 0
                P2pSoloState.peerCount = 0
                P2pSoloState.peerAddresses = ""
                try { Thread.sleep(delayMs) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
                delayMs = (delayMs * 2L).coerceAtMost(30_000L)
            }
        }
    }

    private fun peerReadLoop(index: Int, peer: BitcoinP2pPeer, expectedPong: AtomicReference<ByteArray?>) {
        while (running.get()) {
            try {
                val message = peer.receiveMessage()
                when (message.command) {
                    "ping" -> {
                        require(message.payload.size == 8) { "invalid ping payload" }
                        peer.send("pong", message.payload)
                    }
                    "headers" -> handlePeerHeaders(peer, message.payload)
                    "getheaders" -> {
                        var served = false
                        var response = BitcoinP2pSync.buildHeaders(emptyList())
                        val activeTip = chain?.tip()
                        for (block in blockCache.values.toList()) {
                            if (block.size < 80 || activeTip == null) continue
                            val cachedHeader = try {
                                BitcoinHeader.parseAndCheck(block.copyOfRange(0, 80))
                            } catch (_: Exception) {
                                continue
                            }
                            // Never help a peer advance using a cached candidate whose parent
                            // is no longer the selected, quorum-validated Mainnet tip.
                            if (!cachedHeader.previousHash.contentEquals(activeTip.hashInternal)) continue
                            val prepared = BitcoinP2pBlockRelay.prepareHeadersResponse(
                                message.payload,
                                block
                            )
                            if (prepared.count > 0) {
                                response = prepared.payload
                                served = true
                                break
                            }
                        }
                        peer.send("headers", response)
                        if (served) {
                            P2pSoloState.log("Peer $index requested headers from a known parent; candidate header returned")
                        }
                    }
                    "inv" -> {
                        val items = BitcoinP2pBlockRelay.parseInventoryPayload(message.payload)
                        if (items.any {
                            it.type == BitcoinP2pBlockRelay.MSG_BLOCK ||
                                it.type == BitcoinP2pBlockRelay.MSG_WITNESS_BLOCK
                        }) {
                            chain?.let { peer.requestHeaders(headerStore.locatorHashes()) }
                        }
                    }
                    "getdata" -> {
                        blockCache.values.toList().forEach { block ->
                            if (BitcoinP2pBlockRelay.serveGetData(peer, message.payload, block)) {
                                P2pSoloState.blockRequestsServed++
                                P2pSoloState.log("Peer " + index +
                                    " requested an announced block; block payload sent")
                            }
                        }
                    }
                    "pong" -> {
                        require(message.payload.size == 8) { "invalid pong payload" }
                        val expected = expectedPong.get()
                        if (expected != null && expected.contentEquals(message.payload)) {
                            expectedPong.compareAndSet(expected, null)
                        }
                    }
                    "sendheaders", "sendaddrv2", "wtxidrelay", "verack" ->
                        require(message.payload.isEmpty()) { "unexpected capability payload" }
                    "reject" -> {
                        val rejection = BitcoinP2pCodec.parseRejectPayload(message.payload)
                        P2pSoloState.peerRejectMessages++
                        P2pSoloState.lastPeerReject =
                            "${rejection.message} code=${rejection.code}: ${rejection.reason}" +
                                if (rejection.dataHex.isNotBlank()) " data=${rejection.dataHex}" else ""
                        P2pSoloState.log("Peer $index reject: ${P2pSoloState.lastPeerReject}")
                    }
                    else -> { /* bounded, checksum-validated message not needed by this client */ }
                }
            } catch (_: SocketTimeoutException) {
                // Quiet peers are not automatically disconnected.
            } catch (e: Exception) {
                if (running.get()) P2pSoloState.log("Peer " + index + " disconnected/invalid: " + e.message)
                removePeer(peer, e)
                if (e is CompetingHeaderBranchException) {
                    quorumLost.set(true)
                    tipChanged.set(true)
                    P2pSoloState.peerAgreement =
                        "possible competing Mainnet branch detected; two-peer best-work revalidation required"
                    P2pSoloState.status =
                        "Possible Mainnet reorganization; mining paused for independent peer revalidation"
                    P2pSoloState.log(
                        "Competing header branch observed; offending peer removed; " +
                            "automatic independent quorum recovery started"
                    )
                    scannerRef.get()?.cancel()
                } else if (peers.size < MIN_INDEPENDENT_PEERS && running.get()) {
                    quorumLost.set(true)
                    P2pSoloState.status = "Peer quorum lost; mining paused for automatic recovery"
                    P2pSoloState.peerAgreement = "only " + peers.size + " verified network-prefix-diverse peer(s) remain; revalidation required"
                    scannerRef.get()?.cancel()
                }
                break
            }
        }
        // Reconnects create fresh reader threads; drop terminated readers so a long-running
        // phone session does not retain one Thread object for every historical peer.
        readerThreads.remove(Thread.currentThread())
    }

    @Synchronized
    private fun handlePeerHeaders(peer: BitcoinP2pPeer, payload: ByteArray) {
        val headers = BitcoinP2pSync.parseHeaders(payload, verifyProofOfWork = false)
        if (headers.isEmpty()) return
        val activeChain = chain ?: return
        val oldTip = activeChain.tip()
        val knownLocalCandidateHashes = blockCache.keys.toSet()
        val echoedLocalCandidate = headers.any { raw ->
            try {
                BitcoinHeader.parseAndCheck(raw).hashDisplay in knownLocalCandidateHashes
            } catch (_: Exception) {
                false
            }
        }
        if (echoedLocalCandidate) {
            P2pSoloState.peerHeaderObserved = true
            P2pSoloState.log(
                "Peer announced a header matching a locally relayed candidate; this is header observation, not block acceptance"
            )
        }

        // Do not let an invalid direct extension repeatedly cancel valid work.
        // Validate on a forked in-memory chain: no durable journal or selected tip
        // is changed by an unsolicited announcement. A genuine competing branch
        // still propagates CompetingHeaderBranchException to the existing reorg path.
        val announcedTip = try {
            activeChain.validateHeaderAnnouncement(
                headers,
                System.currentTimeMillis() / 1000L
            )
        } catch (competing: CompetingHeaderBranchException) {
            throw competing
        } catch (invalid: Exception) {
            // Let the peer-reader's ordinary failure path close this peer and
            // preserve quorum while at least two independently verified peers remain.
            throw IllegalArgumentException(
                "peer announced an invalid Mainnet header extension: " +
                    (invalid.message ?: invalid.javaClass.simpleName),
                invalid
            )
        }

        // Another peer may already have applied exactly the same tip while this
        // message was queued. An empty extension is a duplicate, not a new tip.
        if (announcedTip.height == oldTip.height && announcedTip.hashDisplay == oldTip.hashDisplay) {
            return
        }

        // A single valid unsolicited header announcement is not an independent
        // quorum. Pause this candidate and revalidate the best-work ancestry across
        // independent peers before constructing any new Mainnet candidate.
        quorumLost.set(true)
        tipChanged.set(true)
        P2pSoloState.peerAgreement =
            "valid new header announced by one peer; independent best-work revalidation required"
        P2pSoloState.status = "New valid Mainnet header announced; mining paused for peer-quorum revalidation"
        P2pSoloState.log(
            "Peer announced a consensus-valid header beyond the selected tip; " +
                "stale work cancelled and independent peer quorum revalidation required"
        )
        scannerRef.get()?.cancel()
    }

    private fun updateTipState(activeChain: BitcoinMainnetHeaderChain) {
        val tip = activeChain.tip()
        P2pSoloState.headerHeight = tip.height
        P2pSoloState.headerHash = tip.hashDisplay
        val diff1 = java.math.BigInteger.valueOf(65_535L).shiftLeft(208)
        MinerState.netDiff = diff1.toBigDecimal().divide(tip.cumulativeChainWork.let {
            BitcoinHeader.compactToTarget(tip.bits).toBigDecimal()
        }, 8, java.math.RoundingMode.HALF_UP).toDouble()
    }

    private fun publishMiningAiDecision(decision: MiningAiDecision) = synchronized(P2pSoloState) {
        P2pSoloState.miningAiStatus = decision.state
        P2pSoloState.miningAiAction = decision.action
        P2pSoloState.miningAiReason = decision.reason
        P2pSoloState.miningAiWorkerCount = decision.workerCount
        P2pSoloState.miningAiDifficultyForecast = decision.difficultyForecastLabel
        P2pSoloState.miningAiDifficultyChangePercent = decision.difficultyChangePercent
        P2pSoloState.miningAiExpectedBlockInterval = decision.expectedBlockSeconds?.let {
            BitcoinMiningProbability.formatExpectedInterval(it)
        } ?: "Waiting for measured hashrate"
        P2pSoloState.miningAiChance24hPercent = decision.chance24hPercent
        P2pSoloState.miningAiTargetDifficulty = decision.targetDifficulty
        P2pSoloState.miningAiEstimatedNetworkHashrateHps = decision.estimatedNetworkHashrateHps
        P2pSoloState.miningAiEstimatedDeviceSharePercent = decision.estimatedDeviceSharePercent
        P2pSoloState.miningAiExpectedBlocksPerDay = decision.expectedBlocksPerDay
        P2pSoloState.miningAiCandidateCoveragePercent = decision.candidateCoveragePercent
        P2pSoloState.miningAiCandidateBestHashDifficulty = decision.candidateBestHashDifficulty
        P2pSoloState.miningAiMeasuredBestWorkerCount = decision.measuredBestWorkerCount
        P2pSoloState.miningAiMeasuredBestHashrateHps = decision.measuredBestHashrateHps
        P2pSoloState.miningAiMeasurementSampleCount = decision.measurementSampleCount
        P2pSoloState.miningAiMeasurementPhase = decision.measurementPhase
        P2pSoloState.miningAiPendingWorkerCount = decision.pendingWorkerCount
        P2pSoloState.miningAiCoinbaseRewardSats = decision.coinbaseRewardSats
        P2pSoloState.miningAiFeeOpportunityStatus = decision.feeOpportunityStatus
        P2pSoloState.miningAiCandidateChainStatus = decision.candidateChainStatus
        P2pSoloState.miningAiOpportunitySummary = decision.opportunitySummary
        P2pSoloState.miningAiUpdatedAtMillis = System.currentTimeMillis()
        // Publish the immutable sample only after its individual UI fields have been updated.
        P2pSoloState.miningAiSnapshot = decision
        val signature = listOf(
            decision.state,
            decision.action,
            decision.workerCount.toString(),
            decision.difficultyForecastLabel
        ).joinToString("|")
        if (signature != lastMiningAiSignature) {
            P2pSoloState.log(
                "Mining AI Agent: " + decision.state + " · workers=" + decision.workerCount +
                    " · " + decision.action + " · retarget=" + decision.difficultyForecastLabel
            )
            lastMiningAiSignature = signature
        }
    }

    @Synchronized
    private fun readSafety(): Safety {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return Safety(
                workers = 0,
                requestedWorkers = 0,
                maximumAllowedWorkers = 0,
                reason = "Battery information unavailable; mining paused",
                battery = null,
                temperatureC = null,
                plugged = false,
                thermalLabel = "UNKNOWN"
            )
        val level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val battery = if (level >= 0 && scale > 0) level * 100 / scale else null
        val plugged = batteryIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val rawTemperature = batteryIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
        val temperature = if (rawTemperature > 0) rawTemperature / 10.0 else null
        if (maximumBatteryPercent < 100 && battery != null) {
            if (!batteryLimitHit && battery >= maximumBatteryPercent) batteryLimitHit = true
            else if (batteryLimitHit && battery < maximumBatteryPercent - 2) batteryLimitHit = false
        }
        if (battery != null) {
            lowBatteryLimitHit = BatteryMiningSafetyPolicy.shouldPause(
                batteryPercent = battery,
                alreadyPaused = lowBatteryLimitHit
            )
        }
        if (temperature != null) {
            if (temperature >= maxTemperatureC) temperatureHot = true
            else if (temperature <= maxTemperatureC - 4.0) temperatureHot = false
        }
        val requested = when {
            battery == null -> 0
            lowBatteryLimitHit || batteryLimitHit || temperatureHot -> 0
            else -> configuredWorkers
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermal = if (Build.VERSION.SDK_INT >= 29) pm.currentThermalStatus else ThermalWorkerPolicy.UNKNOWN
        // Android's thermal-headroom API can return NaN when polled too frequently.
        // Cache a sample for at least 10 seconds; thermal status itself is still read
        // on every safety check.
        val headroom = if (Build.VERSION.SDK_INT >= 30) {
            thermalHeadroomSampler.sample(SystemClock.elapsedRealtime()) {
                pm.getThermalHeadroom(10)
            }
        } else Float.NaN
        // API 35+ exposes OEM-calibrated forecast thresholds. Android 16 can
        // update these thresholds while the device state changes, so refresh them
        // periodically rather than treating them as immutable process metadata.
        val thermalThresholds = if (Build.VERSION.SDK_INT >= 35) {
            val now = SystemClock.elapsedRealtime()
            val cached = cachedThermalThresholds
            if (cached == null || cachedThermalThresholdsAtMs == Long.MIN_VALUE ||
                now - cachedThermalThresholdsAtMs >= 60_000L
            ) {
                val fetched = try {
                    pm.getThermalHeadroomThresholds().toMap()
                } catch (_: Exception) {
                    cached ?: emptyMap()
                }
                cachedThermalThresholds = fetched
                cachedThermalThresholdsAtMs = now
                fetched
            } else {
                cached
            }
        } else emptyMap()
        val activeCoolingModeEnabled = context.getSharedPreferences("cfg", Context.MODE_PRIVATE)
            .getBoolean("activeCoolingModeEnabled", false)
        val decision = thermalWorkerGovernor.evaluate(
            configuredWorkers = configuredWorkers,
            requestedWorkers = requested,
            thermalStatus = thermal,
            thermalHeadroom = headroom,
            nowElapsedRealtimeMs = SystemClock.elapsedRealtime(),
            thermalThresholds = thermalThresholds,
            activeCoolingMode = activeCoolingModeEnabled
        )
        val reason = when {
            battery == null -> "Battery data unavailable; mining paused"
            lowBatteryLimitHit -> "Battery below 20%; mining paused until 25%"
            batteryLimitHit -> "Battery limit reached; cooling/power pause"
            temperatureHot -> "Battery temperature high; cooling pause"
            decision.reason.isNotEmpty() -> decision.reason
            temperature == null -> "Battery temperature unavailable; relying on Android thermal telemetry"
            else -> ""
        }
        return Safety(
            workers = decision.workerCount,
            requestedWorkers = requested,
            maximumAllowedWorkers = decision.maximumAllowedWorkers,
            reason = reason,
            battery = battery,
            temperatureC = temperature,
            plugged = plugged,
            thermalLabel = decision.statusLabel
        )
    }

    @Synchronized
    private fun applySafety(safety: Safety) {
        P2pSoloState.batteryPercent = safety.battery
        P2pSoloState.batteryTemperatureC = safety.temperatureC
        P2pSoloState.thermalStatus = safety.thermalLabel
        P2pSoloState.pauseReason = if (safety.workers == 0) safety.reason else ""
        P2pSoloState.requestedWorkers = safety.requestedWorkers
        P2pSoloState.maximumAllowedWorkers = safety.maximumAllowedWorkers
        P2pSoloState.allowedWorkers = safety.workers
        P2pSoloState.workerPolicyReason = safety.reason.ifBlank {
            "No battery/thermal worker cap; configured workers permitted"
        }
        val thermalCategory = safety.thermalLabel.substringBefore(" ·")
        val reasonCategory = safety.reason.substringBefore(" (").substringBefore(" ·")
        val policySignature = listOf(
            safety.requestedWorkers.toString(),
            safety.maximumAllowedWorkers.toString(),
            safety.workers.toString(),
            thermalCategory,
            reasonCategory
        ).joinToString("|")
        if (policySignature != lastWorkerPolicySignature) {
            P2pSoloState.log(
                "Worker policy: configured=" + configuredWorkers +
                    " requested=" + safety.requestedWorkers +
                    " thermal cap=" + safety.maximumAllowedWorkers +
                    " allowed=" + safety.workers +
                    "; thermal=" + safety.thermalLabel +
                    "; reason=" + safety.reason.ifBlank { "none" }
            )
            lastWorkerPolicySignature = policySignature
        }
        if (safety.workers == 0) {
            // No scanner should be active after a fail-safe pause. Report actual
            // execution as zero; allowedWorkers is maintained separately below.
            P2pSoloState.activeWorkers = 0
            P2pSoloState.hashrate = 0.0
            MinerState.hashrate = 0.0
            MinerState.activeThreads = 0
        }
        MinerState.batteryAvailable = safety.battery != null
        MinerState.battery = safety.battery ?: 0
        MinerState.plugged = safety.plugged
        MinerState.tempAvailable = safety.temperatureC != null
        MinerState.tempC = safety.temperatureC ?: Double.NaN
        MinerState.androidThermalStatus = safety.thermalLabel
        // activeThreads is the scanner's measured live worker count, not the
        // policy's allowed worker cap. Progress callbacks update it from native execution.
        MinerState.totalThreads = configuredWorkers
        MinerState.pauseReason = if (safety.reason.isNotEmpty()) safety.reason else ""
    }

    private fun encodeExtraNonce(value: Long): ByteArray =
        ByteArray(8) { index -> (value ushr (56 - index * 8)).toByte() }
}
