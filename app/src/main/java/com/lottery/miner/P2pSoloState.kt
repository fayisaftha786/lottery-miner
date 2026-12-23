package com.lottery.miner

/** Accounting is not applicable until a real candidate scan has started. */
internal enum class CandidateAccountingStatus { NOT_APPLICABLE, PASS, MISMATCH }

/** One lock-consistent diagnostic view of the active/last candidate's scan accounting. */
internal data class CandidateProgressSnapshot(
    val hashes: Long,
    val expectedHashes: Long,
    val candidateHeight: Long,
    val candidateParentHash: String,
    val extraNonce: Long,
    val laneHashes: List<Long>,
    val workerHashes: List<Long>,
    val candidateWorkerCount: Int,
    val scanStatus: String,
    val progressedLanes: Int
) {
    private fun isNotStarted(): Boolean =
        candidateHeight == 0L && hashes == 0L && scanStatus == "NOT_STARTED"

    private fun totalMatches(values: List<Long>): Boolean = try {
        values.fold(0L) { total, value -> Math.addExact(total, value) } == hashes
    } catch (_: ArithmeticException) {
        false
    }

    fun laneAccountingStatus(expectedLaneCount: Int = NonceLanes.DEFAULT_LANES): CandidateAccountingStatus {
        if (isNotStarted()) return CandidateAccountingStatus.NOT_APPLICABLE
        if (candidateHeight <= 0L || scanStatus == "NOT_STARTED" ||
            laneHashes.size != expectedLaneCount || laneHashes.any { it < 0L }
        ) return CandidateAccountingStatus.MISMATCH
        return if (totalMatches(laneHashes)) CandidateAccountingStatus.PASS
        else CandidateAccountingStatus.MISMATCH
    }

    fun workerAccountingStatus(): CandidateAccountingStatus {
        if (isNotStarted()) return CandidateAccountingStatus.NOT_APPLICABLE
        if (candidateHeight <= 0L || scanStatus == "NOT_STARTED" ||
            candidateWorkerCount !in 1..8 || workerHashes.size != candidateWorkerCount ||
            workerHashes.any { it < 0L }
        ) return CandidateAccountingStatus.MISMATCH
        return if (totalMatches(workerHashes)) CandidateAccountingStatus.PASS
        else CandidateAccountingStatus.MISMATCH
    }
}

/** Candidate progress and its latest AI sample captured under one shared state lock. */
internal data class CandidateDiagnosticsSnapshot(
    val progress: CandidateProgressSnapshot,
    val miningAiDecision: MiningAiDecision?,
    val miningAiUpdatedAtMillis: Long
)

/** Truthful live status for direct-P2P mode; values come from real peer and scan events. */
object P2pSoloState {
    @Volatile var modeSelected = true
    @Volatile var running = false
    @Volatile var status = "Stopped"
    /** Explicit lifecycle distinguishes an idle app from a failed P2P session. */
    @Volatile var sessionLifecycle = "NOT_STARTED"
    @Volatile var sessionStartedAtMillis = 0L
    @Volatile var sessionStoppedAtMillis = 0L
    @Volatile var sessionError = ""
    @Volatile var peerCount = 0
    @Volatile var blockRelayPeerCount = 0
    @Volatile var peerAddresses = ""
    /** Peer-sync chain progress; independent quorum is reported separately. */
    @Volatile var headerHeight = 0L
    @Volatile var headerHash = ""
    /** Replay of the durable local 80-byte header journal, not network-sync progress. */
    @Volatile var headerReplayStatus = "NOT_STARTED"
    @Volatile var headerReplayHeight = 0L
    @Volatile var headerReplayTotal = 0L
    @Volatile var headerReplayError = ""
    @Volatile var peerAgreement = "not checked"
    /** Physical CPU execution threads (normally limited to the phone's available cores). */
    @Volatile var activeWorkers = 0
    @Volatile var allowedWorkers = 0
    @Volatile var configuredWorkers = 8
    /** Requested workers, maximum policy cap, and effective allowance from the latest live safety sample. */
    @Volatile var requestedWorkers = 0
    @Volatile var maximumAllowedWorkers = 0
    @Volatile var workerPolicyReason = "not evaluated"
    /** Physical worker count allocated to the current/last candidate scan. */
    @Volatile var candidateWorkerCount = 8
    /** Logical nonce partitions, independent of the physical CPU thread count. */
    @Volatile var progressedLanes = 0
    @Volatile var configuredLanes = NonceLanes.DEFAULT_LANES
    @Volatile var hashrate = 0.0
    @Volatile var currentBlockTarget: java.math.BigInteger? = null
    @Volatile var currentNetworkDifficulty = 0.0
    /** Identity and exact scan outcome for the most recent/current coinbase candidate. */
    @Volatile var currentCandidateHeight = 0L
    @Volatile var currentCandidateParentHash = ""
    @Volatile var currentCandidateExtraNonce = 0L
    @Volatile var currentCandidateExpectedHashes = NonceLanes.NONCE_SPACE
    @Volatile var currentCandidateScanStatus = "NOT_STARTED"
    /** Hash count for the most recent/current coinbase candidate, separate from session total. */
    @Volatile var currentCandidateHashes = 0L
    @Volatile var totalHashes = 0L
    @Volatile var laneHashes: List<Long> = emptyList()
    /** Physical CPU worker counters for the current/last candidate, indexed by worker ID. */
    @Volatile var workerHashes: List<Long> = emptyList()
    /** Lowest exact SHA256d hash observed in this mining session; not necessarily a valid block. */
    @Volatile var bestHashDisplay = ""
    @Volatile var bestHashDiff = 0.0
    @Volatile var bestHashNonce: Long? = null
    @Volatile var bestHashCandidateHeight = 0L
    @Volatile var bestHashExtraNonce = 0L
    @Volatile var lastBlockHash = ""
    @Volatile var blockPayloadPushes = 0
    @Volatile var blockRequestsServed = 0
    @Volatile var peerRejectMessages = 0
    @Volatile var lastPeerReject = ""
    @Volatile var peerHeaderObserved = false
    @Volatile var batteryPercent: Int? = null
    @Volatile var batteryTemperatureC: Double? = null
    @Volatile var thermalStatus = "N/A"
    /** True only when the runtime SHA256d core selected and self-tested the ARM SHA2 path. */
    @Volatile var nativeSha2HardwareEnabled: Boolean? = null
    /** 2 when the self-tested, measured-faster 2-way interleaved scan loop is active, 1 otherwise. */
    @Volatile var nativeInterleaveWays: Int? = null
    @Volatile var pauseReason = ""

    // On-device Mining AI Agent telemetry. Decisions are advisory and never
    // override consensus validation or the hard battery/thermal safety policy.
    @Volatile var miningAiStatus = "NOT_STARTED"
    @Volatile var miningAiAction = "Waiting for direct P2P mining"
    @Volatile var miningAiReason = ""
    @Volatile var miningAiWorkerCount = 0
    @Volatile var miningAiDifficultyForecast = "N/A"
    @Volatile var miningAiDifficultyChangePercent: Double? = null
    @Volatile var miningAiExpectedBlockInterval = "N/A"
    @Volatile var miningAiChance24hPercent: Double? = null
    @Volatile var miningAiTargetDifficulty: Double? = null
    @Volatile var miningAiEstimatedNetworkHashrateHps: Double? = null
    @Volatile var miningAiEstimatedDeviceSharePercent: Double? = null
    @Volatile var miningAiExpectedBlocksPerDay: Double? = null
    @Volatile var miningAiCandidateCoveragePercent: Double? = null
    @Volatile var miningAiCandidateBestHashDifficulty: Double? = null
    @Volatile var miningAiMeasuredBestWorkerCount: Int? = null
    @Volatile var miningAiMeasuredBestHashrateHps: Double? = null
    @Volatile var miningAiMeasurementSampleCount = 0
    @Volatile var miningAiMeasurementPhase = "NOT_STARTED"
    @Volatile var miningAiPendingWorkerCount: Int? = null
    @Volatile var miningAiCoinbaseRewardSats: Long? = null
    @Volatile var miningAiFeeOpportunityStatus = "N/A"
    @Volatile var miningAiCandidateChainStatus = "N/A"
    @Volatile var miningAiOpportunitySummary = "Waiting for live mining telemetry"
    @Volatile var miningAiUpdatedAtMillis = 0L
    /** Immutable decision snapshot; keeps candidate identity and its counters from one AI sample. */
    @Volatile internal var miningAiSnapshot: MiningAiDecision? = null

    // Persisted payout watch: candidate metadata is public; no wallet keys are stored.
    @Volatile var payoutStatus = "No locally found block candidate"
    @Volatile var payoutTxid = ""
    @Volatile var payoutBlockHash = ""
    @Volatile var payoutExplorerBlockHash = ""
    @Volatile var payoutBlockHeight = 0L
    @Volatile var payoutAmountSats = 0L
    @Volatile var payoutAddressMasked = ""
    @Volatile var payoutConfirmations = 0
    @Volatile var payoutSourceAgreement = "Not yet checked"
    @Volatile var payoutLastCheckedAtMillis = 0L
    @Volatile var payoutDetail = "A local candidate is not a confirmed or spendable payout."

    private val logs = ArrayDeque<String>()

    /** Monotonic revision lets the UI skip rebuilding an unchanged log view. */
    @Volatile var logVersion = 0L
        private set

    @Synchronized fun log(message: String) {
        val timestamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        logs.addLast(timestamp + " " + message)
        while (logs.size > 60) logs.removeFirst()
        logVersion++
    }

    /** Newest-first snapshot; the screen requests fewer entries than diagnostics export. */
    @Synchronized fun logText(maxEntries: Int = 60): String {
        require(maxEntries in 1..60)
        return logs.reversed().take(maxEntries).joinToString("\n")
    }

    /** Begin a genesis-to-tip replay of the exact durable header journal. */
    @Synchronized internal fun beginHeaderReplay(totalRecords: Long) {
        require(totalRecords >= 0L) { "header replay record count cannot be negative" }
        headerReplayHeight = 0L
        headerReplayTotal = totalRecords
        headerReplayError = ""
        headerReplayStatus = if (totalRecords == 0L) "NOT_REQUIRED" else "RUNNING"
    }

    /** Mark a previously replayed and quorum-validated in-memory chain as reused. */
    @Synchronized internal fun markHeaderReplayReused(totalRecords: Long, validatedHeight: Long) {
        require(totalRecords >= 0L && validatedHeight == totalRecords) {
            "reused header chain must match the exact saved journal height"
        }
        headerReplayHeight = validatedHeight
        headerReplayTotal = totalRecords
        headerReplayStatus = "REUSED_SESSION_CACHE"
        headerReplayError = ""
    }

    /** Publish strictly monotonic, bounded replay progress from validated batches. */
    @Synchronized internal fun updateHeaderReplay(validatedHeight: Long) {
        require(headerReplayStatus == "RUNNING") { "header replay is not active" }
        require(validatedHeight in headerReplayHeight..headerReplayTotal) {
            "header replay progress must be monotonic and within the saved journal"
        }
        headerReplayHeight = validatedHeight
    }

    /** Mark replay complete only when every saved record has been validated. */
    @Synchronized internal fun completeHeaderReplay(validatedHeight: Long) {
        require(validatedHeight == headerReplayTotal) {
            "completed header replay height must equal the saved journal record count"
        }
        headerReplayHeight = validatedHeight
        headerReplayStatus = if (validatedHeight == 0L) "NOT_REQUIRED" else "COMPLETE"
        headerReplayError = ""
    }

    @Synchronized internal fun cancelHeaderReplay(message: String) {
        headerReplayStatus = "CANCELLED"
        headerReplayError = message.take(240)
    }

    @Synchronized internal fun failHeaderReplay(message: String) {
        headerReplayStatus = "FAILED"
        headerReplayError = message.take(240)
    }

    @Synchronized internal fun updateSessionLifecycle(state: String, detail: String = "") {
        require(state in setOf(
            "STARTING", "INITIALIZING_NATIVE", "CONNECTING_PEERS", "SYNCING_HEADERS",
            "READY", "MINING", "SAFETY_PAUSED", "RECOVERING_PEERS", "STOPPING",
            "STOPPED", "ERROR"
        )) { "unknown P2P session lifecycle state" }
        sessionLifecycle = state
        if (detail.isNotBlank()) sessionError = detail.take(240)
        if (state == "STOPPED" || state == "ERROR") {
            sessionStoppedAtMillis = System.currentTimeMillis()
        }
    }

    @Synchronized fun reset(workers: Int) {
        modeSelected = true
        running = true
        status = "Starting direct Mainnet P2P"
        sessionLifecycle = "STARTING"
        sessionStartedAtMillis = System.currentTimeMillis()
        sessionStoppedAtMillis = 0L
        sessionError = ""
        peerCount = 0
        blockRelayPeerCount = 0
        peerAddresses = ""
        headerHeight = 0L
        headerHash = ""
        headerReplayStatus = "NOT_STARTED"
        headerReplayHeight = 0L
        headerReplayTotal = 0L
        headerReplayError = ""
        peerAgreement = "not checked"
        activeWorkers = 0
        allowedWorkers = 0
        configuredWorkers = workers
        requestedWorkers = 0
        maximumAllowedWorkers = 0
        workerPolicyReason = "not evaluated"
        candidateWorkerCount = workers
        progressedLanes = 0
        configuredLanes = NonceLanes.DEFAULT_LANES
        hashrate = 0.0
        currentBlockTarget = null
        currentNetworkDifficulty = 0.0
        currentCandidateHeight = 0L
        currentCandidateParentHash = ""
        currentCandidateExtraNonce = 0L
        currentCandidateExpectedHashes = NonceLanes.NONCE_SPACE
        currentCandidateScanStatus = "NOT_STARTED"
        currentCandidateHashes = 0L
        totalHashes = 0L
        laneHashes = List(NonceLanes.DEFAULT_LANES) { 0L }
        workerHashes = List(candidateWorkerCount) { 0L }
        bestHashDisplay = ""
        bestHashDiff = 0.0
        bestHashNonce = null
        bestHashCandidateHeight = 0L
        bestHashExtraNonce = 0L
        lastBlockHash = ""
        blockPayloadPushes = 0
        blockRequestsServed = 0
        peerRejectMessages = 0
        lastPeerReject = ""
        peerHeaderObserved = false
        batteryPercent = null
        batteryTemperatureC = null
        thermalStatus = "N/A"
        nativeSha2HardwareEnabled = null
        nativeInterleaveWays = null
        pauseReason = ""
        miningAiStatus = "NOT_STARTED"
        miningAiAction = "Waiting for direct P2P mining"
        miningAiReason = ""
        miningAiWorkerCount = 0
        miningAiDifficultyForecast = "N/A"
        miningAiDifficultyChangePercent = null
        miningAiExpectedBlockInterval = "N/A"
        miningAiChance24hPercent = null
        miningAiTargetDifficulty = null
        miningAiEstimatedNetworkHashrateHps = null
        miningAiEstimatedDeviceSharePercent = null
        miningAiExpectedBlocksPerDay = null
        miningAiCandidateCoveragePercent = null
        miningAiCandidateBestHashDifficulty = null
        miningAiMeasuredBestWorkerCount = null
        miningAiMeasuredBestHashrateHps = null
        miningAiMeasurementSampleCount = 0
        miningAiMeasurementPhase = "NOT_STARTED"
        miningAiPendingWorkerCount = null
        miningAiCoinbaseRewardSats = null
        miningAiFeeOpportunityStatus = "N/A"
        miningAiCandidateChainStatus = "N/A"
        miningAiOpportunitySummary = "Waiting for live mining telemetry"
        miningAiUpdatedAtMillis = 0L
        miningAiSnapshot = null
        payoutStatus = "No locally found block candidate"
        payoutTxid = ""
        payoutBlockHash = ""
        payoutExplorerBlockHash = ""
        payoutBlockHeight = 0L
        payoutAmountSats = 0L
        payoutAddressMasked = ""
        payoutConfirmations = 0
        payoutSourceAgreement = "Not yet checked"
        payoutLastCheckedAtMillis = 0L
        payoutDetail = "A local candidate is not a confirmed or spendable payout."
        logs.clear()
        logVersion++
    }

    /** Atomically starts a new coinbase candidate and resets its scan counters. */
    @Synchronized
    internal fun beginCandidateProgress(
        candidateHeight: Long,
        candidateParentHash: String,
        extraNonce: Long,
        workerCount: Int
    ) {
        require(candidateHeight > 0L)
        require(candidateParentHash.length == 64 && candidateParentHash.all { it in "0123456789abcdef" })
        require(extraNonce >= 0L)
        require(workerCount in 1..8)
        currentCandidateHeight = candidateHeight
        currentCandidateParentHash = candidateParentHash
        currentCandidateExtraNonce = extraNonce
        currentCandidateExpectedHashes = NonceLanes.NONCE_SPACE
        currentCandidateScanStatus = "SCANNING"
        currentCandidateHashes = 0L
        candidateWorkerCount = workerCount
        laneHashes = List(configuredLanes) { 0L }
        workerHashes = List(workerCount) { 0L }
        progressedLanes = 0
    }

    /** Publish terminal scan status under the same lock used by diagnostic snapshots. */
    @Synchronized
    internal fun updateCandidateScanStatus(status: String) {
        require(status.isNotBlank() && status.length <= 64)
        currentCandidateScanStatus = status
    }

    /**
     * Publishes one coherent candidate snapshot. Lane counts must sum to the candidate total;
     * callers synchronize the scanner's batch counters before constructing this snapshot.
     */
    @Synchronized internal fun updateCandidateProgress(
        candidateTotal: Long,
        perLane: List<Long>,
        perWorker: List<Long>,
        scanStatus: String? = null
    ) {
        require(candidateTotal in 0L..NonceLanes.NONCE_SPACE) {
            "candidate hash count is outside the uint32 nonce domain"
        }
        require(perLane.size == configuredLanes) { "candidate lane count does not match configuration" }
        require(perWorker.size == candidateWorkerCount) { "worker count does not match physical threads allocated to this candidate" }
        val nonceLanes = NonceLanes(configuredLanes)
        require(perLane.indices.all { perLane[it] <= nonceLanes.nonceCount(it) }) {
            "a logical lane cannot report more hashes than its assigned nonce range"
        }
        require(perLane.all { it >= 0L } && perWorker.all { it >= 0L }) {
            "lane and worker hashes cannot be negative"
        }
        val laneTotal = perLane.fold(0L) { sum, value -> Math.addExact(sum, value) }
        val workerTotal = perWorker.fold(0L) { sum, value -> Math.addExact(sum, value) }
        require(laneTotal == candidateTotal) { "per-lane hashes must equal the candidate hash total" }
        require(workerTotal == candidateTotal) { "per-worker hashes must equal the candidate hash total" }
        currentCandidateHashes = candidateTotal
        laneHashes = perLane.toList()
        workerHashes = perWorker.toList()
        candidateWorkerCount = perWorker.size
        progressedLanes = perLane.count { it > 0L }
        if (scanStatus != null) currentCandidateScanStatus = scanStatus
    }

    /** Capture total/lane/worker counters while holding the same lock as updates. */
    @Synchronized
    internal fun candidateProgressSnapshot(): CandidateProgressSnapshot = CandidateProgressSnapshot(
        hashes = currentCandidateHashes,
        expectedHashes = currentCandidateExpectedHashes,
        candidateHeight = currentCandidateHeight,
        candidateParentHash = currentCandidateParentHash,
        extraNonce = currentCandidateExtraNonce,
        laneHashes = laneHashes.toList(),
        workerHashes = workerHashes.toList(),
        candidateWorkerCount = candidateWorkerCount,
        scanStatus = currentCandidateScanStatus,
        progressedLanes = progressedLanes
    )

    /**
     * Capture candidate counters and the immutable AI sample while holding one shared lock.
     * AI publication uses the same monitor, so a report cannot pair old counters with a newer
     * sample from the same candidate and produce a false counter-regression warning.
     */
    @Synchronized
    internal fun candidateDiagnosticsSnapshot(): CandidateDiagnosticsSnapshot =
        CandidateDiagnosticsSnapshot(
            progress = candidateProgressSnapshot(),
            miningAiDecision = miningAiSnapshot,
            miningAiUpdatedAtMillis = miningAiUpdatedAtMillis
        )

    /**
     * Retain the smallest exact 256-bit hash seen across all candidates in this session.
     * Hash strings are lowercase hexadecimal in conventional big-endian display order.
     */
    @Synchronized internal fun considerBestHash(
        hashDisplay: String,
        difficulty: Double,
        nonce: Long,
        candidateHeight: Long,
        extraNonce: Long
    ): Boolean {
        require(hashDisplay.length == 64 && hashDisplay.all { it in "0123456789abcdef" }) {
            "best SHA256d hash must be 64 lowercase hexadecimal characters"
        }
        require(difficulty.isFinite() && difficulty > 0.0) { "best-hash difficulty must be finite and positive" }
        require(nonce in 0L..0xffff_ffffL) { "best-hash nonce must be uint32" }
        require(candidateHeight > 0L && extraNonce >= 0L) { "best-hash candidate identity is invalid" }
        if (bestHashDisplay.isNotEmpty() && hashDisplay >= bestHashDisplay) return false
        bestHashDisplay = hashDisplay
        bestHashDiff = difficulty
        bestHashNonce = nonce
        bestHashCandidateHeight = candidateHeight
        bestHashExtraNonce = extraNonce
        return true
    }

    @Synchronized internal fun applyPayoutRecord(record: MinedPayoutRecord) {
        payoutStatus = record.status
        payoutTxid = record.transactionId
        payoutBlockHash = record.blockHash
        payoutExplorerBlockHash = record.verifiedBlockHash
        payoutBlockHeight = record.blockHeight
        payoutAmountSats = record.amountSats
        payoutAddressMasked = record.payoutAddressMasked
        payoutConfirmations = record.confirmations
        payoutSourceAgreement = record.sourceAgreement
        payoutLastCheckedAtMillis = record.lastCheckedAtMillis
        payoutDetail = record.detail
    }

    @Synchronized fun stop(message: String = "Stopped") {
        running = false
        status = message
        if (sessionLifecycle != "ERROR" && sessionStartedAtMillis > 0L) {
            sessionLifecycle = "STOPPED"
        }
        if (sessionStartedAtMillis > 0L && sessionStoppedAtMillis == 0L) {
            sessionStoppedAtMillis = System.currentTimeMillis()
        }
        activeWorkers = 0
        allowedWorkers = 0
        hashrate = 0.0
        // Keep the last candidate's hash/lane counters for post-stop diagnostics.
        pauseReason = ""
    }
}
