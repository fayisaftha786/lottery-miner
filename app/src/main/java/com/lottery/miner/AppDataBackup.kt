package com.lottery.miner

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * User-controlled backup for durable mining data. It excludes private keys and
 * transient runtime state. Imported block headers are replay-validated from genesis.
 */
internal object AppDataBackup {
    private const val SCHEMA = 1
    private const val HEADER_FILE = "bitcoin-mainnet-headers.dat"
    private const val PAYOUT_PREFS = "mined_payout_watch_v1"
    private const val PAYOUT_KEY = "records"
    private const val PRODUCTION_PACKAGE_NAME = "com.lottery.miner"
    private val PREVIOUS_QA_PACKAGE_NAMES = setOf(
        "com.lottery.miner.v306test",
        "com.lottery.miner.v307test",
        "com.lottery.miner.v308test",
        "com.lottery.miner.v310test",
        "com.lottery.miner.v311test",
        "com.lottery.miner.v312test",
        "com.lottery.miner.v313test",
        "com.lottery.miner.v314test",
        "com.lottery.miner.v315test"
    )
    private const val QA_PACKAGE_NAME = "com.lottery.miner.v316test"
    private const val MAX_HEADER_BYTES = BitcoinHeaderStore.MAX_STORED_HEADERS * BitcoinHeaderStore.HEADER_BYTES
    private const val MAX_JSON_BYTES = 2L * 1024L * 1024L
    private const val MAX_MANIFEST_BYTES = 64L * 1024L
    private const val BUFFER_BYTES = 64 * 1024

    private val backupEntryNames = setOf("header-journal.bin", "settings.json", "payout-watch.json")
    private val configKeys = setOf(
        "address", "host", "port", "threads", "maxTemp", "maxBatt",
        "lastBenchmarkHps", "lastBenchmarkHashes", "lastBenchmarkElapsedMillis",
        "lastBenchmarkHardwareSha", "lastBenchmarkAtMillis",
        "lastMultiCoreBenchmarkHps", "lastMultiCoreBenchmarkWorkers",
        "lastMultiCoreBenchmarkMeasurements", "lastMultiCoreBenchmarkHardwareSha",
        "lastMultiCoreBenchmarkAtMillis", "miningPowerWatts", "electricityTariff",
        "poolFeePercent", "activeCoolingModeEnabled"
    )

    private data class Payload(val name: String, val file: File? = null, val bytes: ByteArray? = null) {
        fun length(): Long = file?.length() ?: (bytes?.size?.toLong() ?: 0L)
        fun digest(): String = file?.let(::sha256) ?: sha256(bytes ?: ByteArray(0))
    }

    private data class ImportedEntry(val file: File, val length: Long, val sha256: String)

    fun isAutomaticTimeEnabled(context: Context): Boolean = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME, 0) == 1
    } catch (_: Exception) {
        false
    }

    fun export(context: Context, output: OutputStream): String {
        check(!MinerState.running) { "Mining നിർത്തിയ ശേഷം മാത്രം backup export ചെയ്യുക." }
        val header = File(context.filesDir, HEADER_FILE)
        val payloads = mutableListOf<Payload>()
        if (header.exists() && header.length() > 0L) {
            require(header.length() <= MAX_HEADER_BYTES) { "Header journal size limit exceeded." }
            require(header.length() % BitcoinHeaderStore.HEADER_BYTES == 0L) {
                "Header journal-ൽ incomplete 80-byte record ഉണ്ട്; ആദ്യം diagnostics പരിശോധിക്കുക."
            }
            payloads += Payload("header-journal.bin", file = header)
        }

        val settingsBytes = encodePreferences(context.getSharedPreferences("cfg", Context.MODE_PRIVATE))
            .toByteArray(Charsets.UTF_8)
        val payoutRaw = context.getSharedPreferences(PAYOUT_PREFS, Context.MODE_PRIVATE)
            .getString(PAYOUT_KEY, "[]") ?: "[]"
        validatePayoutArray(JSONArray(payoutRaw))
        payloads += Payload("settings.json", bytes = settingsBytes)
        payloads += Payload("payout-watch.json", bytes = payoutRaw.toByteArray(Charsets.UTF_8))

        val entries = JSONArray()
        payloads.forEach { payload ->
            val length = payload.length()
            val limit = if (payload.name == "header-journal.bin") MAX_HEADER_BYTES else MAX_JSON_BYTES
            require(length <= limit) { "Backup entry size limit exceeded: " + payload.name }
            entries.put(
                JSONObject().put("name", payload.name).put("length", length).put("sha256", payload.digest())
            )
        }
        val version = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
        } catch (_: Exception) { "unknown" }
        val manifest = JSONObject()
            .put("schema", SCHEMA)
            .put("packageName", context.packageName)
            .put("appVersion", version)
            .put("createdAtMillis", System.currentTimeMillis())
            .put("entries", entries)
            .toString()
            .toByteArray(Charsets.UTF_8)

        ZipOutputStream(BufferedOutputStream(output)).use { zip ->
            zip.setLevel(Deflater.BEST_SPEED)
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest)
            zip.closeEntry()
            payloads.forEach { payload ->
                zip.putNextEntry(ZipEntry(payload.name))
                if (payload.file != null) {
                    FileInputStream(payload.file).use { it.copyTo(zip, BUFFER_BYTES) }
                } else {
                    zip.write(payload.bytes ?: ByteArray(0))
                }
                zip.closeEntry()
            }
            zip.finish()
        }
        return "Backup തയ്യാറായി · " + payloads.size + " data items · header " +
            (header.takeIf { it.exists() }?.length() ?: 0L) + " bytes"
    }

    fun restore(context: Context, input: InputStream): String {
        check(!MinerState.running) { "Backup restore ചെയ്യുന്നതിന് മുമ്പ് mining നിർത്തുക." }
        val staged = linkedMapOf<String, ImportedEntry>()
        var manifestBytes: ByteArray? = null
        var totalBytes = 0L
        val temporaryFiles = mutableListOf<File>()
        try {
            ZipInputStream(BufferedInputStream(input)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    require(!entry.isDirectory) { "Backup archive-ൽ directory entries അനുവദനീയമല്ല." }
                    val name = entry.name
                    require(name == "manifest.json" || isAllowedBackupEntry(name)) {
                        "Backup-ൽ അനുവദനീയമല്ലാത്ത entry ഉണ്ട്: " + name
                    }
                    require(name !in staged && (name != "manifest.json" || manifestBytes == null)) {
                        "Backup archive-ൽ duplicate entry ഉണ്ട്: " + name
                    }

                    if (name == "manifest.json") {
                        manifestBytes = readBounded(zip, MAX_MANIFEST_BYTES)
                        totalBytes += manifestBytes!!.size
                    } else {
                        val limit = if (name == "header-journal.bin") MAX_HEADER_BYTES else MAX_JSON_BYTES
                        val file = File.createTempFile("lottery-backup-", ".part", context.filesDir)
                        temporaryFiles += file
                        val result = writeBounded(zip, file, limit)
                        totalBytes += result.first
                        require(totalBytes <= MAX_HEADER_BYTES + (3L * MAX_JSON_BYTES) + MAX_MANIFEST_BYTES) {
                            "Backup total uncompressed size limit exceeded."
                        }
                        staged[name] = ImportedEntry(file, result.first, result.second)
                    }
                    zip.closeEntry()
                }
            }

            val manifest = JSONObject(String(requireNotNull(manifestBytes) {
                "Backup manifest കാണുന്നില്ല."
            }, Charsets.UTF_8))
            require(manifest.optInt("schema", -1) == SCHEMA) { "ഈ backup schema പിന്തുണയ്ക്കുന്നില്ല." }
            require(isCompatiblePackage(
                sourcePackage = manifest.optString("packageName"),
                targetPackage = context.packageName
            )) {
                "ഈ backup ഈ app package-ിൽ restore ചെയ്യാൻ അനുവദിച്ചിട്ടില്ല."
            }
            val declared = manifest.optJSONArray("entries") ?: error("Backup manifest entries കാണുന്നില്ല.")
            require(declared.length() == staged.size) { "Backup manifest-നും archive contents-നും പൊരുത്തമില്ല." }
            val declaredNames = HashSet<String>()
            for (index in 0 until declared.length()) {
                val item = declared.optJSONObject(index) ?: error("Backup manifest entry തെറ്റാണ്.")
                val name = item.optString("name")
                require(isAllowedBackupEntry(name) && declaredNames.add(name)) {
                    "Backup manifest entry invalid/duplicate ആണ്."
                }
                val imported = staged[name] ?: error("Backup data entry കാണുന്നില്ല: " + name)
                require(item.optLong("length", -1L) == imported.length) { "Backup length mismatch: " + name }
                require(item.optString("sha256").equals(imported.sha256, ignoreCase = true)) {
                    "Backup SHA-256 checksum mismatch: " + name
                }
            }
            require(declaredNames == staged.keys) { "Backup-ൽ പ്രഖ്യാപിക്കാത്ത data entry ഉണ്ട്." }
            require("settings.json" in staged && "payout-watch.json" in staged) {
                "Backup settings or payout history entry is missing."
            }

            val settings = staged["settings.json"]?.let {
                parsePreferences(String(readSmallFile(it.file), Charsets.UTF_8))
            }.orEmpty()
            val importedPayouts = staged["payout-watch.json"]?.let {
                JSONArray(String(readSmallFile(it.file), Charsets.UTF_8))
                    .also(::validatePayoutArray)
                    .let(::requireFreshVerificationForImportedPayouts)
            } ?: JSONArray()

            val targetJournal = File(context.filesDir, HEADER_FILE)
            val stagedJournal = staged["header-journal.bin"]?.file
            var stagedHeight = 0L
            var shouldPromoteJournal = false
            if (stagedJournal != null) {
                require(stagedJournal.length() > 0L &&
                    stagedJournal.length() % BitcoinHeaderStore.HEADER_BYTES == 0L) {
                    "Backup header journal length is invalid."
                }
                check(isAutomaticTimeEnabled(context)) {
                    "Android Settings-ൽ Automatic date & time ON ചെയ്ത ശേഷം header journal restore ചെയ്യുക."
                }
                val importedStore = BitcoinHeaderStore(stagedJournal)
                stagedHeight = importedStore.storedHeight()
                require(stagedHeight in 1L..BitcoinHeaderStore.MAX_STORED_HEADERS) {
                    "Backup header height exceeds supported range."
                }
                importedStore.loadChain(System.currentTimeMillis() / 1000L)

                if (targetJournal.exists() && targetJournal.length() > 0L) {
                    val currentStore = BitcoinHeaderStore(targetJournal)
                    val currentHeight = currentStore.storedHeight()
                    currentStore.loadChain(System.currentTimeMillis() / 1000L)
                    when {
                        currentStore.isPrefixOf(importedStore) -> shouldPromoteJournal = stagedHeight > currentHeight
                        importedStore.isPrefixOf(currentStore) -> shouldPromoteJournal = false
                        else -> error("ഇപ്പോഴുള്ള header chain-നും backup chain-നും common exact prefix ഇല്ല. നിലവിലെ data മാറ്റിയിട്ടില്ല.")
                    }
                } else {
                    shouldPromoteJournal = true
                }
            }

            val configPrefs = context.getSharedPreferences("cfg", Context.MODE_PRIVATE)
            val payoutPrefs = context.getSharedPreferences(PAYOUT_PREFS, Context.MODE_PRIVATE)
            val mergedPayouts = mergePayoutArrays(
                JSONArray(payoutPrefs.getString(PAYOUT_KEY, "[]") ?: "[]").also(::validatePayoutArray),
                importedPayouts
            )
            val oldConfig: Map<String, Any> = configPrefs.all.entries.mapNotNull { entry -> entry.value?.let { entry.key to it } }.toMap()
            val oldPayoutRaw = payoutPrefs.getString(PAYOUT_KEY, "[]") ?: "[]"
            require(writePreferences(configPrefs, settings)) { "Settings restore commit failed." }
            if (!payoutPrefs.edit().putString(PAYOUT_KEY, mergedPayouts.toString()).commit()) {
                writePreferences(configPrefs, oldConfig, clearExisting = true)
                error("Payout history restore commit failed; settings rollback attempted.")
            }

            try {
                if (shouldPromoteJournal && stagedJournal != null) {
                    BitcoinHeaderStore(targetJournal).promoteFrom(BitcoinHeaderStore(stagedJournal))
                }
            } catch (failure: Exception) {
                writePreferences(configPrefs, oldConfig, clearExisting = true)
                payoutPrefs.edit().putString(PAYOUT_KEY, oldPayoutRaw).commit()
                throw failure
            }

            val journalMessage = when {
                stagedJournal == null -> "no header journal in archive"
                shouldPromoteJournal -> "restored/validated headers=" + stagedHeight
                else -> "existing header chain retained; backup chain was not newer"
            }
            return "Restore വിജയിച്ചു · settings " + settings.size + " · payout records " +
                mergedPayouts.length() + " · " + journalMessage
        } finally {
            temporaryFiles.forEach { try { it.delete() } catch (_: Exception) { } }
        }
    }

    internal fun isSupportedConfigPreference(key: String): Boolean = key in configKeys

    internal fun isAllowedBackupEntry(name: String): Boolean =
        name in backupEntryNames && !name.contains('/') && !name.contains('\\') && !name.contains("..")

    /**
     * The separate QA install may import a production backup so an existing
     * validated header journal can be reused without uninstalling the production
     * app. The reverse direction stays forbidden so QA data cannot overwrite
     * production data through this migration path.
     */
    internal fun isCompatiblePackage(sourcePackage: String, targetPackage: String): Boolean {
        if (sourcePackage == targetPackage) return true
        return targetPackage == QA_PACKAGE_NAME &&
            (sourcePackage == PRODUCTION_PACKAGE_NAME || sourcePackage in PREVIOUS_QA_PACKAGE_NAMES)
    }

    internal fun isValidHash(value: String): Boolean =
        value.length == 64 && value.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }

    private fun encodePreferences(preferences: SharedPreferences): String {
        val values = JSONArray()
        configKeys.sorted().forEach { key ->
            val value = preferences.all[key] ?: return@forEach
            val item = JSONObject().put("key", key)
            when (value) {
                is String -> item.put("type", "string").put("value", value)
                is Int -> item.put("type", "int").put("value", value)
                is Long -> item.put("type", "long").put("value", value)
                is Float -> item.put("type", "float").put("value", value.toDouble())
                is Boolean -> item.put("type", "boolean").put("value", value)
                is Set<*> -> {
                    val strings = value.map { it as? String ?: error("Unsupported preference set item") }
                    item.put("type", "string_set").put("value", JSONArray(strings))
                }
                else -> error("Unsupported preference type for key " + key)
            }
            values.put(item)
        }
        return JSONObject().put("preferences", values).toString()
    }

    private fun parsePreferences(raw: String): Map<String, Any> {
        val root = JSONObject(raw)
        val values = root.optJSONArray("preferences") ?: error("Backup settings list missing.")
        val restored = linkedMapOf<String, Any>()
        for (index in 0 until values.length()) {
            val item = values.optJSONObject(index) ?: error("Invalid backup setting.")
            val key = item.optString("key")
            require(isSupportedConfigPreference(key) && key !in restored) { "Unsupported or duplicate setting: " + key }
            val type = item.optString("type")
            val value: Any = when (type) {
                "string" -> item.getString("value")
                "int" -> item.getInt("value")
                "long" -> item.getLong("value")
                "float" -> item.getDouble("value").toFloat().also { require(it.isFinite()) }
                "boolean" -> item.getBoolean("value")
                "string_set" -> {
                    val array = item.getJSONArray("value")
                    buildSet { for (i in 0 until array.length()) add(array.getString(i)) }
                }
                else -> error("Unsupported backup setting type: " + type)
            }
            restored[key] = value
        }
        restored["address"]?.let {
            require(it is String && Util.isValidBitcoinPayoutAddress(it)) {
                "Backup payout address is not a valid Bitcoin Mainnet address."
            }
        }
        restored["threads"]?.let { require(it is Int && it in 1..8) { "Backup CPU worker setting is outside 1..8." } }
        restored["maxTemp"]?.let { require(it is Float && it in 30f..45f) { "Backup temperature setting is outside 30..45°C." } }
        restored["maxBatt"]?.let { require(it is Int && it in 10..100) { "Backup battery setting is outside 10..100%." } }
        return restored
    }

    private fun writePreferences(preferences: SharedPreferences, values: Map<String, Any>, clearExisting: Boolean = false): Boolean {
        val editor = preferences.edit()
        if (clearExisting) editor.clear()
        values.forEach { (key, value) ->
            when (value) {
                is String -> editor.putString(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Set<*> -> editor.putStringSet(key, value.map { it as String }.toSet())
                else -> return false
            }
        }
        return editor.commit()
    }

    private fun validatePayoutArray(array: JSONArray) {
        require(array.length() <= 100) { "Backup payout history is unexpectedly large." }
        val validStatuses = setOf(
            MinedPayoutRecord.STATUS_LOCAL_CANDIDATE,
            MinedPayoutRecord.STATUS_NOT_INDEXED,
            MinedPayoutRecord.STATUS_UNCONFIRMED,
            MinedPayoutRecord.STATUS_ONE_SOURCE,
            MinedPayoutRecord.STATUS_DISAGREEMENT,
            MinedPayoutRecord.STATUS_PAYOUT_MISMATCH,
            MinedPayoutRecord.STATUS_BLOCK_HASH_MISMATCH,
            MinedPayoutRecord.STATUS_RECHECK_REQUIRED,
            MinedPayoutRecord.STATUS_IMMATURE,
            MinedPayoutRecord.STATUS_MATURE,
            MinedPayoutRecord.STATUS_ORPHANED,
            MinedPayoutRecord.STATUS_UNAVAILABLE
        )
        for (index in 0 until array.length()) {
            val record = array.optJSONObject(index) ?: error("Invalid payout record.")
            require(isValidHash(record.optString("blockHash")) &&
                isValidHash(record.optString("transactionId"))) { "Invalid payout record hash." }
            require(record.optLong("blockHeight", 0L) in 1L..BitcoinHeaderStore.MAX_STORED_HEADERS &&
                record.optLong("amountSats", 0L) > 0L) { "Invalid payout record amount/height." }
            require(record.optString("payoutScriptHex").matches(Regex("(?i)([0-9a-f]{2}){2,100}"))) {
                "Invalid payout script in backup."
            }
            require(record.optInt("confirmations", 0) >= 0 &&
                record.optLong("verifiedBlockHeight", 0L) >= 0L &&
                record.optLong("foundAtMillis", 0L) >= 0L &&
                record.optLong("lastCheckedAtMillis", 0L) >= 0L) {
                "Invalid payout confirmation/time metadata."
            }
            val verifiedHash = record.optString("verifiedBlockHash", "")
            require(verifiedHash.isEmpty() || isValidHash(verifiedHash)) {
                "Invalid verified block hash in backup."
            }
            require(record.optString("status", MinedPayoutRecord.STATUS_LOCAL_CANDIDATE) in validStatuses) {
                "Unknown payout status in backup."
            }
            require(boundedText(record.optString("payoutAddressMasked", ""), 128) &&
                boundedText(record.optString("sourceAgreement", ""), 512) &&
                boundedText(record.optString("detail", ""), 4096)) {
                "Payout metadata text exceeds safe limits."
            }
        }
    }

    /**
     * A backup checksum detects accidental damage, but it is not a signature and
     * cannot authenticate explorer verification claims. Never import IMMATURE/MATURE
     * as trusted payout states; require a fresh two-source verification on this device.
     */
    internal fun requireFreshVerificationForImportedPayouts(array: JSONArray): JSONArray {
        val result = JSONArray()
        for (index in 0 until array.length()) {
            val record = JSONObject(array.getJSONObject(index).toString())
            val status = record.optString("status", MinedPayoutRecord.STATUS_LOCAL_CANDIDATE)
            if (status == MinedPayoutRecord.STATUS_IMMATURE || status == MinedPayoutRecord.STATUS_MATURE) {
                record.put("status", MinedPayoutRecord.STATUS_RECHECK_REQUIRED)
                    .put("confirmations", 0)
                    .put("verifiedBlockHash", "")
                    .put("verifiedBlockHeight", 0L)
                    .put("lastCheckedAtMillis", 0L)
                    .put("sourceAgreement", "Imported backup; fresh live verification required")
                    .put(
                        "detail",
                        "Imported confirmation metadata is not authenticated by the backup checksum. " +
                            "Run live verification against both explorers before treating this as a reward."
                    )
            }
            result.put(record)
        }
        return result
    }

    private fun boundedText(value: String, maxLength: Int): Boolean =
        value.length <= maxLength && value.none { it.code < 0x20 || it.code in 0x7f..0x9f }

    private fun mergePayoutArrays(existing: JSONArray, imported: JSONArray): JSONArray {
        val byHash = linkedMapOf<String, JSONObject>()
        for (source in listOf(imported, existing)) {
            for (index in 0 until source.length()) {
                val record = JSONObject(source.getJSONObject(index).toString())
                val hash = record.getString("blockHash").lowercase(Locale.US)
                val previous = byHash[hash]
                if (previous == null ||
                    record.optLong("lastCheckedAtMillis", 0L) > previous.optLong("lastCheckedAtMillis", 0L)
                ) byHash[hash] = record
            }
        }
        val ordered = byHash.values.sortedByDescending { it.optLong("foundAtMillis", 0L) }.take(10)
        return JSONArray().also { output -> ordered.forEach(output::put) }
    }

    private fun readBounded(input: InputStream, limit: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= limit) { "Backup manifest is too large." }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun writeBounded(input: InputStream, file: File, limit: Long): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        FileOutputStream(file).use { output ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= limit) { "Backup entry exceeds its size limit." }
                digest.update(buffer, 0, count)
                output.write(buffer, 0, count)
            }
            output.fd.sync()
        }
        return total to digest.digest().toHex()
    }

    private fun readSmallFile(file: File): ByteArray {
        require(file.length() <= MAX_JSON_BYTES) { "Backup JSON entry is too large." }
        return file.readBytes()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHex()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }
}
