package com.lottery.miner

import org.json.JSONObject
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
        val activeChainAccepted: Boolean = false
    )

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

    private val stopRequested = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val currentScanner = AtomicReference<HundredLaneSha256dScanner?>(null)
    private val currentThread = AtomicReference<Thread?>(null)
    private val safetyPauseReason = AtomicReference<String?>(null)
    private val sessionHashes = java.util.concurrent.atomic.AtomicLong(0L)
    private val lastProgress = AtomicReference<HundredLaneSha256dScanner.Progress?>(null)
    @Volatile private var lastSnapshot = Snapshot(State.STOPPED, "Not started")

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

            while (!stopRequested.get()) {
                publish(Snapshot(State.FETCHING_TEMPLATE, "Requesting a real Mainnet block template"))
                val templateJson = rpc.getBlockTemplate()
                val template = BitcoinCoreBlockTemplate.fromJson(templateJson)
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
                val scanner = HundredLaneSha256dScanner(
                    workerCount = workerCount,
                    laneCount = laneCount
                )
                currentScanner.set(scanner)
                val sessionBaseHashes = sessionHashes.get()
                publish(Snapshot(
                    State.MINING,
                    "Scanning Core template using real native SHA256d",
                    height = template.height,
                    parentHash = template.previousBlockHashDisplay,
                    logicalLanes = laneCount
                ))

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
                            candidateHash = progress.bestHashDisplay.orEmpty()
                        ))
                    }
                } finally {
                    currentScanner.compareAndSet(scanner, null)
                }

                sessionHashes.set(lastSnapshot.hashes)
                if (stopRequested.get()) break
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
                    latest.height != template.height ||
                    !latest.previousBlockHashDisplay.equals(template.previousBlockHashDisplay, true) ||
                    latest.bits != template.bits || latest.version != template.version
                ) {
                    publish(Snapshot(
                        State.FETCHING_TEMPLATE,
                        "Candidate discarded: Mainnet tip or target changed before submission; fetching fresh work",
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
