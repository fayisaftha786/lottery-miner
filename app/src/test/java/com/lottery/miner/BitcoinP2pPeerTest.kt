package com.lottery.miner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.net.InetAddress

class BitcoinP2pPeerTest {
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
}
