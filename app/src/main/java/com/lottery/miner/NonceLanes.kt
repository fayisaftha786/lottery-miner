package com.lottery.miner

/**
 * Splits the complete uint32 nonce domain into disjoint arithmetic progressions.
 * Lane i checks i, i + laneCount, i + 2*laneCount, ...
 *
 * The 100 lanes are scheduling partitions, not 100 different Bitcoin equations:
 * every candidate is still checked with the one consensus SHA256d proof-of-work rule.
 */
class NonceLanes(val laneCount: Int = DEFAULT_LANES) {
    companion object {
        const val DEFAULT_LANES = 100
        const val MAX_LANES = 100
        const val NONCE_SPACE = 4_294_967_296L
        const val MAX_NONCE = NONCE_SPACE - 1L
    }

    data class Batch(
        val laneId: Int,
        val startNonce: Long,
        val stride: Long,
        val count: Int,
        val firstOrdinal: Long
    ) {
        val lastNonce: Long
            get() = startNonce + (count - 1L) * stride
    }

    init {
        require(laneCount in 1..MAX_LANES) { "lane count must be between 1 and $MAX_LANES" }
    }

    fun nonceCount(laneId: Int): Long {
        require(laneId in 0 until laneCount)
        return ((MAX_NONCE - laneId) / laneCount) + 1L
    }

    fun nonceAt(laneId: Int, ordinal: Long): Long {
        require(ordinal >= 0L && ordinal < nonceCount(laneId)) { "nonce ordinal is outside this lane" }
        return laneId.toLong() + ordinal * laneCount.toLong()
    }

    /** Returns null when this lane has exhausted all uint32 nonces. */
    fun nextBatch(laneId: Int, nextOrdinal: Long, maxCount: Int): Batch? {
        require(laneId in 0 until laneCount)
        require(nextOrdinal >= 0L)
        require(maxCount in 1..1_000_000)
        val remaining = nonceCount(laneId) - nextOrdinal
        if (remaining <= 0L) return null
        val count = minOf(remaining, maxCount.toLong()).toInt()
        val start = nonceAt(laneId, nextOrdinal)
        val batch = Batch(laneId, start, laneCount.toLong(), count, nextOrdinal)
        check(batch.lastNonce <= MAX_NONCE) { "lane batch would wrap the uint32 nonce domain" }
        return batch
    }
}

/**
 * Maps globally unique batch tickets to lanes in round-robin order.
 * Ticket t owns exactly one (lane, batch ordinal) pair, so different CPU threads
 * can claim tickets atomically without locks, overlapping reservations, or gaps.
 */
internal class NonceBatchTicketPlan(
    private val lanes: NonceLanes,
    val batchSize: Int
) {
    private val laneCount = lanes.laneCount
    private val maxBatchesPerLane: Long

    /** Exact number of distinct uint32 nonce values assigned by this lane plan. */
    val expectedHashCount: Long

    /** Upper bound of round-robin tickets; exhausted short lanes may yield null at the tail. */
    val totalTickets: Long

    init {
        require(batchSize in 1..1_000_000)
        expectedHashCount = (0 until laneCount).fold(0L) { sum, lane ->
            Math.addExact(sum, lanes.nonceCount(lane))
        }
        maxBatchesPerLane = (0 until laneCount).maxOf { lane ->
            val count = lanes.nonceCount(lane)
            (count - 1L) / batchSize.toLong() + 1L
        }
        totalTickets = Math.multiplyExact(maxBatchesPerLane, laneCount.toLong())
    }

    /**
     * Completion is true only when the aggregate, every logical lane, and all
     * physical-worker counters agree with the exact planned nonce domain.
     */
    fun isFullyCovered(
        totalHashes: Long,
        perLaneHashes: List<Long>,
        perWorkerHashes: List<Long>
    ): Boolean {
        if (totalHashes != expectedHashCount ||
            perLaneHashes.size != laneCount ||
            perLaneHashes.indices.any { perLaneHashes[it] != lanes.nonceCount(it) } ||
            perWorkerHashes.isEmpty() ||
            perWorkerHashes.any { it < 0L }
        ) return false

        val laneTotal = perLaneHashes.fold(0L) { sum, value -> Math.addExact(sum, value) }
        val workerTotal = perWorkerHashes.fold(0L) { sum, value -> Math.addExact(sum, value) }
        return laneTotal == expectedHashCount && workerTotal == expectedHashCount
    }

    fun batchForTicket(ticket: Long): NonceLanes.Batch? {
        if (ticket < 0L || ticket >= totalTickets) return null
        val lane = (ticket % laneCount).toInt()
        val batchOrdinal = ticket / laneCount
        val firstOrdinal = batchOrdinal * batchSize.toLong()
        return lanes.nextBatch(lane, firstOrdinal, batchSize)
    }
}
