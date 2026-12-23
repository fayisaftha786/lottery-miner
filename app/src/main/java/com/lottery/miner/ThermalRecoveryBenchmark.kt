package com.lottery.miner

/**
 * Pure (Android-free) decision logic for the sustained, cooldown-gated 4/6/8-worker
 * benchmark. The measuring loop lives in [MultiCoreSha256dBenchmark.runSustained];
 * this object only validates samples and picks the real sustainable optimum.
 *
 * It never changes the mining engine. The result is advisory and is applied only to
 * the user-visible CPU-thread field; live thermal and battery safety limits still win.
 */
internal object ThermalRecoveryBenchmark {
    const val DEFAULT_TOLERANCE = 0.03
    const val COOLED_TOLERANCE_C = 1.0
    const val THROTTLE_DROP_FRACTION = 0.10
    const val MIN_COOLED_SAMPLES = 2
    private val PREFERRED_COUNTS = listOf(4, 6, 8)

    /** One sustained stage: per-slice rates in time order plus whether the phone had cooled first. */
    data class Sample(
        val workers: Int,
        val sliceRatesHps: List<Double>,
        val cooledBefore: Boolean
    ) {
        init {
            require(workers in 1..8) { "workers must be 1..8" }
            require(sliceRatesHps.size >= 2) { "a sustained sample needs at least two time slices" }
            require(sliceRatesHps.all { it.isFinite() && it > 0.0 }) {
                "slice rates must be finite and positive"
            }
        }
    }

    data class Summary(
        val workers: Int,
        /** Median over cooled samples of the median rate of the later half of each stage. */
        val sustainedHps: Double,
        /** Median over cooled samples of the first-slice rate (before heat builds up). */
        val peakHps: Double,
        /** 1 - sustained/peak, clamped to 0..1: how much throughput was lost to heat. */
        val dropFraction: Double,
        val cooledSamples: Int,
        val totalSamples: Int
    ) {
        val throttled: Boolean get() = dropFraction >= THROTTLE_DROP_FRACTION
        val eligible: Boolean get() = cooledSamples >= MIN_COOLED_SAMPLES
    }

    data class Selection(
        val summaries: List<Summary>,
        val recommended: Summary?,
        val reason: String
    )

    /** 4/6/8 limited to what the device and live safety cap allow; below 4 workers test every count. */
    fun candidateWorkerCounts(maxWorkers: Int): List<Int> {
        require(maxWorkers in 1..8) { "maxWorkers must be 1..8" }
        val preferred = PREFERRED_COUNTS.filter { it <= maxWorkers }
        return if (preferred.isEmpty()) (1..maxWorkers).toList() else preferred
    }

    /** True only when both temperatures are known and the phone is back near its idle baseline. */
    fun isCooled(currentC: Double?, baselineC: Double?, toleranceC: Double = COOLED_TOLERANCE_C): Boolean {
        if (currentC == null || baselineC == null) return false
        if (!currentC.isFinite() || !baselineC.isFinite()) return false
        require(toleranceC.isFinite() && toleranceC >= 0.0)
        return currentC <= baselineC + toleranceC
    }

    /** Median of the later half (rounded up) of the slices, i.e. the rate after heat has built up. */
    fun sustainedRate(sliceRatesHps: List<Double>): Double {
        require(sliceRatesHps.size >= 2)
        val later = sliceRatesHps.takeLast((sliceRatesHps.size + 1) / 2)
        return median(later)
    }

    fun summarize(samples: List<Sample>): List<Summary> =
        samples.groupBy { it.workers }.toSortedMap().map { (workers, all) ->
            val cooled = all.filter { it.cooledBefore }
            if (cooled.isEmpty()) {
                // Uncooled samples are shown for transparency but never scored: their
                // starting temperature would bias the result against this worker count.
                val sustained = median(all.map { sustainedRate(it.sliceRatesHps) })
                val peak = median(all.map { it.sliceRatesHps.first() })
                Summary(workers, sustained, peak, dropOf(sustained, peak), 0, all.size)
            } else {
                val sustained = median(cooled.map { sustainedRate(it.sliceRatesHps) })
                val peak = median(cooled.map { it.sliceRatesHps.first() })
                Summary(workers, sustained, peak, dropOf(sustained, peak), cooled.size, all.size)
            }
        }

    /**
     * Picks the fewest workers whose sustained rate is within [tolerance] of the best
     * eligible count. Returns no recommendation unless at least one count has
     * [MIN_COOLED_SAMPLES] cooled stages, so a hot or noisy run never changes a setting.
     */
    fun select(samples: List<Sample>, tolerance: Double = DEFAULT_TOLERANCE): Selection {
        require(tolerance.isFinite() && tolerance in 0.0..0.5)
        val summaries = summarize(samples)
        val eligible = summaries.filter { it.eligible }
        if (eligible.isEmpty()) {
            return Selection(
                summaries, null,
                "No worker count had $MIN_COOLED_SAMPLES cooled stages; let the phone cool and repeat. No setting was changed."
            )
        }
        val fastest = eligible.maxOf { it.sustainedHps }
        val chosen = eligible.filter { it.sustainedHps >= fastest * (1.0 - tolerance) }.minBy { it.workers }
        val skipped = summaries.filter { !it.eligible }.map { it.workers }
        val reason = "Fewest workers within ${(tolerance * 100).toInt()}% of the best sustained rate" +
            if (skipped.isEmpty()) "." else "; counts without enough cooled stages were not scored: $skipped."
        return Selection(summaries, chosen, reason)
    }

    private fun dropOf(sustained: Double, peak: Double): Double =
        if (peak > 0.0) (1.0 - sustained / peak).coerceIn(0.0, 1.0) else 0.0

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        return if (sorted.size % 2 == 1) sorted[sorted.size / 2]
        else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
    }
}
