package com.lottery.miner

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Small, bounded Bitcoin Core JSON-RPC client.
 *
 * Mainnet endpoints must use HTTPS. Plain HTTP is accepted only for loopback
 * integration tests / same-process local nodes; Basic credentials are never
 * permitted in the URL. A remote Core node should be exposed through a TLS
 * reverse proxy on a private VPN, not through public plaintext RPC.
 */
class BitcoinCoreRpcClient(
    endpoint: String,
    username: String? = null,
    password: String? = null,
    cookie: String? = null,
    private val connectTimeoutMs: Int = 8_000,
    private val readTimeoutMs: Int = 30_000,
    private val longPollReadTimeoutMs: Int = 120_000
) {
    private val endpointUri: URI
    private val authorization: String
    private val requestIds = AtomicLong(1L)

    init {
        require(connectTimeoutMs in 1..120_000 && readTimeoutMs in 1..300_000)
        require(longPollReadTimeoutMs in 1..300_000) { "long-poll read timeout must be 1..300000 ms" }
        val parsed = URI(endpoint.trim())
        require(parsed.isAbsolute && parsed.host != null) { "RPC endpoint must be an absolute URL with a host" }
        require(parsed.userInfo == null && parsed.query == null && parsed.fragment == null) {
            "RPC endpoint must not contain credentials, query parameters, or fragments"
        }
        val scheme = parsed.scheme.lowercase()
        val loopback = parsed.host.equals("localhost", true) ||
            parsed.host == "127.0.0.1" || parsed.host == "::1"
        require(scheme == "https" || (scheme == "http" && loopback)) {
            "Bitcoin Core RPC requires HTTPS; HTTP is permitted only on localhost for local tests"
        }
        require(parsed.path.isNullOrEmpty() || parsed.path.endsWith("/")) {
            "RPC endpoint path must end with '/'"
        }
        endpointUri = parsed

        val auth = cookie?.takeIf { it.isNotBlank() }
            ?: run {
                require(!username.isNullOrBlank() && password != null) {
                    "supply a Bitcoin Core cookie or username and password"
                }
                "$username:$password"
            }
        require(!auth.contains('\n') && !auth.contains('\r')) { "RPC authentication contains a line break" }
        authorization = "Basic ${base64(auth.toByteArray(Charsets.UTF_8))}"
    }

    /** Performs one JSON-RPC call. The returned object is the decoded JSON result. */
    fun call(method: String, params: JSONArray = JSONArray()): Any? =
        callInternal(method, params, readTimeoutMs, null, null)

    private fun callInternal(
        method: String,
        params: JSONArray,
        effectiveReadTimeoutMs: Int,
        activeConnection: AtomicReference<HttpURLConnection?>?,
        cancelled: AtomicBoolean?
    ): Any? {
        require(method.matches(Regex("[a-zA-Z][a-zA-Z0-9_]{0,63}"))) { "invalid RPC method name" }
        val request = JSONObject()
            .put("jsonrpc", "1.0")
            .put("id", "lottery-miner-${requestIds.getAndIncrement()}")
            .put("method", method)
            .put("params", params)
            .toString()
            .toByteArray(Charsets.UTF_8)

        if (cancelled?.get() == true) throw InterruptedException("Bitcoin Core long-poll was cancelled")
        val connection = URL(endpointUri.toString()).openConnection() as HttpURLConnection
        activeConnection?.set(connection)
        try {
            if (cancelled?.get() == true) throw InterruptedException("Bitcoin Core long-poll was cancelled")
            connection.requestMethod = "POST"
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = effectiveReadTimeoutMs
            connection.doOutput = true
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Authorization", authorization)
            connection.setRequestProperty("Connection", "close")
            connection.setFixedLengthStreamingMode(request.size)
            connection.outputStream.use { it.write(request) }

            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val responseText = stream?.use { readBounded(it, MAX_RESPONSE_BYTES) }
                ?: throw IOException("Bitcoin Core RPC returned an empty HTTP $status response")
            if (status !in 200..299) {
                throw IOException("Bitcoin Core RPC $method failed with HTTP $status: ${responseText.take(1_000)}")
            }

            val response = try {
                JSONObject(responseText)
            } catch (failure: Exception) {
                throw IOException("Bitcoin Core RPC $method returned invalid JSON", failure)
            }
            val error = response.opt("error")
            if (error != null && error != JSONObject.NULL) {
                throw IOException("Bitcoin Core RPC $method rejected the request: $error")
            }
            if (!response.has("result")) throw IOException("Bitcoin Core RPC $method response has no result")
            val result = response.get("result")
            return if (result == JSONObject.NULL) null else result
        } finally {
            activeConnection?.compareAndSet(connection, null)
            connection.disconnect()
        }
    }

    /** Requests a witness-aware block template and optionally resumes a long poll. */
    fun getBlockTemplate(longPollId: String? = null): JSONObject {
        val request = buildTemplateRequest(longPollId)
        val timeout = if (longPollId.isNullOrBlank()) readTimeoutMs else longPollReadTimeoutMs
        return callInternal("getblocktemplate", JSONArray().put(request), timeout, null, null) as? JSONObject
            ?: throw IOException("Bitcoin Core returned a malformed getblocktemplate result")
    }

    /** Create a one-shot long-poll request that can be cancelled when its scan ends. */
    fun newLongPollRequest(longPollId: String): LongPollRequest {
        require(longPollId.isNotBlank() && longPollId.length <= 4_096 &&
            longPollId.none { it.code < 0x20 }
        ) { "Bitcoin Core longpollid is empty or malformed" }
        return LongPollRequest(this, longPollId)
    }

    private fun buildTemplateRequest(longPollId: String?): JSONObject {
        val request = JSONObject()
            .put("rules", JSONArray().put("segwit").put("taproot"))
            .put("capabilities", JSONArray().put("coinbasevalue"))
        if (!longPollId.isNullOrBlank()) request.put("longpollid", longPollId)
        return request
    }

    private fun executeLongPoll(
        longPollId: String,
        activeConnection: AtomicReference<HttpURLConnection?>,
        cancelled: AtomicBoolean
    ): JSONObject {
        val request = buildTemplateRequest(longPollId)
        return callInternal(
            "getblocktemplate", JSONArray().put(request), longPollReadTimeoutMs,
            activeConnection, cancelled
        ) as? JSONObject ?: throw IOException("Bitcoin Core returned a malformed long-poll template")
    }

    class LongPollRequest internal constructor(
        private val client: BitcoinCoreRpcClient,
        val longPollId: String
    ) {
        private val cancelled = AtomicBoolean(false)
        private val executed = AtomicBoolean(false)
        private val activeConnection = AtomicReference<HttpURLConnection?>(null)

        /** Performs this long poll once. Socket timeouts are surfaced for bounded retry by the caller. */
        fun execute(): JSONObject {
            check(executed.compareAndSet(false, true)) { "a Bitcoin Core long-poll request is single-use" }
            if (cancelled.get()) throw InterruptedException("Bitcoin Core long-poll was cancelled")
            return client.executeLongPoll(longPollId, activeConnection, cancelled)
        }

        /** Interrupts the in-flight HTTP read as well as preventing a not-yet-started request. */
        fun cancel() {
            cancelled.set(true)
            activeConnection.getAndSet(null)?.disconnect()
        }
    }

    /** Submit the exact serialized block; null is Core's no-error response, a string is rejection/status. */
    fun submitBlock(blockBytes: ByteArray): String? {
        require(blockBytes.isNotEmpty() && blockBytes.size <= MAX_BLOCK_BYTES) { "block size is outside the supported range" }
        val result = call("submitblock", JSONArray().put(toHex(blockBytes)))
        return when (result) {
            null -> null
            is String -> result
            else -> throw IOException("Bitcoin Core submitblock returned an unexpected response type")
        }
    }

    /**
     * BIP22/BIP23 proposal check (getblocktemplate mode "proposal"). Bitcoin Core validates the
     * full block (merkle root, witness commitment, coinbase value, tx rules, timestamps) against
     * its current tip but does NOT check proof of work. Returns null when Core would accept the
     * block once PoW is valid, otherwise Core's reason string (e.g. "bad-cb-amount",
     * "inconclusive-not-best-prevblk"). Throws on transport/RPC failure.
     */
    fun proposeBlock(blockBytes: ByteArray): String? {
        require(blockBytes.isNotEmpty() && blockBytes.size <= MAX_BLOCK_BYTES) { "block size is outside the supported range" }
        val request = JSONObject().put("mode", "proposal").put("data", toHex(blockBytes))
        return when (val result = call("getblocktemplate", JSONArray().put(request))) {
            null -> null
            is String -> result
            else -> throw IOException("Bitcoin Core block proposal returned an unexpected response type")
        }
    }

    /** Independently checks that a hash is the active-chain block at its expected height. */
    fun isInActiveChain(height: Long, expectedHash: String): Boolean {
        require(height >= 0L && expectedHash.isHash256())
        val activeHash = call("getblockhash", JSONArray().put(height)) as? String ?: return false
        return activeHash.equals(expectedHash, ignoreCase = true)
    }

    private fun readBounded(input: java.io.InputStream, limit: Int): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8_192)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > limit) throw IOException("Bitcoin Core RPC response exceeds $limit bytes")
            output.write(buffer, 0, count)
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun toHex(bytes: ByteArray): String {
        val alphabet = "0123456789abcdef"
        val chars = CharArray(bytes.size * 2)
        bytes.forEachIndexed { index, value ->
            val unsigned = value.toInt() and 0xff
            chars[index * 2] = alphabet[unsigned ushr 4]
            chars[index * 2 + 1] = alphabet[unsigned and 15]
        }
        return String(chars)
    }

    private fun base64(input: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val output = StringBuilder(((input.size + 2) / 3) * 4)
        var index = 0
        while (index < input.size) {
            val a = input[index++].toInt() and 0xff
            val hasB = index < input.size
            val b = if (hasB) input[index++].toInt() and 0xff else 0
            val hasC = index < input.size
            val c = if (hasC) input[index++].toInt() and 0xff else 0
            output.append(alphabet[a ushr 2])
            output.append(alphabet[((a and 3) shl 4) or (b ushr 4)])
            output.append(if (hasB) alphabet[((b and 15) shl 2) or (c ushr 6)] else '=')
            output.append(if (hasC) alphabet[c and 63] else '=')
        }
        return output.toString()
    }

    private fun String.isHash256(): Boolean =
        length == 64 && all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }

    companion object {
        private const val MAX_RESPONSE_BYTES = 32 * 1024 * 1024
        private const val MAX_BLOCK_BYTES = 4_000_000
    }
}
