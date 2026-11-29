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
 * Fair round-robin batch scheduler. Each lane may have only one batch in flight,
 * preventing duplicate reservations while allowing all 100 lanes to make progress
 * across a much smaller number of physical CPU threads.
 */
internal class NonceLaneScheduler(
    private val lanes: NonceLanes,
    private val batchSize: Int
) {
    private val monitor = java.lang.Object()
    private val nextOrdinals = LongArray(lanes.laneCount)
    private val inFlight = BooleanArray(lanes.laneCount)
    private var nextLane = 0

    init {
        require(batchSize in 1..1_000_000)
    }

    fun reserveNextBatch(shouldStop: () -> Boolean): NonceLanes.Batch? {
        synchronized(monitor) {
            while (true) {
                if (shouldStop()) return null

                for (offset in 0 until lanes.laneCount) {
                    val lane = (nextLane + offset) % lanes.laneCount
                    if (inFlight[lane]) continue

                    val ordinal = nextOrdinals[lane]
                    val batch = lanes.nextBatch(lane, ordinal, batchSize) ?: continue
                    nextOrdinals[lane] = ordinal + batch.count.toLong()
                    inFlight[lane] = true
                    nextLane = (lane + 1) % lanes.laneCount
                    return batch
                }

                // No in-flight work and no reservable batch means every lane is exhausted.
                if (inFlight.none { it }) return null

                try {
                    monitor.wait(50L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
    }

    fun completeBatch(batch: NonceLanes.Batch) {
        synchronized(monitor) {
            val lane = batch.laneId
            check(lane in inFlight.indices && inFlight[lane]) {
                "lane batch completion has no matching reservation"
            }
            inFlight[lane] = false
            monitor.notifyAll()
        }
    }
}
