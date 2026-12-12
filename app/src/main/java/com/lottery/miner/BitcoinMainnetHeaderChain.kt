package com.lottery.miner

import java.math.BigInteger

/** Signals an unsolicited header branch that does not contain the selected active tip. */
class CompetingHeaderBranchException(message: String) : IllegalArgumentException(message)

/**
 * Sequential Bitcoin Mainnet header-chain validator from the hard-coded genesis
 * checkpoint. It retains only the current tip, last 11 timestamps, interval
 * start time and cumulative chainwork; it does not retain a reorg-capable DAG.
 *
 * IMPORTANT: this validates headers, not historical block bodies or transactions.
 * It is an SPV/header-chain view, not a fully validating Bitcoin node.
 */
class BitcoinMainnetHeaderChain private constructor(
    private var height: Long,
    private var tip: BitcoinHeader.Parsed,
    private var cumulativeWork: BigInteger,
    private val recentTimestamps: MutableList<Long>,
    private var difficultyPeriodStartTime: Long,
    private val genesisHashInternal: ByteArray
) {
    data class Tip(
        val height: Long,
        val hashDisplay: String,
        val hashInternal: ByteArray,
        val timestamp: Long,
        val bits: Long,
        val medianTimePast: Long,
        val cumulativeChainWork: BigInteger
    )

    companion object {
        private const val GENESIS_HEADER_HEX =
            "01000000" +
            "0000000000000000000000000000000000000000000000000000000000000000" +
            "3ba3edfd7a7b12b27ac72c3e67768f617fc81bc3888a51323a9fb8aa4b1e5e4a" +
            "29ab5f49ffff001d1dac2b7c"

        fun fromGenesis(): BitcoinMainnetHeaderChain {
            val raw = GENESIS_HEADER_HEX.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val genesis = BitcoinHeader.parseAndCheck(raw)
            check(genesis.hashDisplay ==
                "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f") {
                "compiled Mainnet genesis header does not match the known genesis hash"
            }
            return BitcoinMainnetHeaderChain(
                height = 0L,
                tip = genesis,
                cumulativeWork = genesis.chainWork,
                recentTimestamps = mutableListOf(genesis.timestamp),
                difficultyPeriodStartTime = genesis.timestamp,
                genesisHashInternal = genesis.hashInternal.copyOf()
            )
        }
    }

    /** Copy the validated linear chain state so another peer can prove it extends this tip. */
    @Synchronized
    fun forkCopy(): BitcoinMainnetHeaderChain {
        val copiedTip = BitcoinHeader.parseAndCheck(tip.raw.copyOf())
        return BitcoinMainnetHeaderChain(
            height = height,
            tip = copiedTip,
            cumulativeWork = cumulativeWork,
            recentTimestamps = recentTimestamps.toMutableList(),
            difficultyPeriodStartTime = difficultyPeriodStartTime,
            genesisHashInternal = genesisHashInternal.copyOf()
        )
    }

    /**
     * A proof locator starts at the selected tip's parent. A peer on the selected
     * ancestry must return the selected tip header itself, followed by any newer
     * headers. An empty response is therefore not accepted as proof of agreement.
     */
    @Synchronized
    fun selectedTipProofLocator(): List<ByteArray> = listOf(
        if (height == 0L) tip.hashInternal.copyOf() else tip.previousHash.copyOf()
    )

    /**
     * Locator includes the current tip and genesis fallback. If a peer does not
     * know the selected tip (for example, it is on a competing fork), Bitcoin Core
     * can return headers from genesis; appendHeaders then rejects the non-linking
     * branch instead of mistaking an empty reply for successful agreement.
     */
    @Synchronized
    fun locatorHashes(): List<ByteArray> {
        val currentTipHash = tip.hashInternal.copyOf()
        return if (currentTipHash.contentEquals(genesisHashInternal)) {
            listOf(currentTipHash)
        } else {
            listOf(currentTipHash, genesisHashInternal.copyOf())
        }
    }

    /**
     * Removes headers already applied to this exact linear tip before validating a
     * peer's announcement. This handles the normal race where two peers announce
     * the same new block, or a peer repeats an overlapping announcement batch.
     *
     * It does not accept a fork: if the current tip is neither present in the batch
     * nor the parent of its first header, the caller must treat it as a reorg candidate.
     */
    @Synchronized
    fun trimHeadersThroughCurrentTip(headers: List<ByteArray>): List<ByteArray> {
        require(headers.all { it.size == 80 }) { "announced headers must be exactly 80 bytes" }
        if (headers.isEmpty()) return emptyList()

        val currentTip = tip
        val lastKnownIndex = headers.indexOfLast { it.contentEquals(currentTip.raw) }
        if (lastKnownIndex >= 0) return headers.drop(lastKnownIndex + 1)

        val firstPreviousHash = headers.first().copyOfRange(4, 36)
        if (!firstPreviousHash.contentEquals(currentTip.hashInternal)) {
            throw CompetingHeaderBranchException(
                "peer announced a competing or stale header branch; current tip is not in its ancestry batch"
            )
        }
        return headers
    }

    @Synchronized
    fun tip(): Tip {
        val mtp = BitcoinMainnetHeaderRules.medianTimePast(recentTimestamps)
        return Tip(
            height, tip.hashDisplay, tip.hashInternal.copyOf(), tip.timestamp,
            tip.bits, mtp, cumulativeWork
        )
    }

    /**
     * Estimate the next 2,016-block retarget from validated headers in this chain.
     * This is a trend estimate only. The next block keeps the current target until
     * the retarget boundary is reached and the new nBits has passed consensus checks.
     */
    @Synchronized
    internal fun difficultyWindowForecast(): MiningAiDifficultyForecast {
        val blocksIntoPeriod = (height % BitcoinMainnetHeaderRules.DIFFICULTY_INTERVAL).toInt()
        val blocksUntilAdjustment =
            (BitcoinMainnetHeaderRules.DIFFICULTY_INTERVAL - blocksIntoPeriod).toInt()
        val elapsedSeconds = (tip.timestamp - difficultyPeriodStartTime).coerceAtLeast(0L)
        val currentTarget = BitcoinHeader.compactToTarget(tip.bits)
        val difficultyOneTarget = BitcoinHeader.compactToTarget(0x1d00ffffL)
        val currentDifficulty = difficultyOneTarget.toDouble() / currentTarget.toDouble()
        val projectedPeriodSeconds = if (blocksIntoPeriod > 0 && elapsedSeconds > 0L) {
            elapsedSeconds.toDouble() *
                BitcoinMainnetHeaderRules.DIFFICULTY_INTERVAL.toDouble() /
                blocksIntoPeriod.toDouble()
        } else {
            null
        }
        val projectedNextDifficulty = projectedPeriodSeconds
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?.let { currentDifficulty * (BitcoinMainnetHeaderRules.TARGET_TIMESPAN_SECONDS / it)
                .coerceIn(0.25, 4.0) }
        val projectedChangePercent = projectedNextDifficulty?.let {
            (it / currentDifficulty - 1.0) * 100.0
        }
        return MiningAiDifficultyForecast(
            currentDifficulty = currentDifficulty,
            blocksIntoPeriod = blocksIntoPeriod,
            blocksUntilAdjustment = blocksUntilAdjustment,
            elapsedSeconds = elapsedSeconds,
            projectedPeriodSeconds = projectedPeriodSeconds,
            projectedNextDifficulty = projectedNextDifficulty,
            projectedChangePercent = projectedChangePercent
        )
    }

    /**
     * Validate an unsolicited peer announcement without mutating or persisting the
     * selected chain. A direct extension is only a reason to pause mining when every
     * announced header passes proof-of-work, expected difficulty, timestamp and
     * contextual linkage checks. Competing branches still raise
     * CompetingHeaderBranchException so callers can invoke independent reorg recovery.
     */
    @Synchronized
    fun validateHeaderAnnouncement(headers: List<ByteArray>, nowSeconds: Long): Tip {
        val extension = trimHeadersThroughCurrentTip(headers)
        if (extension.isEmpty()) return tip()
        return forkCopy().appendHeaders(extension, nowSeconds)
    }

    /** Adds one peer headers batch after full contextual header validation. */
    @Synchronized
    fun appendHeaders(
        headers: List<ByteArray>,
        nowSeconds: Long,
        beforeCommit: (List<ByteArray>) -> Unit = {}
    ): Tip {
        require(headers.size <= BitcoinP2pSync.MAX_HEADERS_PER_MESSAGE) {
            "peer sent more than 2,000 headers in one batch"
        }
        require(nowSeconds >= 0L)
        // Validate against temporary state first so an invalid header midway
        // through a peer batch cannot leave a partially advanced active tip.
        var stagedHeight = height
        var stagedTip = tip
        var stagedWork = cumulativeWork
        var stagedTimes = recentTimestamps.toMutableList()
        var stagedPeriodStart = difficultyPeriodStartTime

        headers.forEach { raw ->
            val nextHeight = stagedHeight + 1L
            val firstIntervalTimestamp = if (
                nextHeight % BitcoinMainnetHeaderRules.DIFFICULTY_INTERVAL == 0L
            ) stagedPeriodStart else null

            val checked = BitcoinMainnetHeaderRules.validateNextHeader(
                rawHeader = raw,
                nextHeight = nextHeight,
                previousHeader = stagedTip,
                previousTimestamps = stagedTimes.toList(),
                nowSeconds = nowSeconds,
                firstIntervalTimestamp = firstIntervalTimestamp
            )

            stagedHeight = nextHeight
            stagedTip = checked
            stagedWork = stagedWork.add(checked.chainWork)
            stagedTimes.add(checked.timestamp)
            if (stagedTimes.size > 11) stagedTimes.removeAt(0)
            if (stagedHeight % BitcoinMainnetHeaderRules.DIFFICULTY_INTERVAL == 0L) {
                stagedPeriodStart = checked.timestamp
            }
        }

        // Persist only after the entire batch has passed consensus checks, but before
        // publishing the new in-memory tip. A failed disk write cannot advance the chain.
        beforeCommit(headers.map { it.copyOf() })

        height = stagedHeight
        tip = stagedTip
        cumulativeWork = stagedWork
        recentTimestamps.clear()
        recentTimestamps.addAll(stagedTimes)
        difficultyPeriodStartTime = stagedPeriodStart
        return tip()
    }

    @Synchronized
    fun buildCoinbaseCandidate(
        payoutAddress: String,
        extraNonce: ByteArray,
        nowSeconds: Long,
        tag: String = "LotteryMiner/P2P"
    ): BitcoinCoinbaseTemplate.Candidate {
        require(height > 0L) { "header sync has not advanced beyond Mainnet genesis" }
        val nextHeight = height + 1L
        val history = recentTimestamps.toList()
        val mtp = BitcoinMainnetHeaderRules.medianTimePast(history)
        val timestamp = maxOf(nowSeconds, mtp + 1L)
        BitcoinMainnetHeaderRules.checkTimestamp(timestamp, history, nowSeconds)
        val nextBits = BitcoinMainnetHeaderRules.expectedBits(
            nextHeight = nextHeight,
            previousBits = tip.bits,
            previousTimestamp = tip.timestamp,
            firstIntervalTimestamp = if (
                nextHeight % BitcoinMainnetHeaderRules.DIFFICULTY_INTERVAL == 0L
            ) difficultyPeriodStartTime else null
        )
        // 0x20000000 is the current versionbits top-pattern; buried height floors are met.
        return BitcoinCoinbaseTemplate.build(
            height = nextHeight,
            previousHashInternal = tip.hashInternal.copyOf(),
            version = 0x20000000L,
            timestamp = timestamp,
            bits = nextBits,
            payoutAddress = payoutAddress,
            extraNonce = extraNonce,
            tag = tag
        )
    }
}

/**
 * Sequentially requests getheaders from a peer until it returns an empty headers
 * response. A non-linking fork is rejected; callers must discard this state and
 * resynchronize from genesis to recover. No fork DAG/reorg switch is implemented.
 */
object BitcoinP2pHeaderSynchronizer {
    const val MAX_SYNC_HEADERS = 1_500_000
    const val HEADER_RESPONSE_TIMEOUT_MS = 120_000

    /**
     * Ask for headers after the selected tip's parent. A peer on the same ancestry
     * must echo the selected tip; an empty reply cannot establish quorum.
     */
    fun selectedTipProofLocator(chain: BitcoinMainnetHeaderChain): List<ByteArray> =
        chain.selectedTipProofLocator()

    /** Every sync locator must be the exact selected-tip parent proof checkpoint. */
    internal fun requireSelectedTipProofLocator(
        chain: BitcoinMainnetHeaderChain,
        locator: List<ByteArray>
    ) {
        val expected = chain.selectedTipProofLocator().single()
        require(locator.size == 1 && locator.single().contentEquals(expected)) {
            "header locator must contain exactly the selected tip's parent proof hash"
        }
    }

    /** Reject empty replies: they do not prove the peer knows the selected tip. */
    internal fun requireSelectedTipResponse(
        selectedTipHeight: Long,
        receivedHeaders: List<ByteArray>
    ) {
        require(selectedTipHeight >= 0L)
        require(receivedHeaders.isNotEmpty()) {
            if (selectedTipHeight == 0L) {
                "peer returned no headers for the Mainnet genesis locator"
            } else {
                "peer did not prove the selected chain tip: empty headers response to the parent locator"
            }
        }
    }

    /** Bitcoin header sync is complete when a batch contains fewer than 2,000 headers. */
    fun shouldRequestMoreHeaders(receivedHeaderCount: Int): Boolean {
        require(receivedHeaderCount in 0..BitcoinP2pSync.MAX_HEADERS_PER_MESSAGE)
        return receivedHeaderCount == BitcoinP2pSync.MAX_HEADERS_PER_MESSAGE
    }

    /**
     * A short response containing only the selected-tip echo is a valid proof of
     * ancestry with no newer headers. A full-size response must advance the chain;
     * otherwise retrying the same locator can create an infinite no-progress loop.
     */
    internal fun requireHeaderSyncProgress(
        receivedHeaderCount: Int,
        continuationHeaderCount: Int
    ) {
        require(continuationHeaderCount >= 0)
        if (shouldRequestMoreHeaders(receivedHeaderCount)) {
            require(continuationHeaderCount > 0) {
                "peer returned a full header batch without advancing the selected chain"
            }
        }
    }

    fun synchronize(
        peer: BitcoinP2pPeer,
        chain: BitcoinMainnetHeaderChain = BitcoinMainnetHeaderChain.fromGenesis(),
        locatorHashes: (BitcoinMainnetHeaderChain) -> List<ByteArray>,
        onProgress: (BitcoinMainnetHeaderChain.Tip, Long) -> Unit = { _, _ -> },
        onValidatedHeaders: (List<ByteArray>) -> Unit = {}
    ): BitcoinMainnetHeaderChain {
        var totalHeaders = 0L
        while (totalHeaders <= MAX_SYNC_HEADERS) {
            val locator = locatorHashes(chain)
            requireSelectedTipProofLocator(chain, locator)
            peer.requestHeaders(locator)
            var receivedHeaders: List<ByteArray>? = null
            while (receivedHeaders == null) {
                val message = peer.receiveMessage(HEADER_RESPONSE_TIMEOUT_MS)
                when (message.command) {
                    "headers" -> {
                        receivedHeaders = BitcoinP2pSync.parseHeaders(
                            message.payload, verifyProofOfWork = false
                        )
                    }
                    "ping" -> {
                        require(message.payload.size == 8) { "invalid ping payload" }
                        peer.send("pong", message.payload)
                    }
                    "sendheaders", "sendaddrv2", "wtxidrelay" ->
                        require(message.payload.isEmpty()) { "unexpected capability payload" }
                    "reject" -> throw IllegalStateException("peer rejected header synchronization")
                    else -> { /* ignore unrelated, checksum-validated P2P messages */ }
                }
            }

            requireSelectedTipResponse(chain.tip().height, receivedHeaders)

            // A parent locator makes a peer on the selected ancestry echo the
            // already validated tip header. Trim that echo before appending so the
            // chain and durable journal advance only for genuinely new headers.
            val continuationHeaders = chain.trimHeadersThroughCurrentTip(receivedHeaders)
            if (continuationHeaders.isEmpty() && chain.tip().height == 0L) {
                throw IllegalStateException("peer did not advance beyond the Mainnet genesis checkpoint")
            }
            requireHeaderSyncProgress(receivedHeaders.size, continuationHeaders.size)
            totalHeaders += continuationHeaders.size
            require(totalHeaders <= MAX_SYNC_HEADERS) { "header sync exceeded safety limit" }
            val tip = chain.appendHeaders(
                continuationHeaders,
                System.currentTimeMillis() / 1000L,
                onValidatedHeaders
            )
            try { onProgress(tip, totalHeaders) } catch (_: Exception) { }

            // Core's headers-first sync uses a short final batch as the completion
            // signal. Do not issue an unnecessary getheaders round-trip at the tip.
            if (!shouldRequestMoreHeaders(receivedHeaders.size)) return chain
        }
        throw IllegalStateException("header sync exceeded safety limit")
    }
}
