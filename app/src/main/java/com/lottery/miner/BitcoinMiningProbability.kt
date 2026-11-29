package com.lottery.miner

import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.util.Locale

/**
 * Statistical Bitcoin proof-of-work estimates for a fixed Mainnet target.
 *
 * For a uniformly distributed SHA256d result, P(hit per hash) = (target + 1) / 2^256.
 * Expected hashes = 2^256 / (target + 1). These are probability calculations,
 * not a promise that a block will be found within the expected interval.
 */
internal object BitcoinMiningProbability {
    private val HASH_SPACE = BigInteger.ONE.shiftLeft(256)
    private val MAINNET_POW_LIMIT = BitcoinHeader.compactToTarget(0x1d00ffffL)
    private val ONE = BigInteger.ONE

    fun expectedHashes(target: BigInteger): BigDecimal {
        validateTarget(target)
        return BigDecimal(HASH_SPACE).divide(
            BigDecimal(target.add(ONE)),
            MathContext.DECIMAL128
        )
    }

    fun expectedSeconds(target: BigInteger, hashRateHps: Double): Double {
        require(hashRateHps.isFinite() && hashRateHps > 0.0) {
            "hashrate must be positive and finite"
        }
        return expectedHashes(target)
            .divide(BigDecimal.valueOf(hashRateHps), MathContext.DECIMAL128)
            .toDouble()
    }

    fun probabilityWithinSeconds(
        target: BigInteger,
        hashRateHps: Double,
        seconds: Double
    ): Double {
        require(hashRateHps.isFinite() && hashRateHps > 0.0) {
            "hashrate must be positive and finite"
        }
        require(seconds.isFinite() && seconds >= 0.0) {
            "time window must be non-negative and finite"
        }
        return probabilityWithinHashes(target, hashRateHps * seconds)
    }

    /** Stable calculation of 1 - (1 - p)^hashes, including very small probabilities. */
    fun probabilityWithinHashes(target: BigInteger, hashes: Double): Double {
        validateTarget(target)
        require(!hashes.isNaN() && hashes >= 0.0) {
            "hash count must be non-negative"
        }
        if (hashes == 0.0) return 0.0
        if (hashes == Double.POSITIVE_INFINITY) return 1.0

        val perHashProbability = target.add(ONE).toDouble() / HASH_SPACE.toDouble()
        val probability = -Math.expm1(hashes * Math.log1p(-perHashProbability))
        return probability.coerceIn(0.0, 1.0)
    }

    fun formatExpectedInterval(seconds: Double): String {
        if (seconds.isNaN() || seconds <= 0.0) return "N/A"
        if (seconds.isInfinite()) return "beyond numeric range"
        val year = 365.25 * 24.0 * 60.0 * 60.0
        return when {
            seconds >= year -> String.format(Locale.US, "%.3g years", seconds / year)
            seconds >= 86_400.0 -> String.format(Locale.US, "%.2f days", seconds / 86_400.0)
            seconds >= 3_600.0 -> String.format(Locale.US, "%.2f hours", seconds / 3_600.0)
            seconds >= 60.0 -> String.format(Locale.US, "%.2f minutes", seconds / 60.0)
            else -> String.format(Locale.US, "%.2f seconds", seconds)
        }
    }

    fun formatProbabilityPercent(probability: Double): String {
        require(probability.isFinite() && probability in 0.0..1.0)
        return String.format(Locale.US, "%.3e%%", probability * 100.0)
    }

    private fun validateTarget(target: BigInteger) {
        require(target.signum() > 0 && target <= MAINNET_POW_LIMIT) {
            "target must be within the Bitcoin Mainnet proof-of-work range"
        }
    }
}
