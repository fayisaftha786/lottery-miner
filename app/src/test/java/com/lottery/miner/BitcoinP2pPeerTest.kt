package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.net.InetAddress

class BitcoinP2pPeerTest {
    @Test fun miningGateRequiresIndependentQuorumAndAtLeastOneBlockServingPeer() {
        assertEquals(false, P2pMiningPeerGate.hasRequiredPeers(0, 2, 0))
        assertEquals(false, P2pMiningPeerGate.hasRequiredPeers(1, 2, 1))
        assertEquals(false, P2pMiningPeerGate.hasRequiredPeers(2, 2, 0))
        assertEquals(true, P2pMiningPeerGate.hasRequiredPeers(2, 2, 1))
        assertEquals(true, P2pMiningPeerGate.hasRequiredPeers(5, 2, 2))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            P2pMiningPeerGate.hasRequiredPeers(2, 2, 3)
        }
    }

    @Test fun blockRelayCapabilityRequiresFullOrLimitedNetworkService() {
        val full = BitcoinP2pPeer.Handshake(
            peerVersion = BitcoinP2pPeer.MIN_PROTOCOL_VERSION.toLong(),
            peerServices = BitcoinP2pPeer.NODE_NETWORK,
            peerAddress = "127.0.0.1",
            connectedAt = 1L
        )
        val limited = full.copy(peerServices = BitcoinP2pPeer.NODE_NETWORK_LIMITED)
        val client = full.copy(peerServices = 0L)

        assertEquals(true, full.supportsBlockServing)
        assertEquals(true, limited.supportsBlockServing)
        assertEquals(false, client.supportsBlockServing)
    }

    @Test fun ipv6AddressesInSame32BitPrefixShareNetworkGroup() {
        val a = InetAddress.getByName("2600:1900:4080:bb0d::")
        val b = InetAddress.getByName("2600:1900:4020:9476::")
        val c = InetAddress.getByName("2601:1900:4020:9476::")
        assertEquals(BitcoinP2pPeer.networkGroupKey(a), BitcoinP2pPeer.networkGroupKey(b))
        assertNotEquals(BitcoinP2pPeer.networkGroupKey(a), BitcoinP2pPeer.networkGroupKey(c))
    }

    @Test fun ipv4AddressesAreGroupedByFirstTwoOctets() {
        val a = InetAddress.getByName("8.8.8.8")
        val b = InetAddress.getByName("8.8.4.4")
        val c = InetAddress.getByName("1.1.1.1")
        assertEquals(BitcoinP2pPeer.networkGroupKey(a), BitcoinP2pPeer.networkGroupKey(b))
        assertNotEquals(BitcoinP2pPeer.networkGroupKey(a), BitcoinP2pPeer.networkGroupKey(c))
    }

    @Test fun candidateSelectionKeepsDiverseGroupsAndAddsBoundedFallbackAddresses() {
        fun ip(a: Int, b: Int, c: Int, d: Int) = InetAddress.getByAddress(
            byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())
        )
        val seedOne = listOf(ip(8, 8, 8, 8), ip(8, 8, 4, 4), ip(9, 9, 9, 9))
        val seedTwo = listOf(ip(1, 1, 1, 1), ip(4, 4, 4, 4), ip(8, 8, 3, 3))
        val seedThree = listOf(ip(9, 9, 0, 1), ip(2, 2, 2, 2))

        val selected = BitcoinP2pPeer.selectCandidates(
            bySeed = listOf(seedOne, seedTwo, seedThree),
            max = 8,
            maxNetworkGroups = 3,
            maxPerNetworkGroup = 2
        )

        val groups = selected.map { BitcoinP2pPeer.networkGroupKey(it) }
        assertEquals(listOf("v4:8.8", "v4:8.8", "v4:1.1", "v4:9.9", "v4:9.9"), groups)
        assertEquals(3, groups.distinct().size)
        assertEquals(2, groups.groupingBy { it }.eachCount().getValue("v4:8.8"))
        assertEquals(2, groups.groupingBy { it }.eachCount().getValue("v4:9.9"))
    }

    @Test fun candidateSelectionDeduplicatesAddressesAcrossSeedsAndHonorsLimits() {
        fun ip(a: Int, b: Int, c: Int, d: Int) = InetAddress.getByAddress(
            byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())
        )
        val shared = ip(8, 8, 8, 8)
        val selected = BitcoinP2pPeer.selectCandidates(
            bySeed = listOf(listOf(shared, ip(1, 1, 1, 1)), listOf(shared, ip(1, 1, 2, 2))),
            max = 3,
            maxNetworkGroups = 2,
            maxPerNetworkGroup = 1
        )

        assertEquals(2, selected.size)
        assertEquals(2, selected.map { it.hostAddress }.distinct().size)
        assertEquals(2, selected.map { BitcoinP2pPeer.networkGroupKey(it) }.distinct().size)
    }

    @Test fun parsesPeerAdvertisedStartHeightAfterVariableLengthUserAgent() {
        val height = 979_015L
        val userAgent = "Satoshi:27.0".toByteArray(Charsets.US_ASCII)
        val payload = ByteArray(80) +
            BitcoinP2pCodec.encodeCompactSize(userAgent.size.toLong()) +
            userAgent +
            ByteArray(4) { (height ushr (8 * it)).toByte() } +
            byteArrayOf(0)

        assertEquals(height, BitcoinP2pPeer.parseAdvertisedStartHeight(payload))
    }

    @Test fun rejectsVersionPayloadWithoutAdvertisedStartHeight() {
        val truncated = ByteArray(80) + BitcoinP2pCodec.encodeCompactSize(0L)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pPeer.parseAdvertisedStartHeight(truncated)
        }
    }

    @Test fun rejectsOversizedVersionUserAgent() {
        val payload = ByteArray(80) + BitcoinP2pCodec.encodeCompactSize(257L) + ByteArray(257 + 4)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pPeer.parseAdvertisedStartHeight(payload)
        }
    }

    @Test fun peerHeightGateRejectsBothStaleAndUnbackedAheadPeers() {
        assertEquals(true, P2pPeerHeightGate.hasAcceptableLag(979_015L, 979_000L, 144L))
        assertEquals(true, P2pPeerHeightGate.hasAcceptableLag(978_856L, 979_000L, 144L))
        assertEquals(true, P2pPeerHeightGate.hasAcceptableLag(979_000L, 979_000L, 144L))
        assertEquals(false, P2pPeerHeightGate.hasAcceptableLag(978_855L, 979_000L, 144L))
        assertEquals(false, P2pPeerHeightGate.hasAcceptableLag(979_145L, 979_000L, 144L))
        assertEquals(6_007L, P2pPeerHeightGate.heightDistance(985_098L, 979_091L))
        assertEquals(false, P2pPeerHeightGate.hasAcceptableLag(985_098L, 979_091L, 144L))
        assertEquals(true, P2pPeerHeightGate.couldBeAtOrAheadOfTip(985_098L, 979_091L, 12L))
        assertEquals(false, P2pPeerHeightGate.couldBeAtOrAheadOfTip(636_000L, 979_091L, 12L))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            P2pPeerHeightGate.hasAcceptableLag(-1L, 979_000L, 144L)
        }
    }

    @Test fun p2pUserAgentTracksTheBuiltAppVersion() {
        assertEquals(
            "/LotteryMiner:${BuildConfig.VERSION_NAME}-p2p/",
            BitcoinP2pPeer.p2pUserAgent()
        )
    }

    @Test fun p2pUserAgentRejectsUnsafeVersionText() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pPeer.p2pUserAgent("3.0.1/evil")
        }
    }
}
