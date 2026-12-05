package com.lottery.miner

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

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
        val payout = BitcoinP2pBlockRelay.verifyCandidatePayout(
            blockBytes = blockBytes,
            expectedHeight = height,
            expectedHeaderPrefix = candidate.headerWithoutNonce.copyOfRange(0, 76),
            expectedCoinbaseTransaction = candidate.coinbaseTransaction,
            payoutAddress = payoutAddress,
            enforceMainnetPowLimit = false
        )
        assertEquals(header.hashDisplay, payout.blockHash)
        assertEquals(coinbaseValue, payout.amountSats)

        // Exercise the same block structure validation and inventory encoding as announce().
        val announcement = BitcoinP2pBlockRelay.prepareAnnouncement(
            blockBytes,
            enforceMainnetPowLimit = false
        )
        assertEquals(header.hashDisplay, announcement.blockHash)
        val inventory = BitcoinP2pBlockRelay.parseInventoryPayload(announcement.payload)
        assertEquals(1, inventory.size)
        assertEquals(BitcoinP2pBlockRelay.MSG_BLOCK, inventory.single().type)
        assertTrue(inventory.single().hashInternal.contentEquals(header.hashInternal))

        // This is a real TCP P2P session with Bitcoin Core, not submitblock RPC.
        BitcoinP2pPeer(
            connectTimeoutMs = 5_000,
            handshakeTimeoutMs = 10_000,
            networkMagic = BitcoinP2pCodec.REGTEST_MAGIC
        ).use { peer ->
            peer.connectAndHandshake(InetAddress.getByName("127.0.0.1"), p2pPort)
            peer.send("inv", announcement.payload)
            val request = awaitMatchingGetData(peer, header.hashInternal, blockBytes)
            assertTrue(
                "Core's getdata request did not match the candidate block",
                BitcoinP2pBlockRelay.serveGetData(
                    peer,
                    request,
                    blockBytes,
                    enforceMainnetPowLimit = false
                )
            )
        }

        val acceptedHash = awaitAcceptedBlockHash(rpc, height, header.hashDisplay)
        assertEquals("Core's active-chain block hash must equal the relayed candidate", header.hashDisplay, acceptedHash)
        val acceptedBlock = rpc.call("getblock", JSONArray().put(acceptedHash).put(1)) as JSONObject
        assertEquals(height, acceptedBlock.getLong("height"))
        assertEquals(1, acceptedBlock.getJSONArray("tx").length())
        assertEquals(acceptedHash, acceptedBlock.getString("hash"))
    }

    private fun awaitMatchingGetData(
        peer: BitcoinP2pPeer,
        expectedHashInternal: ByteArray,
        candidateBlockForHeaderResponse: ByteArray
    ): ByteArray {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                .coerceIn(1L, 30_000L).toInt()
            val message = peer.receiveMessage(timeoutMs = remainingMillis)
            when (message.command) {
                "ping" -> {
                    require(message.payload.size == 8) { "Core sent malformed ping" }
                    peer.send("pong", message.payload)
                }
                "getheaders" -> {
                    val response = BitcoinP2pBlockRelay.prepareHeadersResponse(
                        message.payload,
                        candidateBlockForHeaderResponse,
                        enforceMainnetPowLimit = false
                    )
                    peer.send("headers", response.payload)
                }
                "getdata" -> {
                    val items = BitcoinP2pBlockRelay.parseInventoryPayload(message.payload)
                    if (items.any {
                        it.type == BitcoinP2pBlockRelay.MSG_BLOCK ||
                            it.type == BitcoinP2pBlockRelay.MSG_WITNESS_BLOCK
                    } && items.any { it.hashInternal.contentEquals(expectedHashInternal) }) {
                        return message.payload
                    }
                }
                "reject" -> {
                    val reject = BitcoinP2pCodec.parseRejectPayload(message.payload)
                    throw AssertionError(
                        "Bitcoin Core rejected ${reject.message} (${reject.code}): ${reject.reason}"
                    )
                }
                else -> Unit // Version/capability and unrelated messages are not block acceptance.
            }
        }
        throw AssertionError("Bitcoin Core did not request the announced block within 30 seconds")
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
