package com.lottery.miner

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest

class BitcoinCoreBlockTemplateTest {
    private val payout = "1BoatSLRHtKNngkdXEeobR76b53LETtpyT"

    @Test fun parsesAndBuildsWitnessAwareEmptyTemplate() {
        val json = templateJson(emptyList())
        val template = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(json)
        val candidate = template.buildCandidate(payout, byteArrayOf(1, 2, 3, 4))
        assertEquals(1, candidate.transactionCount)
        assertEquals(80, candidate.headerWithoutNonce.size)
        assertEquals(0x207fffffL, template.bits)
        assertEquals(5_000_000_000L, template.coinbaseValueSats)
        // marker+flag follow the 4-byte tx version; the coinbase has a BIP141 reserved value.
        assertEquals(0, candidate.coinbaseTransaction[4].toInt())
        assertEquals(1, candidate.coinbaseTransaction[5].toInt())

        val nonce = findRegtestNonce(candidate)
        val block = candidate.serializeBlock(nonce)
        assertArrayEquals(candidate.headerForNonce(nonce), block.copyOfRange(0, 80))
        assertTrue(block.size > candidate.coinbaseTransaction.size + 80)
        assertEquals(candidate.hashDisplay(nonce), BitcoinHeader.parseAndCheck(block.copyOfRange(0, 80), false).hashDisplay)
    }

    @Test fun validatesTransactionIdsAndBuildsFullTemplateMerkleRoot() {
        val tx = simpleNonWitnessTransaction()
        val txid = hashDisplay(sha256d(tx))
        val item = JSONObject()
            .put("data", toHex(tx))
            .put("txid", txid)
            .put("hash", txid)
            .put("fee", 1_000L)
            .put("weight", tx.size * 4)
            .put("depends", JSONArray())
        val template = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(templateJson(listOf(item)))
        assertEquals(1_000L, template.coinbaseValueSats - BitcoinCoinbaseTemplate.subsidyForHeight(100))
        val candidate = template.buildCandidate(payout, byteArrayOf(9, 8, 7, 6))
        assertEquals(2, candidate.transactionCount)
        val nonce = findRegtestNonce(candidate)
        val block = candidate.serializeBlock(nonce)
        assertTrue(block.size > tx.size)
        assertTrue(candidate.headerWithoutNonce.copyOfRange(36, 68).any { it.toInt() != 0 })
    }

    @Test fun exposesFeeTransactionAndWeightTelemetryFromTheTemplate() {
        val tx = simpleNonWitnessTransaction()
        val txid = hashDisplay(sha256d(tx))
        val item = JSONObject()
            .put("data", toHex(tx))
            .put("txid", txid)
            .put("hash", txid)
            .put("fee", 1_000L)
            .put("weight", tx.size * 4)
            .put("depends", JSONArray())
        val template = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(templateJson(listOf(item)))
        assertEquals(1, template.transactionCount)
        assertEquals(1_000L, template.totalFeesSats)
        assertEquals(tx.size * 4L, template.totalTransactionWeight)
        assertEquals(BitcoinCoinbaseTemplate.subsidyForHeight(100), template.subsidySats)
        assertEquals(template.coinbaseValueSats, template.subsidySats + template.totalFeesSats)

        val empty = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(templateJson(emptyList()))
        assertEquals(0, empty.transactionCount)
        assertEquals(0L, empty.totalFeesSats)
        assertEquals(0L, empty.totalTransactionWeight)
    }

    @Test fun proposalBlockIsTheExactBlockWithNonceZeroAndNoPowRequirement() {
        val tx = simpleNonWitnessTransaction()
        val txid = hashDisplay(sha256d(tx))
        val item = JSONObject()
            .put("data", toHex(tx)).put("txid", txid).put("hash", txid)
            .put("fee", 1_000L).put("weight", tx.size * 4).put("depends", JSONArray())
        val template = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(templateJson(listOf(item)))
        val candidate = template.buildCandidate(payout, byteArrayOf(9, 8, 7, 6))

        val proposal = candidate.serializeProposalBlock()
        assertArrayEquals(candidate.headerForNonce(0L), proposal.copyOfRange(0, 80))
        assertEquals(0, proposal[76].toInt()); assertEquals(0, proposal[77].toInt())
        assertEquals(0, proposal[78].toInt()); assertEquals(0, proposal[79].toInt())

        // Identical to the real block except for the 4 nonce bytes.
        val nonce = findRegtestNonce(candidate)
        val real = candidate.serializeBlock(nonce)
        assertEquals(real.size, proposal.size)
        for (i in real.indices) {
            if (i in 76..79) continue
            assertEquals("byte $i differs between proposal and real block", real[i], proposal[i])
        }
    }

    @Test fun longPollIdAloneDoesNotChangeTheSerializedMiningWork() {
        val first = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(
            templateJson(emptyList()).put("longpollid", "poll-a")
        )
        val second = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(
            templateJson(emptyList()).put("longpollid", "poll-b")
        )
        assertTrue(first.sameMiningWorkAs(second))
    }

    @Test fun changedParentOrVersionInvalidatesWorkButCurtimeRefreshDoesNot() {
        val original = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(templateJson(emptyList()))
        val changedParent = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(
            templateJson(emptyList()).put("previousblockhash", "11".repeat(32))
        )
        val changedTime = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(
            templateJson(emptyList()).put("curtime", 1_800_000_001L)
        )
        val changedVersion = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(
            templateJson(emptyList()).put("version", 0x20000001L)
        )
        assertFalse(original.sameMiningWorkAs(changedParent))
        assertTrue(original.sameMiningWorkAs(changedTime))
        assertFalse(original.sameMiningWorkAs(changedVersion))
    }

    @Test fun changedMempoolTransactionFeeInvalidatesMiningWorkIdentity() {
        val tx = simpleNonWitnessTransaction()
        val txid = hashDisplay(sha256d(tx))
        val item = JSONObject()
            .put("data", toHex(tx))
            .put("txid", txid)
            .put("hash", txid)
            .put("fee", 1_000L)
            .put("weight", tx.size * 4)
            .put("depends", JSONArray())
        val changedFee = JSONObject(item.toString()).put("fee", 1_001L)
        val original = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(templateJson(listOf(item)))
        val updated = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(templateJson(listOf(changedFee)))
        assertFalse(original.sameMiningWorkAs(updated))
    }

    @Test fun rejectsTransactionIdThatDoesNotMatchSerializedBytes() {
        val tx = simpleNonWitnessTransaction()
        val bad = JSONObject()
            .put("data", toHex(tx))
            .put("txid", "00".repeat(32))
            .put("hash", "00".repeat(32))
            .put("fee", 0)
            .put("weight", tx.size * 4)
            .put("depends", JSONArray())
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinCoreBlockTemplate.fromJsonForRegtestTests(templateJson(listOf(bad)))
        }
    }

    @Test fun rejectsMismatchedWitnessCommitment() {
        val json = templateJson(emptyList()).put("default_witness_commitment", "6a24aa21a9ed" + "00".repeat(32))
        val template = BitcoinCoreBlockTemplate.fromJsonForRegtestTests(json)
        assertThrows(IllegalArgumentException::class.java) {
            template.buildCandidate(payout, byteArrayOf(1, 2, 3))
        }
    }

    @Test fun rejectsForwardTransactionDependencies() {
        val tx = simpleNonWitnessTransaction()
        val id = hashDisplay(sha256d(tx))
        val item = JSONObject()
            .put("data", toHex(tx))
            .put("txid", id)
            .put("hash", id)
            .put("fee", 0)
            .put("weight", tx.size * 4)
            .put("depends", JSONArray().put(1))
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinCoreBlockTemplate.fromJsonForRegtestTests(templateJson(listOf(item)))
        }
    }

    private fun templateJson(items: List<JSONObject>): JSONObject {
        val witnessLeaves = listOf(ByteArray(32)) + items.map { item ->
            decodeHex(item.getString("hash")).reversedArray()
        }
        val witnessRoot = merkleRoot(witnessLeaves)
        val commitment = sha256d(witnessRoot + ByteArray(32))
        return JSONObject()
            .put("height", 100)
            .put("previousblockhash", "00".repeat(32))
            .put("version", 0x20000000L)
            .put("curtime", 1_800_000_000L)
            .put("mintime", 1_700_000_000L)
            .put("maxtime", 1_900_000_000L)
            .put("bits", "207fffff")
            .put("target", BitcoinHeader.compactToTarget(0x207fffffL).toString(16).padStart(64, '0'))
            .put("coinbasevalue", 5_000_000_000L + items.sumOf { it.optLong("fee", 0L) })
            .put("coinbaseaux", JSONObject().put("flags", ""))
            .put("default_witness_commitment", "6a24aa21a9ed" + toHex(commitment))
            .put("transactions", JSONArray().apply { items.forEach { put(it) } })
    }

    private fun simpleNonWitnessTransaction(): ByteArray {
        val out = ArrayList<Byte>()
        fun addHex(hex: String) { hex.chunked(2).forEach { out.add(it.toInt(16).toByte()) } }
        addHex("01000000") // version
        addHex("01") // one input
        repeat(32) { out.add(0) }
        addHex("ffffffff") // previous output index
        addHex("00") // empty scriptSig
        addHex("ffffffff") // sequence
        addHex("01") // one output
        addHex("0000000000000000") // zero satoshis
        addHex("00") // empty scriptPubKey
        addHex("00000000") // locktime
        return out.toByteArray()
    }

    private fun findRegtestNonce(candidate: BitcoinCoreBlockTemplate.Candidate): Long {
        for (nonce in 0L..128L) {
            try {
                BitcoinHeader.parseAndCheck(candidate.headerForNonce(nonce), false)
                return nonce
            } catch (_: IllegalArgumentException) { }
        }
        throw AssertionError("Easy regtest target was not found in 129 attempts")
    }

    private fun merkleRoot(input: List<ByteArray>): ByteArray {
        var level = input
        while (level.size > 1) {
            val next = ArrayList<ByteArray>()
            var i = 0
            while (i < level.size) {
                val right = if (i + 1 < level.size) level[i + 1] else level[i]
                next.add(sha256d(level[i] + right))
                i += 2
            }
            level = next
        }
        return level.single()
    }

    private fun sha256d(data: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(digest.digest(data))
    }

    private fun decodeHex(value: String): ByteArray =
        ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }

    private fun hashDisplay(internalHash: ByteArray) = toHex(internalHash.reversedArray())

    private fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

class BitcoinCoreRpcClientSecurityTest {
    @Test fun cancelledLongPollDoesNotOpenAnRpcConnection() {
        val rpc = BitcoinCoreRpcClient("http://127.0.0.1:18443/", "ci", "ci-regtest-only")
        val request = rpc.newLongPollRequest("test-longpoll-id")
        request.cancel()
        assertThrows(InterruptedException::class.java) { request.execute() }
        assertThrows(IllegalStateException::class.java) { request.execute() }
    }

    @Test fun rejectsMalformedLongPollIds() {
        val rpc = BitcoinCoreRpcClient("http://127.0.0.1:18443/", "ci", "ci-regtest-only")
        assertThrows(IllegalArgumentException::class.java) { rpc.newLongPollRequest("") }
        val withControlCharacter = "bad" + 10.toChar() + "id"
        assertThrows(IllegalArgumentException::class.java) { rpc.newLongPollRequest(withControlCharacter) }
    }

    @Test fun rejectsPlainHttpToRemoteRpcEndpoint() {
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinCoreRpcClient("http://example.com:8332/", "user", "secret")
        }
    }

    @Test fun rejectsCredentialsEmbeddedInRpcUrl() {
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinCoreRpcClient("https://user:secret@example.com/", "user", "secret")
        }
    }

    @Test fun permitsHttpsRemoteRpcAndLocalhostRegtest() {
        BitcoinCoreRpcClient("https://node.example.invalid/", "user", "secret")
        BitcoinCoreRpcClient("http://127.0.0.1:18443/", "ci", "ci-regtest-only")
    }
}
