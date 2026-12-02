package com.lottery.miner

import android.os.Process
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Measures the real native Bitcoin SHA-256d implementation at 1..N CPU workers.
 * It uses a deterministic synthetic 80-byte header and an all-zero target.
 * It opens no network connection and submits no shares.
 */
object MultiCoreSha256dBenchmark {
    data class WorkerResult(
        val workers: Int,
        val hashes: Long,
        val elapsedMillis: Long,
        val hashesPerSecond: Double,
        /** Per-round rates; hashesPerSecond is the median, not a single run. */
        val sampleRatesHps: List<Double> = emptyList()
    )

    data class Result(
        val measurements: List<WorkerResult>,
        val hardwareSha: Boolean,
        val recommendedWorkers: Int,
        val recommendedHashrateHps: Double
    )

    private const val MAX_PHONE_WORKERS = 8
    private const val NONCE_MAX = 0xffff_ffffL
    private const val BATCH_SIZE = 32_768
    private const val SAFETY_POLL_MS = 100L
    private const val INTER_STAGE_PAUSE_MS = 750L
    private const val WARMUP_MILLIS = 750L
    private const val DEFAULT_ROUNDS = 3
    private val running = AtomicBoolean(false)

    fun isRunning(): Boolean = running.get()

    fun run(
        maxWorkers: Int,
        durationPerWorkerMillis: Long = 2_500L,
        rounds: Int = DEFAULT_ROUNDS,
        shouldContinue: () -> Boolean = { true },
        onStageComplete: (WorkerResult) -> Unit = {}
    ): Result {
        require(maxWorkers in 1..MAX_PHONE_WORKERS)
        require(durationPerWorkerMillis in 1_000L..5_000L)
        require(rounds in 2..5) { "benchmark requires 2..5 repeated rounds" }
        check(running.compareAndSet(false, true)) { "A multi-core benchmark is already running" }

        try {
            val hardware = Native.initCore()
            check(hardware >= 0) { "Native SHA-256 self-test failed" }
            val ratesByWorkers = (1..maxWorkers).associateWith { mutableListOf<WorkerResult>() }
            // Warm each worker configuration before collecting scored samples.
            for (workers in 1..maxWorkers) {
                check(shouldContinue()) { "Benchmark stopped by battery or thermal safety guard" }
                measure(workers, WARMUP_MILLIS.coerceAtLeast(1_000L), shouldContinue)
            }

            // Rotate and reverse the order between rounds to reduce systematic
            // bias from battery, temperature, and background-load drift.
            for (round in 0 until rounds) {
                val order = (1..maxWorkers).toList().let { base ->
                    val shift = round % base.size
                    val rotated = base.drop(shift) + base.take(shift)
                    if (round % 2 == 1) rotated.reversed() else rotated
                }
                for (workers in order) {
                    check(shouldContinue()) { "Benchmark stopped by battery or thermal safety guard" }
                    ratesByWorkers.getValue(workers).add(
                        measure(workers, durationPerWorkerMillis, shouldContinue)
                    )
                    if (workers != order.last()) {
                        val pauseUntil = System.nanoTime() + INTER_STAGE_PAUSE_MS * 1_000_000L
                        while (System.nanoTime() < pauseUntil) {
                            check(shouldContinue()) { "Benchmark stopped by battery or thermal safety guard" }
                            Thread.sleep(50L)
                        }
                    }
                }
            }

            val measurements = (1..maxWorkers).map { workers ->
                val samples = ratesByWorkers.getValue(workers)
                val sortedRates = samples.map { it.hashesPerSecond }.sorted()
                val median = if (sortedRates.size % 2 == 1) {
                    sortedRates[sortedRates.size / 2]
                } else {
                    (sortedRates[sortedRates.size / 2 - 1] + sortedRates[sortedRates.size / 2]) / 2.0
                }
                val aggregateHashes = samples.sumOf { it.hashes }
                val aggregateElapsed = samples.sumOf { it.elapsedMillis }
                WorkerResult(
                    workers = workers,
                    hashes = aggregateHashes,
                    elapsedMillis = aggregateElapsed,
                    hashesPerSecond = median,
                    sampleRatesHps = sortedRates
                ).also(onStageComplete)
            }

            val recommended = recommendWorkerCount(measurements)
            return Result(
                measurements = measurements.toList(),
                hardwareSha = hardware == 1,
                recommendedWorkers = recommended.workers,
                recommendedHashrateHps = recommended.hashesPerSecond
            )
        } finally {
            running.set(false)
        }
    }

    /**
     * Chooses the fewest workers within 3% of the fastest measured rate, avoiding
     * extra cores when their measured speed gain is negligible.
     */
    internal fun recommendWorkerCount(
        measurements: List<WorkerResult>,
        tolerance: Double = 0.03
    ): WorkerResult {
        require(measurements.isNotEmpty()) { "at least one measurement is required" }
        require(tolerance.isFinite() && tolerance in 0.0..0.5) {
            "tolerance must be between 0 and 0.5"
        }
        measurements.forEach {
            require(it.workers in 1..MAX_PHONE_WORKERS)
            require(it.hashes > 0L && it.elapsedMillis > 0L)
            require(it.hashesPerSecond.isFinite() && it.hashesPerSecond > 0.0)
            require(it.sampleRatesHps.all { rate -> rate.isFinite() && rate > 0.0 }) {
                "sample rates must be finite and positive"
            }
        }
        val fastest = measurements.maxOf { it.hashesPerSecond }
        val threshold = fastest * (1.0 - tolerance)
        return measurements.filter { it.hashesPerSecond >= threshold }.minBy { it.workers }
    }

    private fun measure(
        workers: Int,
        durationMillis: Long,
        shouldContinue: () -> Boolean
    ): WorkerResult {
        val header = ByteArray(80) { index -> ((index * 29 + 7) and 0xff).toByte() }
        val target = ByteArray(32)
        val stop = AtomicBoolean(false)
        val hashes = AtomicLong(0L)
        val failure = AtomicReference<Throwable?>(null)
        val ready = CountDownLatch(workers)
        val startGate = CountDownLatch(1)
        val done = CountDownLatch(workers)
        val pool = Executors.newFixedThreadPool(workers) { runnable ->
            Thread(runnable, "sha256d-benchmark").apply { isDaemon = true }
        }

        var abortedBySafety = false
        try {
            repeat(workers) { workerId ->
                pool.execute {
                    var announcedReady = false
                    try {
                        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE) }
                        val found = IntArray(8)
                        val best = DoubleArray(3)
                        val stride = workers.toLong()
                        var nonce = workerId.toLong()

                        ready.countDown()
                        announcedReady = true
                        check(startGate.await(10L, TimeUnit.SECONDS)) {
                            "Timed out starting $workers-worker benchmark"
                        }

                        while (!stop.get()) {
                            val remaining = ((NONCE_MAX - nonce) / stride) + 1L
                            if (remaining <= 0L) {
                                nonce = workerId.toLong()
                                continue
                            }
                            val count = minOf(BATCH_SIZE.toLong(), remaining).toInt()
                            val foundCount = Native.scanStrided(
                                header, nonce, stride, count, target, found, best
                            )
                            check(foundCount in 0..found.size) {
                                "Native multi-core SHA-256d scan failed: $foundCount"
                            }
                            check(foundCount == 0 && best[2] == 0.0) {
                                "Unexpected result from the zero-target benchmark"
                            }
                            hashes.addAndGet(count.toLong())
                            nonce += count.toLong() * stride
                            if (nonce > NONCE_MAX) nonce = workerId.toLong()
                        }
                    } catch (problem: Throwable) {
                        failure.compareAndSet(null, problem)
                        stop.set(true)
                    } finally {
                        if (!announcedReady) ready.countDown()
                        done.countDown()
                    }
                }
            }

            check(ready.await(10L, TimeUnit.SECONDS)) {
                "Timed out preparing $workers benchmark workers"
            }
            val startedAt = System.nanoTime()
            val deadline = startedAt + durationMillis * 1_000_000L
            startGate.countDown()

            while (System.nanoTime() < deadline) {
                failure.get()?.let { throw IllegalStateException("Native benchmark worker failed", it) }
                if (!shouldContinue()) {
                    abortedBySafety = true
                    break
                }
                Thread.sleep(SAFETY_POLL_MS)
            }

            stop.set(true)
            check(done.await(10L, TimeUnit.SECONDS)) {
                "Timed out stopping $workers benchmark workers"
            }
            failure.get()?.let { throw IllegalStateException("Native benchmark worker failed", it) }
            check(!abortedBySafety) { "Benchmark stopped by battery or thermal safety guard" }

            val elapsed = ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(1L)
            val totalHashes = hashes.get()
            check(totalHashes > 0L) { "No native hashes were completed" }
            return WorkerResult(
                workers = workers,
                hashes = totalHashes,
                elapsedMillis = elapsed,
                hashesPerSecond = totalHashes * 1000.0 / elapsed
            )
        } finally {
            stop.set(true)
            startGate.countDown()
            pool.shutdownNow()
            pool.awaitTermination(5L, TimeUnit.SECONDS)
        }
    }
}
