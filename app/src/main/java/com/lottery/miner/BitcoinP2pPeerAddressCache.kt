package com.lottery.miner

import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress

/**
 * Small app-private cache of numeric Bitcoin P2P endpoints that completed a handshake.
 *
 * Entries are hints only. Every cached address must still complete a fresh handshake,
 * pass network-group diversity checks, and prove the selected header chain before mining.
 */
internal class BitcoinP2pPeerAddressCache(
    private val file: File,
    private val maxEntries: Int = 8,
    private val maxReadLines: Int = 32
) {
    init {
        require(maxEntries in 1..32)
        require(maxReadLines >= maxEntries)
    }

    fun load(): List<InetAddress> {
        if (!file.isFile) return emptyList()
        return try {
            file.useLines { lines ->
                lines.take(maxReadLines)
                    .mapNotNull(::parseLiteralAddress)
                    .distinctBy { it.hostAddress }
                    .take(maxEntries)
                    .toList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Remember a successful handshake endpoint. Returns false for invalid addresses
     * or an unavailable cache file; failure never blocks DNS-based peer discovery.
     */
    @Synchronized
    fun remember(address: String): Boolean {
        val parsed = parseLiteralAddress(address) ?: return false
        val updated = (listOf(parsed.hostAddress) + load().map { it.hostAddress })
            .distinct()
            .take(maxEntries)

        val parent = file.parentFile ?: return false
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) return false
        val temporary = File(parent, file.name + ".tmp")
        return try {
            FileOutputStream(temporary).use { output ->
                output.write(updated.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            // On Android's app-private filesystem rename is an atomic same-filesystem
            // replacement. If it fails, retain the old cache and fall back to DNS.
            if (temporary.renameTo(file)) {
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
