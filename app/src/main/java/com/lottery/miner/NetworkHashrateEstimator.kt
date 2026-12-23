package com.lottery.miner

import java.math.BigInteger
import java.util.Locale

/**
 * The only place where difficulty/target is converted to hashrate and device share.
 *
 * Three quantities are kept strictly apart everywhere in the app:
 *  1. DEVICE hashrate: measured by this phone's native SHA256d scanner.
 *  2. NETWORK hashrate: a difficulty-implied estimate, not a measurement of the
 *     global miners. It assumes the protocol's 600-second block interval.
 *  3. DEVICE SHARE: (1) / (2), expressed in percent.
 *
 * The AI agent, the market snapshot and the dashboard all call this object, so
 * they cannot disagree with each other.
 */
internal object NetworkHashrateEstimator {
    const val TARGET_BLOCK_SECONDS = 600.0
    const val SECONDS_PER_DAY = 86_400.0
    const val BLOCKS_PER_DAY = SECONDS_PER_DAY / TARGET_BLOCK_SECONDS

    /** Expected hashes per block at difficulty 1 (2^32). */
    const val HASHES_PER_DIFFICULTY_ONE = 4_294_967_296.0

    /** Bitcoin's difficulty-1 target (nBits 0x1d00ffff). */
    val DIFFICULTY_ONE_TARGET: BigInteger = BigInteger.valueOf(65_535L).shiftLeft(208)

    const val LABEL_DEVICE_HASHRATE = "Device hashrate (measured by this phone, native SHA256d)"
    const val LABEL_NETWORK_FROM_TARGET =
        "Network hashrate (difficulty-implied estimate from the active validated Mainnet target; not a direct measurement)"
    const val LABEL_NETWORK_FROM_EXTERNAL_DIFFICULTY =
        "Network hashrate (difficulty-implied estimate from external difficulty data; not a direct measurement)"
    const val LABEL_DEVICE_SHARE = "Device share of difficulty-implied network hashrate"
    const val LABEL_EXPECTED_BLOCKS_PER_DAY = "Expected blocks/day for this device (statistical)"

    /** Difficulty implied by a consensus target; null when the target is unusable. */
    fun difficultyFromTarget(target: BigInteger?): Double? {
        if (target == null || target.signum() <= 0) return null
        val value = DIFFICULTY_ONE_TARGET.toDouble() / target.toDouble()
        return value.takeIf { it.isFinite() && it > 0.0 }
    }

    /** Hashrate implied by a difficulty at the 600-second target interval. */
    fun impliedNetworkHashrate(difficulty: Double): Double {
        require(difficulty.isFinite() && difficulty > 0.0) { "difficulty must be finite and positive" }
        return difficulty * HASHES_PER_DIFFICULTY_ONE / TARGET_BLOCK_SECONDS
    }

    fun impliedNetworkHashrateFromTarget(target: BigInteger?): Double? =
        difficultyFromTarget(target)?.let(::impliedNetworkHashrate)?.takeIf { it.isFinite() && it > 0.0 }

    /** Device share in PERCENT (not a fraction); null unless both rates are valid. */
    fun deviceSharePercent(deviceHps: Double, networkHps: Double?): Double? {
        if (!deviceHps.isFinite() || deviceHps <= 0.0) return null
        if (networkHps == null || !networkHps.isFinite() || networkHps <= 0.0) return null
        return deviceHps / networkHps * 100.0
    }

    fun expectedBlocksPerDay(deviceHps: Double, networkHps: Double?): Double? =
        deviceSharePercent(deviceHps, networkHps)?.let { it / 100.0 * BLOCKS_PER_DAY }

    fun formatSharePercent(percent: Double): String = String.format(Locale.US, "%.4e%%", percent)
}
