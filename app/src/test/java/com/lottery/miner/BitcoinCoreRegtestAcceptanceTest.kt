package com.lottery.miner

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end test against an isolated Bitcoin Core regtest node.
 *
 * It mines an app-built candidate, runs the same payout and relay preflight used
 * in production, announces it over a real Bitcoin P2P socket, serves Core's
 * getdata request, and verifies Core accepted that exact block into its chain.
 * The regtest network magic and relaxed PoW ceiling are test-only parameters.
 */
class BitcoinCoreRegtestAcceptanceTest {
    @Test
    fun appGeneratedBlockIsAcceptedByBitcoinCoreThroughTheProductionP2pRelayPath() {
        val rpcUrl = System.getenv("BITCOIN_CORE_REGTEST_RPC_URL")
        assumeTrue(
            "Bitcoin Core regtest RPC is not configured; this integration test is intentionally skipped",
            !rpcUrl.isNullOrBlank()
        )
        val rpc = BitcoinCoreRpc(
            rpcUrl = requireNotNull(rpcUrl),
            username = System.getenv("BITCOIN_CORE_REGTEST_RPC_USER") ?: "ci",
            password = System.getenv("BITCOIN_CORE_REGTEST_RPC_PASSWORD") ?: "ci-regtest-only"
        )
        val p2pPort = System.getenv("BITCOIN_CORE_REGTEST_P2P_PORT")?.toIntOrNull() ?: 18_444
        require(p2pPort in 1..65_535)

        val template = rpc.call(
            "getblocktemplate",
            JSONArray().put(JSONObject().put("rules", JSONArray().put("segwit")))
        ) as JSONObject
        assertEquals("regtest must start with an empty mempool", 0,
            template.getJSONArray("transactions").length())

        val height = template.getLong("height")
        val coinbaseValue = template.getLong("coinbasevalue")
        assertEquals(
            "empty-template coinbase value must equal the app's no-fee subsidy",
            BitcoinCoinbaseTemplate.subsidyForHeight(height),
            coinbaseValue
        )

        val previousHashInternal = decodeHex(template.getString("previousblockhash")).reversedArray()
        val version = template.getLong("version") and 0xffffffffL
        val timestamp = template.getLong("curtime")
        val bits = template.getString("bits").toLong(16)
        // This address is used only to obtain a standard Mainnet P2PKH output script;
        // the serialized output script is valid on regtest and no private key is used.
        val payoutAddress = "1BoatSLRHtKNngkdXEeobR76b53LETtpyT"
        val candidate = BitcoinCoinbaseTemplate.buildForRegtestIntegrationTests(
            height = height,
            previousHashInternal = previousHashInternal,
            version = version,
            timestamp = timestamp,
            bits = bits,
            payoutAddress = payoutAddress,
            extraNonce = byteArrayOf(0x52, 0x47, 0x54, 0x01)
        )

        val nonce = mineNonce(candidate)
        val blockBytes = candidate.serializeBlock(nonce)
        val header = BitcoinHeader.parseAndCheck(
            blockBytes.copyOfRange(0, 80),
            enforceMainnetPowLimit = false
        )

        // The Mainnet relay defaults must refuse a regtest target; only the explicit
        // test-only flag below may relax the Mainnet proof-of-work ceiling.
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            BitcoinP2pBlockRelay.prepareAnnouncement(blockBytes)
        }

        // Exercise the same complete payout audit invoked before Mainnet relay.
        val payout = BitcoinP2pBlockRelay.verifyCandidatePayoutForRegtest(
            blockBytes = blockBytes,
            expectedHeight = height,
            expectedHeaderPrefix = candidate.headerWithoutNonce.copyOfRange(0, 76),
            expectedCoinbaseTransaction = candidate.coinbaseTransaction,
            payoutAddress = payoutAddress
        )
        assertEquals(header.hashDisplay, payout.blockHash)
        assertEquals(coinbaseValue, payout.amountSats)

        // Keep inventory framing covered as a separate relay primitive; miner broadcast below uses block push.
        val announcement = BitcoinP2pBlockRelay.prepareAnnouncement(
            blockBytes,
            enforceMainnetPowLimit = false
        )
        assertEquals(header.hashDisplay, announcement.blockHash)
        val inventory = BitcoinP2pBlockRelay.parseInventoryPayload(announcement.payload)
        assertEquals(1, inventory.size)
        assertEquals(BitcoinP2pBlockRelay.MSG_BLOCK, inventory.single().type)
        assertTrue(inventory.single().hashInternal.contentEquals(header.hashInternal))

        // This is a real TCP P2P miner broadcast to Bitcoin Core. Bitcoin's
        // documented miner path is an unsolicited block push to a full-node peer;
        // this lightweight client must not falsely advertise NODE_NETWORK itself.
        BitcoinP2pPeer(
            connectTimeoutMs = 5_000,
            handshakeTimeoutMs = 10_000,
            networkMagic = BitcoinP2pCodec.REGTEST_MAGIC
        ).use { peer ->
            val handshake = peer.connectAndHandshake(InetAddress.getByName("127.0.0.1"), p2pPort)
            assertTrue("Bitcoin Core regtest must advertise block-serving capability", handshake.supportsBlockServing)
            val found = HundredLaneSha256dScanner.FoundBlock(
                nonce = nonce,
                blockBytes = blockBytes,
                totalHashes = nonce + 1L,
                elapsedSeconds = 1.0,
                hashesPerSecond = (nonce + 1L).toDouble()
            )
            val pushed = BitcoinP2pBlockRelay.pushUnsolicitedBlockForRegtest(found, peer)
            assertEquals(1, pushed.attemptedPeers)
            assertEquals(1, pushed.pushedPeers)
            assertTrue(pushed.failedPeers.isEmpty())
            val acceptedHash = awaitAcceptedBlockHash(rpc, height, header.hashDisplay)
            assertEquals("Bitcoin Core must accept the exact app-generated block from the P2P block message", header.hashDisplay, acceptedHash)

            // Prove the selected-tip-parent locator against a real Bitcoin Core P2P peer.
            // Asking from the candidate's parent must return the candidate header itself;
            // an empty headers response would not be sufficient proof of tip agreement.
            peer.requestHeaders(listOf(header.previousHash))
            var echoedHeaders: List<ByteArray>? = null
            repeat(8) {
                if (echoedHeaders != null) return@repeat
                val message = peer.receiveMessage(20_000)
                when (message.command) {
                    "headers" -> echoedHeaders = BitcoinP2pSync.parseHeaders(
                        message.payload,
                        verifyProofOfWork = false
                    )
                    "ping" -> {
                        assertEquals(8, message.payload.size)
                        peer.send("pong", message.payload)
                    }
                    else -> { /* ignore unrelated, checksum-validated P2P messages */ }
                }
            }
            val provedHeaders = requireNotNull(echoedHeaders) {
                "Bitcoin Core did not answer the selected-tip parent locator with headers"
            }
            assertTrue("parent locator response must echo the selected candidate header",
                provedHeaders.firstOrNull()?.contentEquals(header.raw) == true)

            val acceptedBlock = rpc.call("getblock", JSONArray().put(acceptedHash).put(1)) as JSONObject
            assertEquals(height, acceptedBlock.getLong("height"))
            assertEquals(1, acceptedBlock.getJSONArray("tx").length())
            assertEquals(acceptedHash, acceptedBlock.getString("hash"))
        }
    }


    @Test
    fun bitcoinCoreTemplateBuildsAndSubmitsAnExactBlockThroughJsonRpc() {
        val rpcUrl = System.getenv("BITCOIN_CORE_REGTEST_RPC_URL")
        assumeTrue(
            "Bitcoin Core regtest RPC is not configured; this integration test is intentionally skipped",
            !rpcUrl.isNullOrBlank()
        )
        val rpc = BitcoinCoreRpcClient(
            endpoint = requireNotNull(rpcUrl),
            username = System.getenv("BITCOIN_CORE_REGTEST_RPC_USER") ?: "ci",
            password = System.getenv("BITCOIN_CORE_REGTEST_RPC_PASSWORD") ?: "ci-regtest-only"
        )
        val templateJson = rpc.getBlockTemplate()
        val template = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(templateJson)
        val payoutAddress = "1BoatSLRHtKNngkdXEeobR76b53LETtpyT"
        val candidate = template.buildCandidate(
            payoutAddress = payoutAddress,
            extraNonce = byteArrayOf(0x4c, 0x4d, 0x33, 0x01, 0x02, 0x03, 0x04, 0x05),
            tag = "LotteryMiner/v3"
        )

        // BIP22 proposal pre-validation by Bitcoin Core: the exact assembled block (everything
        // except proof of work) must be acceptable, and a tampered Merkle root must be rejected.
        val proposal = candidate.serializeProposalBlock()
        assertEquals(
            "Bitcoin Core rejected the proposal assembled from its own template",
            null, rpc.proposeBlock(proposal)
        )
        val tampered = proposal.copyOf().also { it[36] = (it[36].toInt() xor 0x01).toByte() }
        assertTrue(
            "Bitcoin Core accepted a proposal with a corrupted Merkle root",
            rpc.proposeBlock(tampered) != null
        )

        var nonce: Long? = null
        for (value in 0L..128L) {
            try {
                BitcoinHeader.parseAndCheck(candidate.headerForNonce(value), enforceMainnetPowLimit = false)
                nonce = value
                break
            } catch (_: IllegalArgumentException) {
                // Regtest's easy target normally succeeds quickly; no Mainnet target is changed.
            }
        }
        val foundNonce = requireNotNull(nonce) {
            "Regtest target was not reached in 129 deterministic nonce attempts"
        }
        val blockBytes = candidate.serializeBlock(foundNonce)
        val expectedHash = candidate.hashDisplay(foundNonce)

        val rejection = rpc.submitBlock(blockBytes)
        assertEquals("Bitcoin Core rejected the block assembled from its own template", null, rejection)

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        var active = false
        var lastObserved = "block not yet visible at height ${template.height}"
        while (System.nanoTime() < deadline) {
            try {
                active = rpc.isInActiveChain(template.height, expectedHash)
                if (active) break
                lastObserved = "active-chain hash at height ${template.height} differs from ${expectedHash}"
            } catch (failure: Exception) {
                lastObserved = failure.message ?: failure.javaClass.simpleName
            }
            Thread.sleep(250L)
        }
        assertTrue("Bitcoin Core did not place the exact submitted block on its active chain: $lastObserved", active)

        val acceptedBlock = rpc.call("getblock", JSONArray().put(expectedHash).put(1)) as JSONObject
        assertEquals(template.height, acceptedBlock.getLong("height"))
        assertEquals(expectedHash, acceptedBlock.getString("hash"))
        assertEquals(candidate.transactionCount, acceptedBlock.getJSONArray("tx").length())
    }

    @Test
    fun bitcoinCoreLongPollReturnsNewTemplateWhenRegtestBlockAdvancesTip() {
        val rpcUrl = System.getenv("BITCOIN_CORE_REGTEST_RPC_URL")
        assumeTrue(
            "Bitcoin Core regtest RPC is not configured; this integration test is intentionally skipped",
            !rpcUrl.isNullOrBlank()
        )
        val rpc = BitcoinCoreRpcClient(
            endpoint = requireNotNull(rpcUrl),
            username = System.getenv("BITCOIN_CORE_REGTEST_RPC_USER") ?: "ci",
            password = System.getenv("BITCOIN_CORE_REGTEST_RPC_PASSWORD") ?: "ci-regtest-only"
        )
        val template = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(rpc.getBlockTemplate())
        val longPollId = template.longPollId
        assumeTrue("Bitcoin Core did not provide BIP22 longpollid", !longPollId.isNullOrBlank())

        val candidate = template.buildCandidate(
            payoutAddress = "1BoatSLRHtKNngkdXEeobR76b53LETtpyT",
            extraNonce = byteArrayOf(0x4c, 0x50, 0x01, 0x02, 0x03, 0x04),
            tag = "LotteryMiner/longpoll-test"
        )
        val nonce = (0L..128L).firstOrNull { value ->
            try {
                BitcoinHeader.parseAndCheck(candidate.headerForNonce(value), enforceMainnetPowLimit = false)
                true
            } catch (_: IllegalArgumentException) {
                false
            }
        } ?: throw AssertionError("Regtest target was not found for long-poll test")
        val blockBytes = candidate.serializeBlock(nonce)
        val expectedHash = candidate.hashDisplay(nonce)
        val request = rpc.newLongPollRequest(requireNotNull(longPollId))
        val result = AtomicReference<JSONObject?>(null)
        val failure = AtomicReference<Throwable?>(null)
        val completed = CountDownLatch(1)
        val thread = Thread({
            try {
                result.set(request.execute())
            } catch (problem: Throwable) {
                failure.set(problem)
            } finally {
                completed.countDown()
            }
        }, "regtest-longpoll-acceptance-test").apply { isDaemon = true }

        try {
            thread.start()
            val rejection = rpc.submitBlock(blockBytes)
            assertEquals("Regtest must accept the block built from its current template", null, rejection)
            assertTrue(
                "Bitcoin Core long-poll did not return an updated template after the tip advanced",
                completed.await(30, TimeUnit.SECONDS)
            )
            failure.get()?.let { throw AssertionError("Bitcoin Core long-poll request failed", it) }
            val refreshedJson = requireNotNull(result.get())
            val refreshed = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(refreshedJson)
            assertEquals(template.height + 1L, refreshed.height)
            assertEquals(expectedHash, refreshed.previousBlockHashDisplay)
            assertFalse(template.sameMiningWorkAs(refreshed))
        } finally {
            request.cancel()
            thread.interrupt()
            thread.join(2_000L)
        }
    }

    private fun awaitAcceptedBlockHash(rpc: BitcoinCoreRpc, height: Long, expectedHash: String): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        var lastFailure = "block not yet visible in active chain"
        while (System.nanoTime() < deadline) {
            try {
                val hash = rpc.call("getblockhash", JSONArray().put(height)) as String
                if (hash == expectedHash) return hash
                lastFailure = "active-chain hash at height $height was $hash, expected $expectedHash"
            } catch (failure: Exception) {
                lastFailure = failure.message ?: failure.javaClass.simpleName
            }
            Thread.sleep(250L)
        }
        throw AssertionError("Bitcoin Core did not accept the relayed candidate: $lastFailure")
    }

    private fun mineNonce(candidate: BitcoinCoinbaseTemplate.Candidate): Long {
        val sha256 = MessageDigest.getInstance("SHA-256")
        var nonce = 0L
        while (nonce <= 0xffffffffL) {
            val header = candidate.headerForNonce(nonce)
            val hash = sha256.digest(sha256.digest(header))
            if (BigInteger(1, hash.reversedArray()) <= candidate.target) return nonce
            nonce++
        }
        throw AssertionError("Regtest nonce space exhausted without meeting the template target")
    }

    private fun decodeHex(value: String): ByteArray {
        require(value.length % 2 == 0 && value.all { it in "0123456789abcdefABCDEF" })
        return ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    private class BitcoinCoreRpc(
        private val rpcUrl: String,
        private val username: String,
        private val password: String
    ) {
        fun call(method: String, params: JSONArray): Any {
            val connection = URL(rpcUrl).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 5_000
                connection.readTimeout = 15_000
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                val credentials = Base64.getEncoder().encodeToString(
                    "$username:$password".toByteArray(Charsets.UTF_8)
                )
                connection.setRequestProperty("Authorization", "Basic $credentials")
                val request = JSONObject()
                    .put("jsonrpc", "1.0")
                    .put("id", "lottery-miner-regtest")
                    .put("method", method)
                    .put("params", params)
                    .toString()
                connection.outputStream.use { it.write(request.toByteArray(Charsets.UTF_8)) }
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val responseText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                check(status in 200..299) {
                    "Bitcoin Core RPC $method failed with HTTP $status: $responseText"
                }
                val response = JSONObject(responseText)
                val error = response.opt("error")
                check(error == null || error == JSONObject.NULL) {
                    "Bitcoin Core RPC $method returned error: $error"
                }
                return response.get("result")
            } finally {
                connection.disconnect()
            }
        }
    }
}
