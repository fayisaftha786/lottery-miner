package com.lottery.miner

import android.util.AtomicFile
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile

/**
 * Append-only store of consensus-validated Mainnet block headers.
 *
 * Each record is the exact 80-byte wire header. Data is written only after a complete
 * batch passes BitcoinMainnetHeaderChain validation. The file is replayed from genesis
 * on process start; a partial final record is safely discarded, but a complete invalid
 * record is never silently trusted or erased.
 */
internal class BitcoinHeaderStore(private val file: File) {
    /**
     * A process-local proof that this exact journal file was replayed and validated
     * into an in-memory chain. The snapshot is deliberately cheap to re-check:
     * file identity metadata, record count, and the final consensus-checked header.
     * It is never persisted across process starts.
     */
    internal data class ValidatedSnapshot(
        val existed: Boolean,
        val lengthBytes: Long,
        val modifiedAtMillis: Long,
        val height: Long,
        val tipHash: ByteArray,
        val mutationGeneration: Long
    )

    /**
     * Every write made through this store increments the process-local generation.
     * This catches same-size rewrites even if file timestamps are restored.
     */
    private var mutationGeneration = 0L

    companion object {
        const val HEADER_BYTES = 80
        const val MAX_STORED_HEADERS = 1_500_000L

        /**
         * Bitcoin Core-style locator heights: dense near the tip, then exponentially
         * spaced, with genesis always included.
         */
        internal fun locatorHeights(tipHeight: Long): List<Long> {
            require(tipHeight in 0L..MAX_STORED_HEADERS) {
                "locator tip is outside the supported header-store range"
            }
            val result = ArrayList<Long>(32)
            var height = tipHeight
            var step = 1L
            while (true) {
                result.add(height)
                if (height == 0L) break
                height = (height - step).coerceAtLeast(0L)
                if (result.size > 10) step = (step * 2L).coerceAtMost(MAX_STORED_HEADERS)
            }
            return result
        }
    }

    /**
     * Counts only complete 80-byte records. A crash can leave a partial trailing
     * record; startup calls this before loadChain(), so this method must not block
     * recovery. loadChain() is the single owner of truncating and fsyncing that tail
     * before replay. Export/append paths keep their stricter alignment checks.
     */
    @Synchronized
    fun storedHeight(): Long {
        if (!file.exists()) return 0L
        return file.length() / HEADER_BYTES
    }

    /**
     * Build an exponentially-spaced locator from the exact durable header journal.
     * Tip+genesis alone is insufficient: peers that are a few blocks behind cannot
     * identify a recent common ancestor and may be incorrectly treated as forks.
     */
    @Synchronized
    fun locatorHashes(): List<ByteArray> {
        val height = storedHeight()
        require(height <= MAX_STORED_HEADERS) {
            "header store exceeds the configured locator safety limit"
        }
        val genesisHash = BitcoinMainnetHeaderChain.fromGenesis().tip().hashInternal
        if (height == 0L) return listOf(genesisHash)

        val result = ArrayList<ByteArray>(32)
        RandomAccessFile(file, "r").use { input ->
            locatorHeights(height).forEach { blockHeight ->
                if (blockHeight == 0L) {
                    result.add(genesisHash.copyOf())
                } else {
                    val offset = (blockHeight - 1L) * HEADER_BYTES.toLong()
                    input.seek(offset)
                    val raw = ByteArray(HEADER_BYTES)
                    input.readFully(raw)
                    result.add(BitcoinHeader.parseAndCheck(raw).hashInternal)
                }
            }
        }
        require(result.isNotEmpty() &&
            result.first().size == 32 &&
            result.last().contentEquals(genesisHash)
        ) { "header locator is missing its selected tip or Mainnet genesis" }
        return result
    }

    /** Rebuild consensus state by replaying every stored header from the compiled genesis. */
    @Synchronized
    fun loadChain(
        nowSeconds: Long,
        onProgress: (BitcoinMainnetHeaderChain.Tip) -> Unit = {}
    ): BitcoinMainnetHeaderChain {
        require(nowSeconds >= 0L)
        val chain = BitcoinMainnetHeaderChain.fromGenesis()
        if (!file.exists()) return chain

        RandomAccessFile(file, "rw").use { input ->
            val originalLength = input.length()
            val completeLength = originalLength - (originalLength % HEADER_BYTES)
            if (completeLength != originalLength) {
                input.setLength(completeLength)
                input.fd.sync()
                mutationGeneration++
            }
            val recordCount = completeLength / HEADER_BYTES
            require(recordCount <= MAX_STORED_HEADERS) { "header store exceeds the configured safety limit" }
            input.seek(0L)

            var loaded = 0L
            while (loaded < recordCount) {
                val batchSize = minOf(
                    BitcoinP2pSync.MAX_HEADERS_PER_MESSAGE.toLong(),
                    recordCount - loaded
                ).toInt()
                val batch = ArrayList<ByteArray>(batchSize)
                repeat(batchSize) {
                    val header = ByteArray(HEADER_BYTES)
                    input.readFully(header)
                    batch.add(header)
                }
                chain.appendHeaders(batch, nowSeconds)
                loaded += batchSize
                onProgress(chain.tip())
            }
        }
        return chain
    }

    /**
     * Capture a cheap identity for a journal that has already been fully replayed
     * and validated in this process. The selected chain must end at the journal tip.
     */
    @Synchronized
    fun captureValidatedSnapshot(chain: BitcoinMainnetHeaderChain): ValidatedSnapshot? {
        val tip = chain.tip()
        val exists = file.exists()
        val length = if (exists) file.length() else 0L
        if (length % HEADER_BYTES != 0L || length / HEADER_BYTES != tip.height) return null
        if (tip.height > 0L) {
            if (!exists || length < HEADER_BYTES) return null
            val finalHeader = ByteArray(HEADER_BYTES)
            RandomAccessFile(file, "r").use { input ->
                input.seek(length - HEADER_BYTES)
                input.readFully(finalHeader)
            }
            val parsed = try {
                BitcoinHeader.parseAndCheck(finalHeader)
            } catch (_: Exception) {
                return null
            }
            if (!parsed.hashInternal.contentEquals(tip.hashInternal)) return null
        }
        return ValidatedSnapshot(
            existed = exists,
            lengthBytes = length,
            modifiedAtMillis = if (exists) file.lastModified() else 0L,
            height = tip.height,
            tipHash = tip.hashInternal.copyOf(),
            mutationGeneration = mutationGeneration
        )
    }

    /**
     * Reuse is allowed only while the on-disk journal still matches the snapshot
     * captured after successful full replay + peer quorum. Any file change forces
     * the normal genesis replay path.
     */
    @Synchronized
    fun matchesValidatedSnapshot(
        snapshot: ValidatedSnapshot,
        chain: BitcoinMainnetHeaderChain
    ): Boolean {
        val tip = chain.tip()
        if (snapshot.mutationGeneration != mutationGeneration ||
            tip.height != snapshot.height ||
            !tip.hashInternal.contentEquals(snapshot.tipHash)) return false
        val exists = file.exists()
        if (exists != snapshot.existed) return false
        val length = if (exists) file.length() else 0L
        if (length != snapshot.lengthBytes ||
            (exists && file.lastModified() != snapshot.modifiedAtMillis) ||
            length % HEADER_BYTES != 0L ||
            length / HEADER_BYTES != snapshot.height) return false
        if (snapshot.height == 0L) return true
        return try {
            val finalHeader = ByteArray(HEADER_BYTES)
            RandomAccessFile(file, "r").use { input ->
                input.seek(length - HEADER_BYTES)
                input.readFully(finalHeader)
            }
            BitcoinHeader.parseAndCheck(finalHeader).hashInternal.contentEquals(snapshot.tipHash)
        } catch (_: Exception) {
            false
        }
    }

    /** True only when every exact 80-byte header in this journal is a prefix of other. */
    @Synchronized
    fun isPrefixOf(other: BitcoinHeaderStore): Boolean {
        if (!file.exists()) return true
        if (!other.file.exists() || file.length() > other.file.length()) return false
        val length = file.length()
        if (length % HEADER_BYTES != 0L || other.file.length() % HEADER_BYTES != 0L) return false
        FileInputStream(file).use { left ->
            FileInputStream(other.file).use { right ->
                val leftBuffer = ByteArray(64 * 1024)
                val rightBuffer = ByteArray(64 * 1024)
                var remaining = length
                while (remaining > 0L) {
                    val wanted = minOf(leftBuffer.size.toLong(), remaining).toInt()
                    readFully(left, leftBuffer, wanted)
                    readFully(right, rightBuffer, wanted)
                    for (index in 0 until wanted) {
                        if (leftBuffer[index] != rightBuffer[index]) return false
                    }
                    remaining -= wanted
                }
            }
        }
        return true
    }

    private fun readFully(input: FileInputStream, buffer: ByteArray, length: Int) {
        var offset = 0
        while (offset < length) {
            val count = input.read(buffer, offset, length - offset)
            if (count < 0) throw java.io.EOFException("header journal ended during prefix comparison")
            if (count > 0) offset += count
        }
    }

    /**
     * Atomically replace this journal with a separately validated higher-work chain.
     * Both files must be in the same app-private directory so AtomicFile can preserve
     * the old journal until the new one has been fully copied and synced.
     */
    @Synchronized
    fun promoteFrom(candidate: BitcoinHeaderStore) {
        require(file.canonicalFile != candidate.file.canonicalFile) {
            "candidate header journal must be a different file"
        }
        require(file.parentFile?.canonicalFile == candidate.file.parentFile?.canonicalFile) {
            "header journals must share the same private directory for atomic promotion"
        }
        require(candidate.file.exists() && candidate.storedHeight() > 0L) {
            "candidate header journal is empty or missing"
        }
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            FileInputStream(candidate.file).use { input ->
                input.copyTo(output, 64 * 1024)
            }
            atomic.finishWrite(output)
            mutationGeneration++
            if (!candidate.file.delete()) {
                // The main journal is already safely promoted. A stale temporary file
                // is harmless and will be removed before the next recovery attempt.
            }
        } catch (failure: Throwable) {
            atomic.failWrite(output)
            throw failure
        }
    }

    /**
     * Persist one batch after its full contextual validation. fsync makes an acknowledged
     * progress update durable before the synchronizer requests the next batch.
     */
    @Synchronized
    fun appendValidatedBatch(headers: List<ByteArray>) {
        if (headers.isEmpty()) return
        require(headers.size <= BitcoinP2pSync.MAX_HEADERS_PER_MESSAGE) {
            "cannot persist more than 2,000 headers in one batch"
        }
        require(headers.all { it.size == HEADER_BYTES }) {
            "every persisted block header must be exactly 80 bytes"
        }
        file.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) {
                throw IllegalStateException("cannot create private header-store directory")
            }
        }

        RandomAccessFile(file, "rw").use { output ->
            val originalLength = output.length()
            require(originalLength % HEADER_BYTES == 0L) {
                "header store has a partial record; reload and repair it before appending"
            }
            require(originalLength / HEADER_BYTES + headers.size <= MAX_STORED_HEADERS) {
                "header store exceeds the configured safety limit"
            }
            try {
                output.seek(originalLength)
                headers.forEach { output.write(it) }
                output.fd.sync()
                mutationGeneration++
            } catch (failure: Throwable) {
                try {
                    output.setLength(originalLength)
                    output.fd.sync()
                } catch (_: Exception) {
                    // Preserve the original write failure; loadChain will detect any damage.
                }
                throw failure
            }
        }
    }
}
