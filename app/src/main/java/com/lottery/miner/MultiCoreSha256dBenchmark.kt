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
/**
 * Applies the same thermal thresholds as live mining before running a CPU benchmark.
 * Benchmarks must not use more workers than the mining policy currently permits.
 */
internal object MultiCoreBenchmarkSafetyPolicy {
    fun maximumAllowedWorkers(
        configuredWorkers: Int,
        batteryPercent: Int?,
        batteryTemperatureC: Double?,
        configuredTemperatureLimitC: Double,
        thermalStatus: Int,
        thermalHeadroom: Float,
        thermalThresholds: Map<Int, Float>
    ): Int {
        require(configuredWorkers in 1..8) { "configuredWorkers must be between 1 and 8" }
        require(configuredTemperatureLimitC.isFinite() && configuredTemperatureLimitC in 30.0..45.0) {
            "configured temperature limit must be between 30°C and 45°C"
        }
        if (batteryPercent == null || batteryPercent !in 0..100 || batteryPercent < 25) return 0
        val temperatureLimit = minOf(42.0, configuredTemperatureLimitC)
        if (batteryTemperatureC?.let { it.isFinite() && it >= temperatureLimit } == true) return 0

        // Keep the benchmark's existing conservative rule: stop at MODERATE or
        // when the MODERATE headroom forecast is reached. At LIGHT, honour OEM
        // thresholds so the benchmark cannot test above the live mining worker cap.
        if (thermalStatus >= 2 && thermalStatus != ThermalWorkerPolicy.UNKNOWN) return 0
        val moderateThreshold = thermalThresholds[2]
            ?.takeIf { it.isFinite() && it >= 0f } ?: 0.90f
        if (thermalHeadroom.isFinite() && thermalHeadroom >= moderateThreshold) return 0

        return ThermalWorkerPolicy.evaluate(
            configuredWorkers = configuredWorkers,
            requestedWorkers = configuredWorkers,
            thermalStatus = thermalStatus,
            thermalHeadroom = thermalHeadroom,
            thermalThresholds = thermalThresholds
        ).maximumAllowedWorkers.coerceIn(0, configuredWorkers)
    }

    fun allowsWorkerStage(workerCount: Int, maximumAllowedWorkers: Int): Boolean =
        maximumAllowedWorkers in 0..8 && workerCount in 1..maximumAllowedWorkers
}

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

    internal data class SustainedResult(
        val selection: ThermalRecoveryBenchmark.Selection,
        val hardwareSha: Boolean,
        /** Worker counts that were not measured because the live thermal/power cap forbade them. */
        val blockedCounts: List<Int>
    )

    private const val MAX_PHONE_WORKERS = 8
    private const val SAFETY_STOP_MESSAGE = "Benchmark stopped by battery or thermal safety guard"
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
        onStageComplete: (WorkerResult) -> Unit = {},
        canRunWorkers: (Int) -> Boolean = { true }
    ): Result {
        require(maxWorkers in 1..MAX_PHONE_WORKERS)
        require(durationPerWorkerMillis in 1_000L..5_000L)
        require(rounds in 2..5) { "benchmark requires 2..5 repeated rounds" }
        check(running.compareAndSet(false, true)) { "A multi-core benchmark is already running" }

        try {
            val hardware = Native.initCore()
            check(hardware >= 0) { "Native SHA-256 self-test failed" }
            val ratesByWorkers = (1..maxWorkers).associateWith { mutableListOf<WorkerResult>() }
            fun requireStageAllowed(workers: Int) {
                check(shouldContinue()) { "Benchmark stopped by battery or thermal safety guard" }
                check(canRunWorkers(workers)) {
                    "Benchmark stopped: $workers-worker stage exceeds the current thermal/power worker cap"
                }
            }
            // Warm each worker configuration before collecting scored samples.
            for (workers in 1..maxWorkers) {
                requireStageAllowed(workers)
                measure(workers, WARMUP_MILLIS.coerceAtLeast(1_000L)) {
                    shouldContinue() && canRunWorkers(workers)
                }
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
                    requireStageAllowed(workers)
                    ratesByWorkers.getValue(workers).add(
                        measure(workers, durationPerWorkerMillis) {
                            shouldContinue() && canRunWorkers(workers)
                        }
                    )
                    if (workers != order.last()) {
                        val pauseUntil = System.nanoTime() + INTER_STAGE_PAUSE_MS * 1_000_000L
                        while (System.nanoTime() < pauseUntil) {
                            requireStageAllowed(workers)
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
     * Sustained benchmark for the 4/6/8-worker candidates. Each stage runs several time
     * slices back to back so heat build-up shows as a falling rate, and every stage is
     * preceded by [awaitCooled] (which blocks until the phone has recovered or a bounded
     * wait expires and reports which). Stages the live thermal/power cap forbids are
     * skipped, not forced. Uses the same native SHA-256d scanner and safety guards as
     * [run]; it opens no network connection and submits nothing.
     */
    internal fun runSustained(
        maxWorkers: Int,
        sliceMillis: Long = 4_000L,
        slicesPerStage: Int = 5,
        roundsPerCount: Int = 2,
        shouldContinue: () -> Boolean,
        canRunWorkers: (Int) -> Boolean,
        awaitCooled: () -> Boolean,
        onProgress: (String) -> Unit = {}
    ): SustainedResult {
        require(maxWorkers in 1..MAX_PHONE_WORKERS)
        require(sliceMillis in 1_000L..10_000L)
        require(slicesPerStage in 2..10)
        require(roundsPerCount in ThermalRecoveryBenchmark.MIN_COOLED_SAMPLES..4)
        check(running.compareAndSet(false, true)) { "A multi-core benchmark is already running" }
        try {
            val hardware = Native.initCore()
            check(hardware >= 0) { "Native SHA-256 self-test failed" }
            val counts = ThermalRecoveryBenchmark.candidateWorkerCounts(maxWorkers)
            val samples = ArrayList<ThermalRecoveryBenchmark.Sample>()
            val blocked = sortedSetOf<Int>()
            for (round in 0 until roundsPerCount) {
                // Alternate ascending/descending so no worker count always runs first or last.
                val order = if (round % 2 == 0) counts else counts.reversed()
                for (workers in order) {
                    check(shouldContinue()) { SAFETY_STOP_MESSAGE }
                    if (!canRunWorkers(workers)) { blocked.add(workers); continue }
                    onProgress("Round ${round + 1}/$roundsPerCount · $workers workers: waiting to cool down…")
                    val cooled = awaitCooled()
                    check(shouldContinue()) { SAFETY_STOP_MESSAGE }
                    if (!canRunWorkers(workers)) { blocked.add(workers); continue }
                    val slices = ArrayList<Double>(slicesPerStage)
                    var stoppedBySafety = false
                    for (slice in 1..slicesPerStage) {
                        onProgress(
                            "Round ${round + 1}/$roundsPerCount · $workers workers · slice $slice/$slicesPerStage" +
                                if (cooled) "" else " (not fully cooled; will not be scored)"
                        )
                        try {
                            slices.add(
                                measure(workers, sliceMillis) { shouldContinue() && canRunWorkers(workers) }
                                    .hashesPerSecond
                            )
                        } catch (stop: IllegalStateException) {
                            if (stop.message == SAFETY_STOP_MESSAGE) { stoppedBySafety = true; break }
                            throw stop
                        }
                    }
                    if (stoppedBySafety || slices.size != slicesPerStage) {
                        blocked.add(workers)
                    } else {
                        samples.add(ThermalRecoveryBenchmark.Sample(workers, slices.toList(), cooled))
                    }
                }
            }
            return SustainedResult(
                selection = ThermalRecoveryBenchmark.select(samples),
                hardwareSha = hardware == 1,
                blockedCounts = blocked.toList()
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
