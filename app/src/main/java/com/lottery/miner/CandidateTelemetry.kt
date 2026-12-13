package com.lottery.miner

/**
 * One immutable snapshot of the counters of the candidate that is being scanned.
 *
 * The mining engine builds exactly one instance per scanner progress callback and
 * hands that same instance both to the dashboard state and to the Mining AI Agent.
 * The hashrate and the nonce-space coverage are DERIVED here from the raw counters,
 * so the AI and the engine cannot report different values for the same moment.
 */
internal data class CandidateTelemetry(
    val candidateId: String,
    val workerCount: Int,
    /** Hashes completed for this candidate only (monotonic within the candidate). */
    val totalHashes: Long,
    /** Seconds since this candidate's scan started (monotonic within the candidate). */
    val elapsedSeconds: Double,
    val activeExecutionWorkers: Int
) {
    init {
        require(candidateId.isNotBlank()) { "candidate id is required" }
        require(workerCount in 0..8) { "worker count must be 0..8" }
        require(totalHashes >= 0L) { "hash count cannot be negative" }
        require(elapsedSeconds.isFinite() && elapsedSeconds >= 0.0) { "elapsed seconds must be finite and non-negative" }
        require(activeExecutionWorkers >= 0) { "active worker count cannot be negative" }
    }

    /** Candidate-average hashrate from the raw counters; 0 until time has elapsed. */
    val hashesPerSecond: Double
        get() = if (elapsedSeconds > 0.0) totalHashes.toDouble() / elapsedSeconds else 0.0

    /** Share of the uint32 nonce space that this candidate has covered, in percent. */
    val coveragePercent: Double
        get() = (totalHashes.toDouble() * 100.0 / NonceLanes.NONCE_SPACE.toDouble()).coerceIn(0.0, 100.0)

    /** The AI-facing view of exactly these counters. */
    fun toAiCounters(): Counters = Counters(totalHashes, elapsedSeconds, hashesPerSecond, coveragePercent)

    data class Counters(
        val candidateHashes: Long,
        val candidateElapsedSeconds: Double,
        val hashrateHps: Double,
        val coveragePercent: Double
    )

    companion object {
        /** A candidate that has not produced a progress callback yet: no hashes, no rate. */
        fun notStarted(candidateId: String, workerCount: Int): CandidateTelemetry =
            CandidateTelemetry(candidateId, workerCount, 0L, 0.0, 0)
    }
}
