package com.lottery.miner

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Base64

/**
 * End-to-end consensus acceptance test against a real Bitcoin Core regtest node.
 *
 * The test is opt-in outside CI. The build workflow starts an isolated regtest
 * node and supplies its local RPC endpoint and disposable credentials.
 */
class BitcoinCoreRegtestAcceptanceTest {
    @Test
    fun appGeneratedCoinbaseOnlyBlockIsAcceptedByBitcoinCore() {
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

        val template = rpc.call(
            "getblocktemplate",
            JSONArray().put(JSONObject().put("rules", JSONArray().put("segwit")))
        ) as JSONObject

        val transactions = template.getJSONArray("transactions")
        assertEquals("regtest must start with an empty mempool", 0, transactions.length())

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

        // A public, well-known Mainnet address is used only to obtain a standard
        // P2PKH script. Address prefixes are not serialized into a Bitcoin block;
        // Core validates the output script on regtest, not its textual address.
        val candidate = BitcoinCoinbaseTemplate.buildForRegtestIntegrationTests(
            height = height,
            previousHashInternal = previousHashInternal,
            version = version,
            timestamp = timestamp,
            bits = bits,
            payoutAddress = "1BoatSLRHtKNngkdXEeobR76b53LETtpyT",
            extraNonce = byteArrayOf(0x52, 0x47, 0x54, 0x01)
        )

        val nonce = mineNonce(candidate)
        val blockBytes = candidate.serializeBlock(nonce)
        val parsedHeader = BitcoinHeader.parseAndCheck(
            blockBytes.copyOfRange(0, 80),
            enforceMainnetPowLimit = false
        )

        val submitResult = rpc.call("submitblock", JSONArray().put(encodeHex(blockBytes)))
        assertEquals("Bitcoin Core rejected the app-generated block", JSONObject.NULL, submitResult)

        val acceptedHash = rpc.call("getblockhash", JSONArray().put(height)) as String
        assertEquals("Core's active-chain block hash must equal the candidate header", parsedHeader.hashDisplay, acceptedHash)
        val acceptedBlock = rpc.call("getblock", JSONArray().put(acceptedHash).put(1)) as JSONObject
        assertEquals(height, acceptedBlock.getLong("height"))
        assertEquals(1, acceptedBlock.getJSONArray("tx").length())
        assertNotNull(acceptedBlock.getString("hash"))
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

    private fun encodeHex(value: ByteArray): String =
        value.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private class BitcoinCoreRpc(
        private val rpcUrl: String,
        private val username: String,
        private val password: String
    ) {
        fun call(method: String, params: JSONArray): Any {
            val connection = URL(rpcUrl).openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.connectTimeout = 5_000
            connection.readTimeout = 15_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val credentials = Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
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
            connection.disconnect()
            check(status in 200..299) { "Bitcoin Core RPC $method failed with HTTP $status: $responseText" }

            val response = JSONObject(responseText)
            val error = response.opt("error")
            check(error == null || error == JSONObject.NULL) { "Bitcoin Core RPC $method returned error: $error" }
            return response.get("result")
        }
    }
}
