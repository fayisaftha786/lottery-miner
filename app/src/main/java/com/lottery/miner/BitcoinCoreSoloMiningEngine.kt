package com.lottery.miner

import org.json.JSONObject
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Optional solo-mining engine using a user's own synchronized Bitcoin Core node.
 *
 * No pool or remote hashrate is involved. The Core node supplies the exact
 * transaction template and validates submitted full blocks. The phone scans
 * the same immutable work package through the existing native SHA256d engine.
 *
 * This engine deliberately does not replace the existing phone-only P2P mode;
 * it is a separate, opt-in mode that requires the user's own Mainnet Core RPC.
 */
class BitcoinCoreSoloMiningEngine(
    private val rpc: BitcoinCoreRpcClient,
    private val payoutAddress: String,
    private val workerCount: Int,
    private val laneCount: Int = NonceLanes.DEFAULT_LANES,
    private val random: SecureRandom = SecureRandom(),
    private val onUpdate: (Snapshot) -> Unit = {},
    private val safetyCheck: () -> String? = { null }
) {
    data class Snapshot(
        val state: State,
        val message: String,
        val height: Long? = null,
        val parentHash: String = "",
        val hashes: Long = 0L,
        val hashesPerSecond: Double = 0.0,
        val activeWorkers: Int = 0,
        val logicalLanes: Int = 0,
        val nonceSpaceCompleted: Boolean = false,
        val candidateHash: String = "",
        val transactionId: String = "",
        val amountSats: Long = 0L,
        val payoutScriptHex: String = "",
        val submitResult: String = "",
        val activeChainAccepted: Boolean = false,
        /** Template transactions excluding the coinbase; fees/weight are node-reported. */
        val templateTransactions: Int = 0,
        val templateFeesSats: Long = 0L,
        val templateSubsidySats: Long = 0L,
        val templateTransactionWeight: Long = 0L,
        /** Result of Bitcoin Core's BIP22 proposal check of the assembled block (PoW excluded). */
        val proposalStatus: String = ""
    )

    private enum class ProposalOutcome { VALID, UNAVAILABLE, STALE, REJECTED }
    private data class ProposalCheck(val outcome: ProposalOutcome, val text: String)

    enum class State {
        STOPPED,
        PAUSED,
        PAUSED_THERMAL,
        CHECKING_NODE,
        FETCHING_TEMPLATE,
        MINING,
        VERIFYING_CANDIDATE,
        SUBMITTING_BLOCK,
        WAITING_FOR_CHAIN,
        EXHAUSTED,
        ERROR
    }

    private companion object {
        const val MAX_CONSECUTIVE_PROPOSAL_RETRIES = 5
    }

    private val stopRequested = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val currentScanner = AtomicReference<HundredLaneSha256dScanner?>(null)
    private val currentThread = AtomicReference<Thread?>(null)
    private val safetyPauseReason = AtomicReference<String?>(null)
    private val sessionHashes = java.util.concurrent.atomic.AtomicLong(0L)
    private val lastProgress = AtomicReference<HundredLaneSha256dScanner.Progress?>(null)
    @Volatile private var lastSnapshot = Snapshot(State.STOPPED, "Not started")

    private class TemplateWatchHandle(
        val updatedTemplate: AtomicReference<BitcoinCoreBlockTemplate?>,
        val failure: AtomicReference<String?>,
        private val stopped: AtomicBoolean,
        private val activeRequest: AtomicReference<BitcoinCoreRpcClient.LongPollRequest?>,
        private val thread: Thread
    ) {
        fun stopAndJoin() {
            stopped.set(true)
            activeRequest.getAndSet(null)?.cancel()
            thread.interrupt()
            if (thread !== Thread.currentThread()) {
                try { thread.join(2_000L) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }

    init {
        require(workerCount in 1..8) { "worker count must be 1..8 physical phone CPU workers" }
        require(laneCount in 1..NonceLanes.MAX_LANES) { "logical nonce lane count is outside the supported range" }
        require(Util.isValidBitcoinPayoutAddress(payoutAddress)) { "a valid Bitcoin Mainnet payout address is required" }
    }

    fun snapshot(): Snapshot = lastSnapshot

    fun isRunning(): Boolean = running.get()

    /** Starts one background controller thread. Call stop() to cancel it. */
    @Synchronized
    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return false
        stopRequested.set(false)
        safetyPauseReason.set(null)
        lastProgress.set(null)
        val thread = Thread({ runLoop() }, "bitcoin-core-solo-miner").apply {
            isDaemon = false
            priority = Thread.NORM_PRIORITY - 1
        }
        currentThread.set(thread)
        thread.start()
        return true
    }

    /** Cancels the active native scan at its next batch boundary and stops the controller. */
    fun stop() {
        stopRequested.set(true)
        currentScanner.get()?.cancel()
        currentThread.get()?.interrupt()
        if (!running.get() && lastSnapshot.state !in setOf(State.STOPPED, State.PAUSED, State.ERROR)) {
            publish(Snapshot(State.STOPPED, "Stopped"))
        }
    }

    private fun runLoop() {
        try {
            publish(Snapshot(State.CHECKING_NODE, "Checking Bitcoin Core Mainnet sync state"))
            verifyMainnetNode()
            var pendingTemplate: BitcoinCoreBlockTemplate? = null
            var consecutiveProposalRetries = 0

            while (!stopRequested.get()) {
                publish(Snapshot(State.FETCHING_TEMPLATE, "Requesting a real Mainnet block template"))
                val template = pendingTemplate.also { pendingTemplate = null }
                    ?: BitcoinCoreBlockTemplate.fromJson(rpc.getBlockTemplate())
                val freshNode = blockchainInfo()
                verifyMainnetSync(freshNode)
                require(freshNode.optLong("blocks", -1L) == template.height - 1L &&
                    freshNode.optString("bestblockhash", "").equals(template.previousBlockHashDisplay, true)
                ) {
                    "Bitcoin Core chain tip changed or template parent is not the active tip; refuse stale work"
                }

                val extraNonce = ByteArray(16).also(random::nextBytes)
                val candidate = template.buildCandidate(
                    payoutAddress = payoutAddress,
                    extraNonce = extraNonce,
                    tag = "LotteryMiner/v3"
                )
                // Ask the user's own Core node to validate the complete assembled block (everything
                // except proof of work) before any hashing is spent on it. Advisory when the node
                // cannot answer; a definite rejection or stale-parent reply never starts a scan.
                val proposal = checkBlockProposal(candidate)
                val templateFeesSats = template.totalFeesSats
                val templateTransactions = template.transactionCount
                val templateSubsidySats = template.subsidySats
                val templateTransactionWeight = template.totalTransactionWeight
                if (proposal.outcome == ProposalOutcome.REJECTED || proposal.outcome == ProposalOutcome.STALE) {
                    consecutiveProposalRetries++
                    if (consecutiveProposalRetries >= MAX_CONSECUTIVE_PROPOSAL_RETRIES) {
                        throw IllegalStateException(
                            proposal.text + " (" + consecutiveProposalRetries +
                                " consecutive times; mining stopped before spending hashes on this template)"
                        )
                    }
                    publish(Snapshot(
                        State.FETCHING_TEMPLATE,
                        proposal.text + "; fetching a fresh template",
                        height = template.height,
                        parentHash = template.previousBlockHashDisplay,
                        hashes = sessionHashes.get(),
                        proposalStatus = proposal.text
                    ))
                    Thread.sleep(if (proposal.outcome == ProposalOutcome.STALE) 500L else 2_000L)
                    continue
                }
                consecutiveProposalRetries = 0
                if (stopRequested.get()) break

                val scanner = HundredLaneSha256dScanner(
                    workerCount = workerCount,
                    laneCount = laneCount
                )
                currentScanner.set(scanner)
                lastProgress.set(null) // never reuse a previous candidate's accounting
                val sessionBaseHashes = sessionHashes.get()
                publish(Snapshot(
                    State.MINING,
                    if (template.longPollId.isNullOrBlank()) {
                        "Scanning Core template using real native SHA256d; node long-poll unavailable, final freshness check enabled"
                    } else {
                        "Scanning Core template using real native SHA256d; watching for block/mempool template updates"
                    },
                    height = template.height,
                    parentHash = template.previousBlockHashDisplay,
                    hashes = sessionBaseHashes,
                    logicalLanes = laneCount,
                    templateTransactions = templateTransactions,
                    templateFeesSats = templateFeesSats,
                    templateSubsidySats = templateSubsidySats,
                    templateTransactionWeight = templateTransactionWeight,
                    proposalStatus = proposal.text
                ))
                val templateWatch = startTemplateWatch(template, scanner)

                val found = try {
                    scanner.scan(candidate) { progress ->
                        lastProgress.set(progress)
                        if (safetyPauseReason.get() == null) {
                            val pauseReason = try { safetyCheck() } catch (failure: Exception) {
                                failure.message ?: "Safety monitor failed; mining paused"
                            }
                            if (!pauseReason.isNullOrBlank()) {
                                safetyPauseReason.compareAndSet(null, pauseReason)
                                scanner.cancel()
                            }
                        }
                        publish(Snapshot(
                            state = State.MINING,
                            message = if (progress.nonceSpaceCompleted) {
                                "Complete uint32 nonce domain exhausted for this coinbase"
                            } else {
                                "Scanning exact Core block template"
                            },
                            height = template.height,
                            parentHash = template.previousBlockHashDisplay,
                            hashes = sessionBaseHashes + progress.totalHashes,
                            hashesPerSecond = progress.hashesPerSecond,
                            activeWorkers = progress.activeExecutionWorkers,
                            logicalLanes = laneCount,
                            nonceSpaceCompleted = progress.nonceSpaceCompleted,
                            candidateHash = progress.bestHashDisplay.orEmpty(),
                            templateTransactions = templateTransactions,
                            templateFeesSats = templateFeesSats,
                            templateSubsidySats = templateSubsidySats,
                            templateTransactionWeight = templateTransactionWeight,
                            proposalStatus = proposal.text
                        ))
                    }
                } finally {
                    templateWatch?.stopAndJoin()
                    currentScanner.compareAndSet(scanner, null)
                }

                // Session total = hashes before this candidate + this candidate's scanner counter.
                // (Not lastSnapshot.hashes: a snapshot published before the first progress
                // callback would reset the session counter to zero.)
                sessionHashes.set(lastProgress.get()?.let { sessionBaseHashes + it.totalHashes } ?: sessionBaseHashes)
                if (stopRequested.get()) break
                val updatedTemplate = templateWatch?.updatedTemplate?.get()
                if (updatedTemplate != null) {
                    pendingTemplate = updatedTemplate
                    publish(Snapshot(
                        State.FETCHING_TEMPLATE,
                        "Bitcoin Core long-poll reported changed block/mempool work; unfinished scan discarded and refreshed template selected",
                        height = updatedTemplate.height,
                        parentHash = updatedTemplate.previousBlockHashDisplay,
                        hashes = sessionHashes.get()
                    ))
                    continue
                }
                val pauseReason = safetyPauseReason.get()
                if (!pauseReason.isNullOrBlank()) {
                    publish(Snapshot(State.PAUSED_THERMAL, "Mining paused by device safety policy: $pauseReason"))
                    break
                }
                if (found == null) {
                    val completed = scannerCompletionSnapshot()
                    if (completed?.nonceSpaceCompleted != true) {
                        throw IllegalStateException(
                            "Scanner ended without a block and without proving complete nonce-space coverage"
                        )
                    }
                    publish((completed).copy(
                        state = State.EXHAUSTED,
                        message = "This complete nonce domain had no valid block; rotating coinbase ExtraNonce"
                    ))
                    continue
                }

                publish(Snapshot(
                    State.VERIFYING_CANDIDATE,
                    "Rechecking Mainnet template freshness before submitting candidate",
                    height = template.height,
                    parentHash = template.previousBlockHashDisplay,
                    hashes = sessionHashes.get(),
                    hashesPerSecond = found.hashesPerSecond,
                    candidateHash = BitcoinHeader.parseAndCheck(found.blockBytes.copyOfRange(0, 80)).hashDisplay
                ))

                val latest = BitcoinCoreBlockTemplate.fromJson(rpc.getBlockTemplate())
                val currentTip = blockchainInfo()
                verifyMainnetSync(currentTip)
                if (currentTip.optLong("blocks", -1L) != template.height - 1L ||
                    !currentTip.optString("bestblockhash", "").equals(template.previousBlockHashDisplay, true) ||
                    !template.sameMiningWorkAs(latest)
                ) {
                    publish(Snapshot(
                        State.FETCHING_TEMPLATE,
                        "Candidate discarded: Mainnet tip or complete block/mempool template changed before submission; fetching fresh work",
                        height = latest.height,
                        parentHash = latest.previousBlockHashDisplay
                    ))
                    continue
                }

                val blockHash = BitcoinHeader.parseAndCheck(found.blockBytes.copyOfRange(0, 80)).hashDisplay
                publish(Snapshot(
                    State.SUBMITTING_BLOCK,
                    "Submitting exact serialized candidate block to the user's Bitcoin Core node",
                    height = template.height,
                    parentHash = template.previousBlockHashDisplay,
                    hashes = sessionHashes.get(),
                    hashesPerSecond = found.hashesPerSecond,
                    candidateHash = blockHash,
                    transactionId = candidate.coinbaseTxidDisplay,
                    amountSats = candidate.coinbaseValueSats,
                    payoutScriptHex = candidate.payoutScriptHex
                ))

                val response = rpc.submitBlock(found.blockBytes)
                publish(Snapshot(
                    State.WAITING_FOR_CHAIN,
                    if (response == null) "Bitcoin Core returned no submitblock rejection; checking active chain" else
                        "Bitcoin Core submitblock response: $response; independently checking active chain",
                    height = template.height,
                    parentHash = template.previousBlockHashDisplay,
                    hashes = sessionHashes.get(),
                    hashesPerSecond = found.hashesPerSecond,
                    candidateHash = blockHash,
                    transactionId = candidate.coinbaseTxidDisplay,
                    amountSats = candidate.coinbaseValueSats,
                    payoutScriptHex = candidate.payoutScriptHex,
                    submitResult = response ?: "null (no RPC rejection)"
                ))

                val accepted = waitForActiveChain(template.height, blockHash)
                if (stopRequested.get()) break
                if (accepted) {
                    running.set(false)
                    publish(Snapshot(
                        State.STOPPED,
                        "Bitcoin Core confirms this exact block is in its active Mainnet chain. Coinbase remains immature until 100 confirmations.",
                        height = template.height,
                        parentHash = template.previousBlockHashDisplay,
                        hashes = sessionHashes.get(),
                        hashesPerSecond = found.hashesPerSecond,
                        candidateHash = blockHash,
                        transactionId = candidate.coinbaseTxidDisplay,
                        amountSats = candidate.coinbaseValueSats,
                        payoutScriptHex = candidate.payoutScriptHex,
                        submitResult = response ?: "null (no RPC rejection)",
                        activeChainAccepted = true
                    ))
                    break
                } else {
                    running.set(false)
                    publish(Snapshot(
                        State.ERROR,
                        "The block was not independently observed at the expected active-chain height. No payout or acceptance is claimed.",
                        height = template.height,
                        parentHash = template.previousBlockHashDisplay,
                        hashes = sessionHashes.get(),
                        hashesPerSecond = found.hashesPerSecond,
                        candidateHash = blockHash,
                        transactionId = candidate.coinbaseTxidDisplay,
                        amountSats = candidate.coinbaseValueSats,
                        payoutScriptHex = candidate.payoutScriptHex,
                        submitResult = response ?: "null (no RPC rejection)",
                        activeChainAccepted = false
                    ))
                    break
                }
            }
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            publish(Snapshot(State.STOPPED, "Mining stopped"))
        } catch (failure: Exception) {
            if (stopRequested.get()) {
                publish(Snapshot(State.STOPPED, "Mining stopped"))
            } else {
                publish(Snapshot(State.ERROR, failure.message ?: failure.javaClass.simpleName))
            }
        } finally {
            currentScanner.getAndSet(null)?.cancel()
            currentThread.set(null)
            running.set(false)
            if (stopRequested.get() && lastSnapshot.state != State.ERROR &&
                !(lastSnapshot.state == State.STOPPED && lastSnapshot.activeChainAccepted)
            ) {
                publish(Snapshot(State.STOPPED, "Mining stopped"))
            }
        }
    }

    /**
     * Watches Bitcoin Core's BIP22 long-poll while native hashing is active.
     * A changed parent, version, coinbase reward, witness commitment,
     * or transaction set cancels unfinished work immediately. A long-poll transport
     * failure only disables the watcher for this candidate; the mandatory final
     * active-tip and full-template comparison still prevents stale submission.
     */
    private fun startTemplateWatch(
        template: BitcoinCoreBlockTemplate,
        scanner: HundredLaneSha256dScanner
    ): TemplateWatchHandle? {
        val initialLongPollId = template.longPollId?.takeIf { it.isNotBlank() } ?: return null
        val stopped = AtomicBoolean(false)
        val updatedTemplate = AtomicReference<BitcoinCoreBlockTemplate?>(null)
        val failureMessage = AtomicReference<String?>(null)
        val activeRequest = AtomicReference<BitcoinCoreRpcClient.LongPollRequest?>(null)
        val thread = Thread({
            var currentLongPollId = initialLongPollId
            while (!stopped.get() && !stopRequested.get()) {
                val request = try {
                    rpc.newLongPollRequest(currentLongPollId)
                } catch (failure: Exception) {
                    if (!stopped.get() && !stopRequested.get()) {
                        failureMessage.compareAndSet(null, failure.message ?: failure.javaClass.simpleName)
                    }
                    break
                }
                activeRequest.set(request)
                try {
                    val response = request.execute()
                    if (stopped.get() || stopRequested.get()) break
                    val refreshed = BitcoinCoreBlockTemplate.fromJson(response)
                    if (!template.sameMiningWorkAs(refreshed)) {
                        updatedTemplate.set(refreshed)
                        scanner.cancel()
                        break
                    }
                    currentLongPollId = refreshed.longPollId ?: break
                } catch (_: SocketTimeoutException) {
                    // The long-poll read is deliberately bounded. Reissue the same ID
                    // after timeout; a Core template update remains observable by its ID.
                } catch (interrupted: InterruptedException) {
                    if (!stopped.get() && !stopRequested.get()) {
                        failureMessage.compareAndSet(null, interrupted.message ?: "long-poll interrupted")
                    }
                    break
                } catch (failure: Exception) {
                    if (!stopped.get() && !stopRequested.get()) {
                        failureMessage.compareAndSet(null, failure.message ?: failure.javaClass.simpleName)
                    }
                    break
                } finally {
                    activeRequest.compareAndSet(request, null)
                }
            }
        }, "bitcoin-core-template-longpoll").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
        thread.start()
        return TemplateWatchHandle(updatedTemplate, failureMessage, stopped, activeRequest, thread)
    }

    /**
     * BIP22 proposal check. null reply = Core would accept the block once PoW is valid.
     * A transport/RPC failure (for example a node without proposal support) is reported as
     * UNAVAILABLE and does not block mining; local template validation still applies.
     */
    private fun checkBlockProposal(candidate: BitcoinCoreBlockTemplate.Candidate): ProposalCheck {
        val blockBytes = candidate.serializeProposalBlock()
        val reason = try {
            rpc.proposeBlock(blockBytes)
        } catch (interrupted: InterruptedException) {
            throw interrupted
        } catch (failure: Exception) {
            return ProposalCheck(
                ProposalOutcome.UNAVAILABLE,
                "Core proposal check unavailable (" + (failure.message ?: failure.javaClass.simpleName) +
                    "); continuing with local template validation"
            )
        }
        return when {
            reason == null -> ProposalCheck(
                ProposalOutcome.VALID,
                "Bitcoin Core validated the full block template (proof of work excluded)"
            )
            reason.startsWith("inconclusive", ignoreCase = true) -> ProposalCheck(
                ProposalOutcome.STALE,
                "Bitcoin Core reported '$reason' for the proposal"
            )
            else -> ProposalCheck(
                ProposalOutcome.REJECTED,
                "Bitcoin Core rejected the candidate block proposal: $reason"
            )
        }
    }

    private fun scannerCompletionSnapshot(): Snapshot? {
        val p = lastProgress.get() ?: return null
        return Snapshot(
            state = State.EXHAUSTED,
            message = "Final scanner accounting snapshot",
            hashes = sessionHashes.get(),
            hashesPerSecond = p.hashesPerSecond,
            activeWorkers = p.activeExecutionWorkers,
            logicalLanes = p.laneHashes.size,
            nonceSpaceCompleted = p.nonceSpaceCompleted,
            candidateHash = p.bestHashDisplay.orEmpty()
        )
    }

    private fun verifyMainnetNode() {
        val info = blockchainInfo()
        verifyMainnetSync(info)
    }

    private fun blockchainInfo(): JSONObject =
        rpc.call("getblockchaininfo") as? JSONObject
            ?: throw IllegalStateException("Bitcoin Core getblockchaininfo returned invalid data")

    private fun verifyMainnetSync(info: JSONObject) {
        val chain = info.optString("chain", "")
        require(chain == "main") { "Bitcoin Core must be connected to the Bitcoin Mainnet, not '$chain'" }
        require(!info.optBoolean("initialblockdownload", true)) {
            "Bitcoin Core is still in initial block download; mining is paused"
        }
        val blocks = info.optLong("blocks", -1L)
        require(blocks > 0L) {
            "Bitcoin Core has no synchronized Mainnet block tip"
        }
    }

    private fun waitForActiveChain(height: Long, expectedHash: String): Boolean {
        repeat(40) {
            if (stopRequested.get()) return false
            try {
                if (rpc.isInActiveChain(height, expectedHash)) return true
            } catch (_: Exception) {
                // Core may be indexing the just-submitted block; retry within a bounded window.
            }
            try {
                Thread.sleep(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }

    @Synchronized
    private fun publish(snapshot: Snapshot) {
        lastSnapshot = snapshot
        try {
            onUpdate(snapshot)
        } catch (_: Exception) {
            // Observability callbacks must not kill or corrupt the mining controller.
        }
    }
}
