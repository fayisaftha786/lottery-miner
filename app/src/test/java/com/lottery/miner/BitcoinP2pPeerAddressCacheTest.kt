package com.lottery.miner

import java.io.File
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BitcoinP2pPeerAddressCacheTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun remembersMostRecentHandshakeFirstAndDeduplicatesAddresses() {
        val cache = BitcoinP2pPeerAddressCache(File(temporaryFolder.newFolder(), "peers.txt"))

        assertTrue(cache.remember("8.8.8.8"))
        assertTrue(cache.remember("1.1.1.1"))
        assertEquals(listOf("1.1.1.1", "8.8.8.8"), cache.load().map { it.hostAddress })

        assertTrue(cache.remember("8.8.8.8"))
        assertEquals(listOf("8.8.8.8", "1.1.1.1"), cache.load().map { it.hostAddress })
    }

    @Test
    fun acceptsCanonicalIpv4AndIpv6LiteralsButRejectsHostnamesAndShorthand() {
        val cache = BitcoinP2pPeerAddressCache(File(temporaryFolder.newFolder(), "peers.txt"))
        val ipv6 = InetAddress.getByName("2606:4700:4700::1111").hostAddress

        assertTrue(cache.remember("8.8.8.8"))
        assertTrue(cache.remember("2606:4700:4700::1111"))
        assertFalse(cache.remember("cafe"))
        assertFalse(cache.remember("127.1"))
        assertFalse(cache.remember("999.1.1.1"))
        assertEquals(listOf(ipv6, "8.8.8.8"), cache.load().map { it.hostAddress })
    }

    @Test
    fun filtersMalformedAndNonRoutableEntriesWhenLoading() {
        val file = File(temporaryFolder.newFolder(), "peers.txt")
        val ipv6 = InetAddress.getByName("2606:4700:4700::1111").hostAddress
        file.writeText(
            listOf(
                "8.8.8.8",
                "cafe",
                "127.0.0.1",
                "169.254.1.1",
                "224.0.0.1",
                "::1",
                "::",
                "ff02::1",
                "2606:4700:4700::1111",
                "1.1.1.1"
            ).joinToString("\n")
        )

        val loaded = BitcoinP2pPeerAddressCache(file).load().map { it.hostAddress }
        assertEquals(listOf("8.8.8.8", ipv6, "1.1.1.1"), loaded)
    }

    @Test
    fun cacheIsBoundedAndNewestEntriesAreRetained() {
        val file = File(temporaryFolder.newFolder(), "peers.txt")
        val cache = BitcoinP2pPeerAddressCache(file, maxEntries = 3, maxReadLines = 8)

        listOf("1.1.1.1", "2.2.2.2", "3.3.3.3", "4.4.4.4").forEach {
            assertTrue(cache.remember(it))
        }

        assertEquals(listOf("4.4.4.4", "3.3.3.3", "2.2.2.2"), cache.load().map { it.hostAddress })
    }

    @Test
    fun readsOnlyTheConfiguredNumberOfLines() {
        val file = File(temporaryFolder.newFolder(), "peers.txt")
        file.writeText("8.8.8.8\n1.1.1.1\n9.9.9.9\n4.4.4.4\n")
        val cache = BitcoinP2pPeerAddressCache(file, maxEntries = 8, maxReadLines = 3)

        assertEquals(listOf("8.8.8.8", "1.1.1.1", "9.9.9.9"), cache.load().map { it.hostAddress })
    }

    @Test
    fun failedReplacementDoesNotDeleteExistingCacheDirectory() {
        val parent = temporaryFolder.newFolder()
        val target = File(parent, "peers.txt")
        assertTrue(target.mkdir())
        val cache = BitcoinP2pPeerAddressCache(target)

        assertFalse(cache.remember("8.8.8.8"))
        assertTrue(target.isDirectory)
        assertFalse(File(parent, "peers.txt.tmp").exists())
    }

    @Test
    fun failedPeerIsEvictedAndQuarantinedAcrossCacheInstancesUntilCooldownExpires() {
        val file = File(temporaryFolder.newFolder(), "peers.txt")
        var now = 1_000L
        val cache = BitcoinP2pPeerAddressCache(file, nowMillis = { now })

        assertTrue(cache.remember("8.8.8.8"))
        assertTrue(cache.remember("1.1.1.1"))
        assertEquals(120_000L, cache.markFailed("8.8.8.8"))

        assertTrue(cache.isQuarantined("8.8.8.8"))
        assertEquals(listOf("1.1.1.1"), cache.load().map { it.hostAddress })

        // A new object models an app/process restart; quarantine is persisted on disk.
        val afterRestart = BitcoinP2pPeerAddressCache(file, nowMillis = { now })
        assertTrue(afterRestart.isQuarantined("8.8.8.8"))
        assertEquals(listOf("1.1.1.1"), afterRestart.load().map { it.hostAddress })

        now += 120_001L
        assertFalse(afterRestart.isQuarantined("8.8.8.8"))
        // Expiry permits DNS discovery again; it does not permanently ban the IP.
    }

    @Test
    fun repeatedFailuresIncreaseCooldownAndSuccessfulHandshakeClearsIt() {
        val file = File(temporaryFolder.newFolder(), "peers.txt")
        var now = 10_000L
        val cache = BitcoinP2pPeerAddressCache(file, nowMillis = { now })

        assertEquals(120_000L, cache.markFailed("8.8.8.8"))
        now += 120_001L
        val afterFirstExpiryRestart = BitcoinP2pPeerAddressCache(file, nowMillis = { now })
        assertFalse(afterFirstExpiryRestart.isQuarantined("8.8.8.8"))
        assertEquals(240_000L, afterFirstExpiryRestart.markFailed("8.8.8.8"))
        now += 240_001L
        val afterSecondExpiryRestart = BitcoinP2pPeerAddressCache(file, nowMillis = { now })
        assertFalse(afterSecondExpiryRestart.isQuarantined("8.8.8.8"))
        assertEquals(480_000L, afterSecondExpiryRestart.markFailed("8.8.8.8"))
        assertTrue(cache.isQuarantined("8.8.8.8"))

        assertTrue(cache.remember("8.8.8.8"))
        assertFalse(cache.isQuarantined("8.8.8.8"))
        assertEquals(listOf("8.8.8.8"), cache.load().map { it.hostAddress })
    }

    @Test
    fun repeatedFailureCooldownIsCapped() {
        val file = File(temporaryFolder.newFolder(), "peers.txt")
        var now = 50_000L
        val cache = BitcoinP2pPeerAddressCache(
            file = file,
            failureCooldownMaxMs = 300_000L,
            nowMillis = { now }
        )

        assertEquals(120_000L, cache.markFailed("8.8.8.8"))
        now += 120_001L
        assertEquals(240_000L, cache.markFailed("8.8.8.8"))
        now += 240_001L
        assertEquals(300_000L, cache.markFailed("8.8.8.8"))
        now += 300_001L
        assertEquals(300_000L, cache.markFailed("8.8.8.8"))
    }

    @Test
    fun failedQuarantinePersistenceStillEvictsEndpointFromHandshakeCache() {
        val parent = temporaryFolder.newFolder()
        val peers = File(parent, "peers.txt")
        peers.writeText("8.8.8.8\\n1.1.1.1\\n")
        val quarantineDirectory = File(parent, "peers.txt.cooldown")
        assertTrue(quarantineDirectory.mkdirs() || quarantineDirectory.isDirectory)

        val cache = BitcoinP2pPeerAddressCache(peers)
        assertEquals(null, cache.markFailed("8.8.8.8"))
        assertEquals(listOf("1.1.1.1"), cache.load().map { it.hostAddress })
    }

    @Test
    fun malformedQuarantineEntriesAreIgnoredWithoutBlockingValidCacheEntries() {
        val parent = temporaryFolder.newFolder()
        val peers = File(parent, "peers.txt")
        peers.writeText("8.8.8.8\n1.1.1.1\n")
        File(parent, "peers.txt.cooldown").writeText(
            "not-an-ip|1|9999999999999\n" +
                "8.8.8.8|invalid|9999999999999\n" +
                "1.1.1.1|2|1\n"
        )
        val cache = BitcoinP2pPeerAddressCache(peers, nowMillis = { 100L })

        assertEquals(listOf("8.8.8.8", "1.1.1.1"), cache.load().map { it.hostAddress })
        assertFalse(cache.isQuarantined("8.8.8.8"))
        assertFalse(cache.isQuarantined("1.1.1.1"))
    }
}
