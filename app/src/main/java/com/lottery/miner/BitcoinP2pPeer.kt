package com.lottery.miner

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom

/** Advisory peer-height gate. Validated header ancestry and chainwork remain authoritative. */
internal object P2pPeerHeightGate {
    fun heightDistance(advertisedHeight: Long, validatedTipHeight: Long): Long {
        require(advertisedHeight >= 0L && validatedTipHeight >= 0L)
        return if (advertisedHeight >= validatedTipHeight) {
            advertisedHeight - validatedTipHeight
        } else {
            validatedTipHeight - advertisedHeight
        }
    }

    /** Reject peers far behind or ahead of their actually validated header stream. */
    fun hasAcceptableLag(
        advertisedHeight: Long,
        validatedTipHeight: Long,
        maximumLag: Long
    ): Boolean {
        require(advertisedHeight >= 0L && validatedTipHeight >= 0L && maximumLag >= 0L)
        return heightDistance(advertisedHeight, validatedTipHeight) <= maximumLag
    }

    /** Advisory metadata can justify fork investigation, but can never select a chain. */
    fun couldBeAtOrAheadOfTip(
        advertisedHeight: Long,
        validatedTipHeight: Long,
        maximumLag: Long
    ): Boolean {
        require(advertisedHeight >= 0L && validatedTipHeight >= 0L && maximumLag >= 0L)
        return advertisedHeight >= (validatedTipHeight - maximumLag).coerceAtLeast(0L)
    }
}

/** Pure gate for the two independent header peers plus at least one block-serving peer. */
internal object P2pMiningPeerGate {
    fun hasRequiredPeers(
        connectedPeerCount: Int,
        minimumIndependentPeers: Int,
        blockServingPeerCount: Int
    ): Boolean {
        require(connectedPeerCount >= 0)
        require(minimumIndependentPeers >= 1)
        require(blockServingPeerCount >= 0)
        require(blockServingPeerCount <= connectedPeerCount) {
            "block-serving peers cannot exceed connected peers"
        }
        return connectedPeerCount >= minimumIndependentPeers && blockServingPeerCount > 0
    }
}

/**
 * Direct TCP connection to a Bitcoin Mainnet peer. All calls are blocking and
 * MUST be invoked from a worker thread, never the Android main thread.
 *
 * This implements only transport + the initial version/verack handshake.
 * It deliberately does not claim header consensus validation or mining.
 */
class BitcoinP2pPeer(
    private val socketFactory: () -> Socket = { Socket() },
    private val connectTimeoutMs: Int = 10_000,
    private val handshakeTimeoutMs: Int = 12_000,
    networkMagic: ByteArray = BitcoinP2pCodec.MAINNET_MAGIC
) : AutoCloseable {
    private val networkMagic = networkMagic.copyOf().also {
        require(it.size == 4) { "network magic must contain exactly four bytes" }
    }
    companion object {
        const val MAINNET_PORT = 8333
        const val PROTOCOL_VERSION = 70_016
        const val MIN_PROTOCOL_VERSION = 70_001
        const val NODE_NETWORK = 1L
        const val NODE_NETWORK_LIMITED = 1L shl 10

        internal fun p2pUserAgent(versionName: String = BuildConfig.VERSION_NAME): String {
            require(versionName.matches(Regex("[A-Za-z0-9._+-]{1,64}"))) {
                "app version contains characters that are not safe for a Bitcoin user-agent"
            }
            return "/LotteryMiner:$versionName-p2p/"
        }

        /**
         * Read the advisory start_height from a peer's version message.
         * The reported height is never trusted as consensus evidence; callers use
         * it only to rank peers and reject a demonstrably stale/incomplete sync.
         */
        internal fun parseAdvertisedStartHeight(versionPayload: ByteArray): Long {
            require(versionPayload.size >= 80) { "truncated version payload" }
            var offset = 80
            val (userAgentLength, prefixBytes) =
                BitcoinP2pCodec.decodeCompactSize(versionPayload, offset)
            require(userAgentLength in 0L..256L) { "peer user-agent length exceeds safety limit" }
            offset += prefixBytes
            require(userAgentLength <= (versionPayload.size - offset - 4).toLong()) {
                "version payload is missing its advertised start height"
            }
            offset += userAgentLength.toInt()
            var height = 0L
            repeat(4) { index ->
                height = height or ((versionPayload[offset + index].toLong() and 0xffL) shl (8 * index))
            }
            return height
        }
        private val DNS_SEEDS = listOf(
            "seed.bitcoin.sipa.be", "dnsseed.bluematt.me",
            "seed.bitcoin.jonasschnelli.ch", "seed.btc.petertodd.net",
            "seed.bitcoin.sprovoost.nl", "dnsseed.emzy.de"
        )

        /**
         * Resolve every DNS seed and interleave their answers. Returning as soon as
         * the first seed fills the list can select several addresses from one
         * hosting network, which is not useful for independent-peer cross-checks.
         */
        fun discoverCandidates(
            max: Int = 24,
            maxNetworkGroups: Int = max,
            maxPerNetworkGroup: Int = 2
        ): List<InetAddress> {
            require(max in 1..128)
            require(maxNetworkGroups in 1..max)
            require(maxPerNetworkGroup in 1..8)
            val bySeed = DNS_SEEDS.map { seed ->
                try {
                    InetAddress.getAllByName(seed).filter { isUsableAddress(it) }
                        .distinctBy { it.hostAddress ?: it.address.joinToString() }
                } catch (_: Exception) {
                    emptyList()
                }
            }
            return selectCandidates(
                bySeed = bySeed,
                max = max,
                maxNetworkGroups = maxNetworkGroups,
                maxPerNetworkGroup = maxPerNetworkGroup
            )
        }

        /**
         * Selects one address from each distinct network group first, interleaving
         * DNS seeds. Only after that first diversity pass does it append same-group
         * fallback addresses. The connection loop can then retry another IP from a
         * failed group without ever counting two addresses from that group as an
         * independent quorum.
         *
         * Kept pure/internal so ordering, deduplication and fallback limits can be
         * covered deterministically by JVM tests without depending on live DNS.
         */
        internal fun selectCandidates(
            bySeed: List<List<InetAddress>>,
            max: Int,
            maxNetworkGroups: Int,
            maxPerNetworkGroup: Int
        ): List<InetAddress> {
            require(max in 1..128)
            require(maxNetworkGroups in 1..max)
            require(maxPerNetworkGroup in 1..8)
            val groups = LinkedHashMap<String, MutableList<InetAddress>>()
            val pendingFallbacks = LinkedHashMap<String, MutableList<InetAddress>>()
            val seenAddresses = HashSet<String>()
            val positions = IntArray(bySeed.size)

            // First pass: distinct network groups only. This preserves diversity
            // even when the first DNS seed returns many addresses from one operator.
            var progressed = true
            while (groups.size < maxNetworkGroups && groups.values.sumOf { it.size } < max && progressed) {
                progressed = false
                for (seedIndex in bySeed.indices) {
                    if (groups.size >= maxNetworkGroups || groups.values.sumOf { it.size } >= max) break
                    val entries = bySeed[seedIndex]
                    while (positions[seedIndex] < entries.size) {
                        val address = entries[positions[seedIndex]++]
                        val host = address.hostAddress ?: continue
                        if (!seenAddresses.add(host)) continue
                        progressed = true
                        val group = networkGroupKey(address)
                        val selectedGroup = groups[group]
                        if (selectedGroup == null) {
                            groups[group] = arrayListOf(address)
                            break
                        }
                        // Preserve same-group alternatives encountered while looking
                        // for new groups; otherwise these addresses would be consumed
                        // by the diversity pass and unavailable to the fallback pass.
                        val queued = pendingFallbacks.getOrPut(group) { arrayListOf() }
                        if (selectedGroup.size + queued.size < maxPerNetworkGroup) {
                            queued.add(address)
                        }
                    }
                }
            }

            // Append fallbacks preserved during the first pass before scanning the
            // remaining seed answers. Group buckets keep a primary and its backups
            // adjacent so a failed primary can immediately try its same-group backup.
            for ((groupKey, alternatives) in pendingFallbacks) {
                if (groups.values.sumOf { it.size } >= max) break
                val destination = groups[groupKey] ?: continue
                for (alternative in alternatives) {
                    if (destination.size >= maxPerNetworkGroup || groups.values.sumOf { it.size } >= max) break
                    destination.add(alternative)
                }
            }

            // Second pass: add at most the configured number of fallback IPs to
            // already selected groups. New groups are intentionally not introduced
            // here, so a fallback can never silently enlarge the quorum's trust set.
            var fallbackProgress = true
            while (groups.values.sumOf { it.size } < max && fallbackProgress) {
                fallbackProgress = false
                for (seedIndex in bySeed.indices) {
                    if (groups.values.sumOf { it.size } >= max) break
                    val entries = bySeed[seedIndex]
                    while (positions[seedIndex] < entries.size) {
                        val address = entries[positions[seedIndex]++]
                        val host = address.hostAddress ?: continue
                        if (!seenAddresses.add(host)) continue
                        val group = groups[networkGroupKey(address)] ?: continue
                        if (group.size < maxPerNetworkGroup) {
                            group.add(address)
                            fallbackProgress = true
                            break
                        }
                    }
                }
            }

            return groups.values.flatMap { it }.take(max)
        }

        private fun isUsableAddress(address: InetAddress): Boolean =
            !address.isAnyLocalAddress && !address.isLoopbackAddress &&
                !address.isLinkLocalAddress && !address.isMulticastAddress

        /** Approximate Bitcoin-style network group for peer diversity filtering. */
        fun networkGroupKey(address: InetAddress): String {
            val raw = address.address
            val mappedV4 = raw.size == 16 &&
                raw.take(10).all { it == 0.toByte() } &&
                raw[10] == 0xff.toByte() && raw[11] == 0xff.toByte()
            return if (raw.size == 4 || mappedV4) {
                val bytes = if (raw.size == 4) raw else raw.copyOfRange(12, 16)
                "v4:${bytes[0].toInt() and 0xff}.${bytes[1].toInt() and 0xff}"
            } else {
                require(raw.size == 16) { "unsupported peer address family" }
                "v6:" + raw.take(4).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            }
        }
    }

    data class Handshake(
        val peerVersion: Long,
        val peerServices: Long,
        val peerAddress: String,
        val connectedAt: Long,
        val peerStartHeight: Long = 0L
    ) {
        /** A peer may serve the complete chain or at least the recent 288 blocks. */
        val supportsBlockServing: Boolean
            get() = (peerServices and (NODE_NETWORK or NODE_NETWORK_LIMITED)) != 0L
    }
    @Volatile private var socket: Socket? = null
    @Volatile private var input: InputStream? = null
    @Volatile private var output: java.io.OutputStream? = null
    private val outputLock = Any()

    @Synchronized
    fun connectAndHandshake(address: InetAddress, port: Int = MAINNET_PORT): Handshake {
        require(port in 1..65535)
        check(socket == null) { "peer already connected" }
        val s = socketFactory()
        try {
            s.tcpNoDelay = true
            s.keepAlive = true
            s.connect(InetSocketAddress(address, port), connectTimeoutMs)
            s.soTimeout = handshakeTimeoutMs
            val i = s.getInputStream()
            socket = s
            input = i
            output = s.getOutputStream()
            send("version", buildVersionPayload(address, port))
            var gotVersion = false
            var gotVerack = false
            var peerVersion = -1L
            var peerServices = 0L
            var peerStartHeight = 0L
            while (!gotVersion || !gotVerack) {
                val msg = readMessage(i)
                when (msg.command) {
                    "version" -> {
                        require(!gotVersion) { "duplicate version message" }
                        require(msg.payload.size >= 80) { "truncated version payload" }
                        peerVersion = uint32le(msg.payload, 0)
                        peerServices = uint64le(msg.payload, 4)
                        peerStartHeight = parseAdvertisedStartHeight(msg.payload)
                        require(peerVersion >= MIN_PROTOCOL_VERSION) { "peer protocol version too old" }
                        gotVersion = true
                        send("verack", byteArrayOf())
                    }
                    "verack" -> {
                        require(msg.payload.isEmpty()) { "verack payload must be empty" }
                        gotVerack = true
                    }
                    "ping" -> {
                        require(msg.payload.size == 8) { "invalid ping payload" }
                        send("pong", msg.payload)
                    }
                    "sendaddrv2", "wtxidrelay" ->
                        require(msg.payload.isEmpty()) { "unexpected capability payload" }
                    else -> { /* ignore other well-formed messages during handshake */ }
                }
            }
            // Keep the post-handshake stream blocking. A timeout in the middle of a
            // partially-read P2P frame would discard its prefix and desynchronize framing.
            // Closing the socket is the cancellation mechanism for the reader thread.
            s.soTimeout = 0
            return Handshake(
                peerVersion,
                peerServices,
                address.hostAddress ?: address.toString(),
                System.currentTimeMillis() / 1000L,
                peerStartHeight
            )
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    /** Request headers from a chain locator; hashes are serialized in internal/wire order. */
    fun requestHeaders(locatorHashesInternal: List<ByteArray>, stopHashInternal: ByteArray = ByteArray(32)) {
        send("getheaders", BitcoinP2pSync.buildGetHeaders(locatorHashesInternal, stopHashInternal))
    }

    /** Announce willingness to receive headers announcements. */
    fun requestHeadersAnnouncements() = send("sendheaders", byteArrayOf())

    /** Read one bounded, checksum-validated P2P frame on the caller's worker thread. */
    /**
     * Read one frame. A timeout while part-way through a frame closes the socket:
     * callers must never resume on a stream after losing a partial frame prefix.
     */
    fun receiveMessage(timeoutMs: Int = 0): BitcoinP2pCodec.Message {
        require(timeoutMs >= 0) { "timeout must be non-negative" }
        val activeSocket = socket ?: error("peer is not connected")
        val stream = input ?: error("peer is not connected")
        val previousTimeout = activeSocket.soTimeout
        if (timeoutMs > 0) activeSocket.soTimeout = timeoutMs
        try {
            return readMessage(stream)
        } catch (timeout: SocketTimeoutException) {
            close()
            throw SocketTimeoutException(
                "peer response timed out; connection closed to prevent partial-frame desynchronization"
            ).also { it.initCause(timeout) }
        } finally {
            if (socket === activeSocket && timeoutMs > 0) {
                try { activeSocket.soTimeout = previousTimeout } catch (_: Exception) { }
            }
        }
    }

    fun send(command: String, payload: ByteArray) {
        val frame = BitcoinP2pCodec.encode(command, payload, networkMagic)
        synchronized(outputLock) {
            val out = output ?: error("peer is not connected")
            out.write(frame)
            out.flush()
        }
    }

    private fun readMessage(stream: InputStream): BitcoinP2pCodec.Message {
        val header = ByteArray(24)
        readFully(stream, header)
        val size = uint32le(header, 16)
        require(size <= BitcoinP2pCodec.MAX_PAYLOAD_BYTES.toLong()) { "peer payload exceeds limit" }
        val frame = ByteArray(24 + size.toInt())
        System.arraycopy(header, 0, frame, 0, 24)
        if (size > 0) readFully(stream, frame, 24, size.toInt())
        return BitcoinP2pCodec.decode(frame, networkMagic)
    }

    private fun readFully(stream: InputStream, target: ByteArray, offset: Int = 0, length: Int = target.size) {
        var pos = offset
        val end = offset + length
        while (pos < end) {
            val count = stream.read(target, pos, end - pos)
            if (count < 0) throw EOFException("peer closed connection mid-message")
            if (count > 0) pos += count
        }
    }

    private fun buildVersionPayload(peer: InetAddress, port: Int): ByteArray {
        val out = ByteArrayOutputStream(128)
        writeUint32LE(out, PROTOCOL_VERSION.toLong())
        writeUint64LE(out, 0L) // no NODE_NETWORK service claim
        writeUint64LE(out, System.currentTimeMillis() / 1000L)
        writeNetworkAddress(out, peer, port)
        writeNetworkAddress(out, InetAddress.getByAddress(ByteArray(16)), MAINNET_PORT)
        out.write(ByteArray(8).also { SecureRandom().nextBytes(it) })
        val agent = p2pUserAgent().toByteArray(Charsets.US_ASCII)
        out.write(BitcoinP2pCodec.encodeCompactSize(agent.size.toLong()))
        out.write(agent)
        writeUint32LE(out, 0L) // height unknown until header sync
        out.write(0) // relay=false
        return out.toByteArray()
    }

    private fun writeNetworkAddress(out: ByteArrayOutputStream, address: InetAddress, port: Int) {
        writeUint64LE(out, 0L)
        val raw = address.address
        val ip = if (raw.size == 16) raw else ByteArray(16).also {
            it[10] = 0xff.toByte(); it[11] = 0xff.toByte()
            System.arraycopy(raw, 0, it, 12, 4)
        }
        out.write(ip)
        out.write((port ushr 8) and 0xff)
        out.write(port and 0xff)
    }

    private fun writeUint32LE(out: ByteArrayOutputStream, v: Long) {
        repeat(4) { out.write((v ushr (8 * it)).toInt() and 0xff) }
    }
    private fun writeUint64LE(out: ByteArrayOutputStream, v: Long) {
        repeat(8) { out.write((v ushr (8 * it)).toInt() and 0xff) }
    }
    private fun uint32le(b: ByteArray, o: Int): Long {
        require(o >= 0 && o <= b.size - 4) { "uint32 field is truncated" }
        var v = 0L
        repeat(4) { v = v or ((b[o + it].toLong() and 0xffL) shl (8 * it)) }
        return v
    }
    private fun uint64le(b: ByteArray, o: Int): Long {
        require(o >= 0 && o <= b.size - 8) { "uint64 field is truncated" }
        var v = 0L
        repeat(8) { v = v or ((b[o + it].toLong() and 0xffL) shl (8 * it)) }
        return v
    }

    @Synchronized
    override fun close() {
        synchronized(outputLock) {
            try { socket?.close() } catch (_: Exception) { }
            socket = null
            input = null
            output = null
        }
    }
}
