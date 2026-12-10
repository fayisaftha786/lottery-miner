package com.lottery.miner

import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress

/**
 * Small app-private cache of numeric Bitcoin P2P endpoints that completed a handshake.
 *
 * Entries are hints only. Every cached address must still complete a fresh handshake,
 * pass network-group diversity checks, and prove the selected header chain before mining.
 *
 * Failed endpoints are temporarily quarantined in a separate, bounded sidecar file.
 * This prevents a dead/stale address from being selected at the front of every recovery
 * pass, while allowing it back into service after its cooldown expires.
 */
internal class BitcoinP2pPeerAddressCache(
    private val file: File,
    private val maxEntries: Int = 8,
    private val maxReadLines: Int = 32,
    private val failureCooldownBaseMs: Long = DEFAULT_FAILURE_COOLDOWN_MS,
    private val failureCooldownMaxMs: Long = DEFAULT_MAX_FAILURE_COOLDOWN_MS,
    private val nowMillis: () -> Long = System::currentTimeMillis
) {
    companion object {
        const val DEFAULT_FAILURE_COOLDOWN_MS = 120_000L
        const val DEFAULT_MAX_FAILURE_COOLDOWN_MS = 1_800_000L
        private const val MAX_FAILURE_COUNT = 8
        private const val FAILURE_HISTORY_RETENTION_MS = 24L * 60L * 60L * 1_000L
    }

    private data class FailureWindow(
        val failureCount: Int,
        val retryAfterEpochMs: Long
    )

    private val quarantineFile: File
        get() = File(file.parentFile, file.name + ".cooldown")

    init {
        require(maxEntries in 1..32)
        require(maxReadLines in 1..128)
        require(failureCooldownBaseMs in 1L..failureCooldownMaxMs)
        require(failureCooldownMaxMs <= 24L * 60L * 60L * 1_000L)
    }

    @Synchronized
    fun load(): List<InetAddress> {
        if (!file.isFile) return emptyList()
        val now = nowMillis()
        val quarantined = readQuarantineRecords().filterValues { it.retryAfterEpochMs > now }.keys
        return try {
            file.useLines { lines ->
                lines.take(maxReadLines)
                    .mapNotNull(::parseLiteralAddress)
                    .filterNot { it.hostAddress in quarantined }
                    .distinctBy { it.hostAddress }
                    .take(maxEntries)
                    .toList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Remember a successful handshake endpoint. A successful handshake clears any
     * prior cooldown. Failure never blocks DNS-based peer discovery.
     */
    @Synchronized
    fun remember(address: String): Boolean {
        val parsed = parseLiteralAddress(address) ?: return false
        val updated = (listOf(parsed.hostAddress) + load().map { it.hostAddress })
            .distinct()
            .take(maxEntries)

        if (!writeLinesAtomically(file, updated)) return false

        val failures = readQuarantineRecords()
        failures.remove(parsed.hostAddress)
        return writeQuarantines(failures)
    }

    /**
     * Evict a peer that failed transport or selected-chain verification and temporarily
     * skip it during both cached and DNS-based discovery. Cooldown doubles for repeat
     * failures within a 24-hour history window and is capped; it is never a permanent ban.
     *
     * Returns the persisted cooldown in milliseconds, or null if the address/state
     * could not be safely persisted. Callers should still apply an in-memory cooldown.
     */
    @Synchronized
    fun markFailed(address: String): Long? {
        val parsed = parseLiteralAddress(address) ?: return null
        val key = parsed.hostAddress
        val now = nowMillis()
        val failures = readQuarantineRecords()
        val previous = failures.remove(key)
        val count = ((previous?.failureCount ?: 0) + 1).coerceAtMost(MAX_FAILURE_COUNT)
        val multiplier = 1L shl (count - 1)
        val cooldown = (failureCooldownBaseMs * multiplier).coerceAtMost(failureCooldownMaxMs)
        failures[key] = FailureWindow(count, now + cooldown)

        // Evict the old cache hint even if the sidecar cannot be written. In that
        // degraded case the engine applies a session-only cooldown, and DNS can still
        // rediscover the endpoint later; do not keep a failed address at the cache head.
        val retained = readCachedAddressStrings().filterNot { it == key }
        writeLinesAtomically(file, retained)
        // A null result tells the engine to use its session-only fallback cooldown.
        return cooldown.takeIf { writeQuarantines(failures) }
    }

    @Synchronized
    fun isQuarantined(address: String): Boolean {
        val parsed = parseLiteralAddress(address) ?: return false
        val retryAfter = readQuarantineRecords()[parsed.hostAddress]?.retryAfterEpochMs
        return retryAfter != null && retryAfter > nowMillis()
    }

    private fun readCachedAddressStrings(): List<String> {
        if (!file.isFile) return emptyList()
        return try {
            file.useLines { lines ->
                lines.take(maxReadLines)
                    .mapNotNull(::parseLiteralAddress)
                    .map { it.hostAddress }
                    .distinct()
                    .take(maxEntries)
                    .toList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Keep expired failures briefly for backoff history; only active entries block retries. */
    private fun readQuarantineRecords(): LinkedHashMap<String, FailureWindow> {
        val result = LinkedHashMap<String, FailureWindow>()
        val source = quarantineFile
        if (!source.isFile) return result
        val retainAfter = nowMillis() - FAILURE_HISTORY_RETENTION_MS
        try {
            source.useLines { lines ->
                lines.take(maxReadLines).forEach { line ->
                    val fields = line.trim().split('|')
                    if (fields.size != 3) return@forEach
                    val address = parseLiteralAddress(fields[0]) ?: return@forEach
                    val count = fields[1].toIntOrNull()
                        ?.takeIf { it in 1..MAX_FAILURE_COUNT } ?: return@forEach
                    val retryAfter = fields[2].toLongOrNull()
                        ?.takeIf { it > retainAfter } ?: return@forEach
                    result[address.hostAddress] = FailureWindow(count, retryAfter)
                }
            }
        } catch (_: Exception) {
            return LinkedHashMap()
        }
        return result
    }

    private fun writeQuarantines(entries: LinkedHashMap<String, FailureWindow>): Boolean {
        val lines = entries.entries
            .toList()
            .takeLast(maxReadLines)
            .map { (address, window) ->
                "$address|${window.failureCount}|${window.retryAfterEpochMs}"
            }
        return writeLinesAtomically(quarantineFile, lines)
    }

    private fun writeLinesAtomically(target: File, lines: List<String>): Boolean {
        if (lines.isEmpty()) {
            return !target.exists() || target.delete()
        }
        val parent = target.parentFile ?: return false
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) return false
        val temporary = File(parent, target.name + ".tmp")
        return try {
            FileOutputStream(temporary).use { output ->
                output.write(lines.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            // Atomic same-filesystem replacement on Android's app-private filesystem.
            if (temporary.renameTo(target)) {
                true
            } else {
                temporary.delete()
                false
            }
        } catch (_: Exception) {
            temporary.delete()
            false
        }
    }

    private fun parseLiteralAddress(raw: String): InetAddress? {
        val value = raw.trim().substringBefore("%")
        if (value.isEmpty()) return null

        val address = if (value.indexOf(':') >= 0) {
            // A colon forces InetAddress to parse an IPv6 literal; it cannot trigger
            // a hostname lookup. Reject non-hex punctuation before parsing.
            if (!value.matches(Regex("[0-9A-Fa-f:.]+")) || value.count { it == ':' } < 2) {
                return null
            }
            try {
                InetAddress.getByName(value)
            } catch (_: Exception) {
                return null
            }
        } else {
            // Parse IPv4 ourselves. InetAddress.getByName accepts historical shorthand
            // forms such as "127.1", which are not canonical peer-cache entries.
            val octets = value.split('.')
            if (octets.size != 4) return null
            val bytes = ByteArray(4)
            for (index in octets.indices) {
                val octet = octets[index]
                if (
                    octet.isEmpty() ||
                    octet.length > 3 ||
                    !octet.all { it in '0'..'9' } ||
                    (octet.length > 1 && octet[0] == '0')
                ) {
                    return null
                }
                val number = octet.toIntOrNull() ?: return null
                if (number !in 0..255) return null
                bytes[index] = number.toByte()
            }
            InetAddress.getByAddress(bytes)
        }

        if (
            address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isMulticastAddress
        ) {
            return null
        }
        return address
    }
}
