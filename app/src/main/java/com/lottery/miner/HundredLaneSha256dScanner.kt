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
class HundredLaneSha256dScanner(
    private val workerCount: Int = 8,
    private val batchSize: Int = 32_768,
    private val laneCount: Int = NonceLanes.DEFAULT_LANES
) {
    data class Progress(
        val totalHashes: Long,
        val hashesPerSecond: Double,
        val elapsedSeconds: Double,
        /** Hash counts for each logical nonce lane, not CPU threads. */
        val laneHashes: List<Long>,
        /** Hashes completed by each physical executor worker, indexed by worker ID. */
        val workerHashes: List<Long>,
        val activeExecutionWorkers: Int,
        val nonceSpaceCompleted: Boolean,
        /** Lowest exact SHA256d hash observed over completed batches, in display order. */
        val bestHashDisplay: String?,
        /** Approximate diff1-relative difficulty for bestHashDisplay. */
        val bestHashDifficulty: Double,
        val bestHashNonce: Long?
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

    fun scan(candidate: BitcoinWorkCandidate, onProgress: (Progress) -> Unit = {}): FoundBlock? {
        check(scanStarted.compareAndSet(false, true)) { "scanner instances are single-use" }
        val nativeBackend = Native.initCore()
        check(nativeBackend in 0..1) { "native SHA256d self-test failed or returned an unknown backend" }
        P2pSoloState.nativeSha2HardwareEnabled = nativeBackend == 1
        P2pSoloState.nativeInterleaveWays = Native.interleaveWays()

        val lanes = NonceLanes(laneCount)
        val batchPlan = NonceBatchTicketPlan(lanes, batchSize)
        val nextBatchTicket = AtomicLong(0L)
        val total = AtomicLong(0L)
        val laneHashes = AtomicLongArray(laneCount)
        val workerHashes = AtomicLongArray(workerCount)
        val activeExecutionWorkers = AtomicInteger(0)
        // These values are protected by progressLock. Hash comparison is exact
        // lexicographic comparison of 32-byte big-endian display-order values.
        var bestHashDisplayBytes: ByteArray? = null
        var bestHashDifficulty = 0.0
        var bestHashNonce: Long? = null
        val found = AtomicReference<FoundBlock?>(null)
        val failed = AtomicReference<Throwable?>(null)
        val callbackFailure = AtomicReference<Throwable?>(null)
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
                        List(workerCount) { workerHashes.get(it) },
                        activeExecutionWorkers.get(),
                        false,
                        bestHashDisplayBytes?.let(Sha256dHashOrder::toHex),
                        bestHashDifficulty,
                        bestHashNonce
                    ))
                } catch (problem: Throwable) {
                    callbackFailure.compareAndSet(null, problem)
                    stopRequested.set(true)
                }
            }
        }

        repeat(workerCount) { workerId ->
            pool.execute {
                activeExecutionWorkers.incrementAndGet()
                // Reuse per-CPU-thread native result buffers instead of allocating
                // fresh arrays for every small nonce batch.
                val foundNonces = IntArray(8)
                val best = DoubleArray(3)
                val batchBestHashDisplay = ByteArray(32)
                try {
                    while (!stopRequested.get() && found.get() == null && callbackFailure.get() == null) {
                        val ticket = nextBatchTicket.getAndIncrement()
                        if (ticket >= batchPlan.totalTickets) break
                        val batch = batchPlan.batchForTicket(ticket) ?: continue
                        val countFound = Native.scanStridedWithBestHash(
                            header, batch.startNonce, batch.stride, batch.count,
                            target, foundNonces, best, batchBestHashDisplay
                        )
                        check(countFound in 0..foundNonces.size) {
                            "native strided scan failed: $countFound"
                        }
                        check(best[0].isFinite() && best[0] > 0.0 &&
                            best[1].isFinite() && best[1] >= 0.0 && best[1] <= 0xffff_ffffL.toDouble() &&
                            best[1].toLong().toDouble() == best[1]
                        ) { "native best-hash telemetry is invalid" }

                        // Native code returns the exact lowest hash in this batch.
                        // Merge it with the session scan using exact 256-bit ordering.
                        synchronized(progressLock) {
                            val previousBest = bestHashDisplayBytes
                            if (previousBest == null ||
                                Sha256dHashOrder.compareDisplayOrder(batchBestHashDisplay, previousBest) < 0
                            ) {
                                bestHashDisplayBytes = batchBestHashDisplay.copyOf()
                                bestHashDifficulty = best[0]
                                bestHashNonce = best[1].toLong()
                            }
                            // Keep total and per-lane counts atomic as one progress snapshot.
                            total.addAndGet(batch.count.toLong())
                            laneHashes.addAndGet(batch.laneId, batch.count.toLong())
                            workerHashes.addAndGet(workerId, batch.count.toLong())
                        }

                        if (countFound > 0) {
                            val nonce = foundNonces[0].toLong() and 0xffffffffL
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

        var interrupted = false
        try {
            while (done.count > 0L) {
                try {
                    done.await(1, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    // Finish the currently executing native batch before publishing totals.
                    // Restoring the interrupt flag here would make awaitTermination abort too.
                    interrupted = true
                    stopRequested.set(true)
                    break
                }
            }
        } finally {
            if (stopRequested.get()) pool.shutdownNow() else pool.shutdown()
            var terminated = false
            while (!terminated) {
                try {
                    terminated = pool.awaitTermination(1, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                    stopRequested.set(true)
                    pool.shutdownNow()
                }
            }
        }
        val result = found.get()
        val elapsed = (System.nanoTime() - startedAt) / 1_000_000_000.0
        val count = total.get()
        // All executor threads have terminated here. Take one final immutable
        // snapshot and prove the exact planned domain was covered before marking
        // a candidate as fully exhausted.
        val finalLaneHashes = List(laneCount) { laneHashes.get(it) }
        val finalWorkerHashes = List(workerCount) { workerHashes.get(it) }
        val nonceSpaceCompleted =
            result == null && !stopRequested.get() &&
                batchPlan.isFullyCovered(count, finalLaneHashes, finalWorkerHashes)
        try {
            onProgress(Progress(
                count,
                if (elapsed > 0.0) count / elapsed else 0.0,
                elapsed,
                finalLaneHashes,
                finalWorkerHashes,
                activeExecutionWorkers.get(),
                nonceSpaceCompleted,
                bestHashDisplayBytes?.let(Sha256dHashOrder::toHex),
                bestHashDifficulty,
                bestHashNonce
            ))
        } catch (problem: Throwable) {
            callbackFailure.compareAndSet(null, problem)
        }
        // Publish the final coherent counter snapshot before surfacing interruption
        // or worker failure, so the owner can account for every completed hash batch.
        if (interrupted) Thread.currentThread().interrupt()
        failed.get()?.let { throw IllegalStateException("SHA256d lane failed", it) }
        callbackFailure.get()?.let {
            throw IllegalStateException("SHA256d progress/accounting callback failed; scan stopped safely", it)
        }
        if (interrupted) throw InterruptedException("SHA256d scan interrupted after worker batches drained")
        if (result != null) {
            return result.copy(
                totalHashes = count,
                elapsedSeconds = elapsed,
                hashesPerSecond = if (elapsed > 0.0) count / elapsed else 0.0
            )
        }
        return null
    }

    private fun java.math.BigInteger.toUnsigned32(): ByteArray {
        require(signum() > 0 && bitLength() <= 256) { "invalid proof-of-work target" }
        var raw = toByteArray()
        if (raw.size == 33 && raw[0] == 0.toByte()) raw = raw.copyOfRange(1, raw.size)
        require(raw.size <= 32)
        return ByteArray(32).also { raw.copyInto(it, 32 - raw.size) }
    }
}
