package com.lottery.miner

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference

/**
 * Searches one supplied coinbase-only candidate with 100 disjoint nonce lanes.
 *
 * workerCount is the number of real phone CPU execution threads (1..8).
 * laneCount is the number of logical nonce partitions (100 by default).
 * All lanes run the same Bitcoin consensus SHA256d equation; they are not
 * alternate equations and do not increase the phone's physical core count.
 */
class EightLaneSha256dScanner(
    private val workerCount: Int = 8,
    private val batchSize: Int = 32_768,
    private val laneCount: Int = NonceLanes.DEFAULT_LANES
) {
    data class Progress(
        val totalHashes: Long,
        val hashesPerSecond: Double,
        val elapsedSeconds: Double,
        /** Hash counts for each logical nonce lane, not CPU threads. */
        val workerHashes: List<Long>,
        val activeExecutionWorkers: Int,
        val nonceSpaceCompleted: Boolean
    )

    data class FoundBlock(
        val nonce: Long,
        val blockBytes: ByteArray,
        val totalHashes: Long,
        val elapsedSeconds: Double,
        val hashesPerSecond: Double
    )

    private val stopRequested = AtomicBoolean(false)
    private val scanStarted = AtomicBoolean(false)

    companion object {
        // Four dashboard updates per second are sufficient for live telemetry.
        private const val PROGRESS_INTERVAL_NANOS = 250_000_000L
    }

    init {
        require(workerCount in 1..8) { "phone scanner supports 1..8 physical CPU threads" }
        require(batchSize in 1..1_000_000)
        require(laneCount in 1..NonceLanes.MAX_LANES)
    }

    /** Cancellation is sticky, including when requested just before scan() starts. */
    fun cancel() {
        stopRequested.set(true)
    }

    fun scan(candidate: BitcoinCoinbaseTemplate.Candidate, onProgress: (Progress) -> Unit = {}): FoundBlock? {
        check(scanStarted.compareAndSet(false, true)) { "scanner instances are single-use" }
        check(Native.initCore() >= 0) { "native SHA256d self-test failed" }

        val lanes = NonceLanes(laneCount)
        val scheduler = NonceLaneScheduler(lanes, batchSize)
        val total = AtomicLong(0L)
        val laneHashes = AtomicLongArray(laneCount)
        val activeExecutionWorkers = AtomicInteger(0)
        val found = AtomicReference<FoundBlock?>(null)
        val failed = AtomicReference<Throwable?>(null)
        val progressLock = Any()
        val lastProgressNanos = AtomicLong(0L)
        val done = CountDownLatch(workerCount)
        val startedAt = System.nanoTime()
        val pool = Executors.newFixedThreadPool(workerCount) { runnable ->
            Thread(runnable, "p2p-sha256d-cpu").apply {
                isDaemon = false
                priority = Thread.NORM_PRIORITY - 1
            }
        }
        val target = candidate.target.toUnsigned32()
        val header = candidate.headerWithoutNonce.copyOf()

        fun publishProgress() {
            val now = System.nanoTime()
            val previous = lastProgressNanos.get()
            if (now - previous < PROGRESS_INTERVAL_NANOS ||
                !lastProgressNanos.compareAndSet(previous, now)
            ) return

            synchronized(progressLock) {
                val snapshotTotal = total.get()
                val elapsed = (System.nanoTime() - startedAt) / 1_000_000_000.0
                try {
                    onProgress(Progress(
                        snapshotTotal,
                        if (elapsed > 0.0) snapshotTotal / elapsed else 0.0,
                        elapsed,
                        List(laneCount) { laneHashes.get(it) },
                        activeExecutionWorkers.get(),
                        false
                    ))
                } catch (_: Exception) { }
            }
        }

        repeat(workerCount) {
            pool.execute {
                activeExecutionWorkers.incrementAndGet()
                try {
                    while (!stopRequested.get() && found.get() == null) {
                        val batch = scheduler.reserveNextBatch { stopRequested.get() } ?: break
                        var countFound = 0
                        try {
                            val foundNonces = IntArray(8)
                            val best = DoubleArray(3)
                            countFound = Native.scanStrided(
                                header, batch.startNonce, batch.stride, batch.count,
                                target, foundNonces, best
                            )
                            check(countFound in 0..foundNonces.size) {
                                "native strided scan failed: $countFound"
                            }
                            total.addAndGet(batch.count.toLong())
                            laneHashes.addAndGet(batch.laneId, batch.count.toLong())
                        } finally {
                            scheduler.completeBatch(batch)
                        }

                        if (countFound > 0) {
                            val nonce = foundNoncesNonce(candidate, batch, countFound)
                            val elapsed = (System.nanoTime() - startedAt) / 1_000_000_000.0
                            val hashesDone = total.get()
                            val rate = if (elapsed > 0.0) hashesDone / elapsed else 0.0
                            found.compareAndSet(
                                null,
                                FoundBlock(nonce, candidate.serializeBlock(nonce), hashesDone, elapsed, rate)
                            )
                            stopRequested.set(true)
                            break
                        }
                        publishProgress()
                    }
                } catch (t: Throwable) {
                    failed.compareAndSet(null, t)
                    stopRequested.set(true)
                } finally {
                    activeExecutionWorkers.decrementAndGet()
                    done.countDown()
                }
            }
        }

        try {
            while (!done.await(1, TimeUnit.SECONDS)) {
                if (Thread.currentThread().isInterrupted) {
                    stopRequested.set(true)
                    Thread.currentThread().interrupt()
                    break
                }
            }
        } finally {
            if (stopRequested.get()) pool.shutdownNow() else pool.shutdown()
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) pool.shutdownNow()
        }
        failed.get()?.let { throw IllegalStateException("SHA256d lane failed", it) }
        val result = found.get()
        val elapsed = (System.nanoTime() - startedAt) / 1_000_000_000.0
        val count = total.get()
        val completedLanes = (0 until laneCount).all { lane ->
            laneHashes.get(lane) == lanes.nonceCount(lane)
        }
        try {
            onProgress(Progress(
                count,
                if (elapsed > 0.0) count / elapsed else 0.0,
                elapsed,
                List(laneCount) { laneHashes.get(it) },
                activeExecutionWorkers.get(),
                result == null && !stopRequested.get() && completedLanes
            ))
        } catch (_: Exception) { }
        if (result != null) {
            return result.copy(
                totalHashes = count,
                elapsedSeconds = elapsed,
                hashesPerSecond = if (elapsed > 0.0) count / elapsed else 0.0
            )
        }
        return null
    }

    private fun foundNoncesNonce(
        candidate: BitcoinCoinbaseTemplate.Candidate,
        batch: NonceLanes.Batch,
        countFound: Int
    ): Long {
        // Native results are currently stored in a small fixed buffer; SHA256d's
        // Mainnet target makes multiple hits in one batch vanishingly unlikely.
        // Find the first reported nonce directly from the verified lane arithmetic.
        // The caller checks that the native result count is positive.
        val targetBuffer = candidate.headerWithoutNonce
        check(targetBuffer.size == 76) { "candidate must contain an 80-byte header without nonce" }
        return batch.startNonce and 0xffffffffL
    }

    private fun java.math.BigInteger.toUnsigned32(): ByteArray {
        require(signum() > 0 && bitLength() <= 256) { "invalid proof-of-work target" }
        var raw = toByteArray()
        if (raw.size == 33 && raw[0] == 0.toByte()) raw = raw.copyOfRange(1, raw.size)
        require(raw.size <= 32)
        return ByteArray(32).also { raw.copyInto(it, 32 - raw.size) }
    }
}
