package com.lottery.miner

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        const val DEFAULT_POOL_HOST = MinerDefaults.POOL_HOST
        const val DEFAULT_POOL_PORT = MinerDefaults.POOL_PORT
        private const val LEGACY_DEFAULT_POOL_HOST = "solo.ckpool.org"
        private const val EXTERNAL_REFRESH_MS = 30_000L
        private const val REQUEST_EXPORT_BACKUP = 7401
        private const val REQUEST_IMPORT_BACKUP = 7402
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var etAddress: EditText
    private lateinit var etHost: EditText
    private lateinit var etPort: EditText
    private lateinit var etThreads: EditText
    private lateinit var etTemp: EditText
    private lateinit var etBatt: EditText
    private lateinit var btn: Button
    private lateinit var btnActiveCooling: Button
    private lateinit var btnCoreNode: Button
    private lateinit var tvCoreNodeState: TextView
    private lateinit var btnPoolStats: Button
    private lateinit var btnExportDiagnostics: Button
    private lateinit var btnExportBackup: Button
    private lateinit var btnRestoreBackup: Button
    private lateinit var btnVerifyPayout: Button
    private lateinit var btnBenchmark: Button
    private lateinit var tvBenchmark: TextView
    private lateinit var btnMultiCoreBenchmark: Button
    private lateinit var btnBackgroundRun: Button
    private lateinit var btnSustainedBenchmark: Button
    private lateinit var tvMultiCoreBenchmark: TextView
    private lateinit var etMiningPower: EditText
    private lateinit var etElectricityTariff: EditText
    private lateinit var etPoolFee: EditText
    private lateinit var btnRefreshProfitability: Button
    private lateinit var tvProfitability: TextView
    @Volatile private var benchmarkRunning = false
    private val benchmarkThermalSampler = ThermalHeadroomSampler()
    @Volatile private var benchmarkThermalThresholds: Map<Int, Float>? = null
    @Volatile private var benchmarkThermalThresholdsAtMs = Long.MIN_VALUE
    @Volatile private var profitabilityFetchInFlight = false
    @Volatile private var payoutCheckInFlight = false
    private var lastBenchmarkHps = 0.0
    private lateinit var tvStats: TextView
    private lateinit var tvExternalStats: TextView
    private lateinit var tvLog: TextView
    private lateinit var pbSyncProgress: ProgressBar
    private lateinit var tvSyncProgress: TextView
    private var lastP2pLogVersion = Long.MIN_VALUE
    @Volatile private var externalPollInFlight = false
    private var lastExternalPollAt = 0L
    private var externalSnapshot: ExternalMiningSnapshot? = null
    private var externalSnapshotAddress: String? = null
    private var externalError: String? = null

    private val refresher = object : Runnable {
        override fun run() {
            try {
                refresh()
            } catch (failure: Exception) {
                updateTextIfChanged(
                    tvStats,
                    "Dashboard refresh error: ${failure.message ?: failure.javaClass.simpleName}"
                )
            } finally {
                handler.postDelayed(this, 1_000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        configureEdgeToEdgeInsets()
        etAddress = findViewById(R.id.etAddress)
        etHost = findViewById(R.id.etHost)
        etPort = findViewById(R.id.etPort)
        etThreads = findViewById(R.id.etThreads)
        etTemp = findViewById(R.id.etTemp)
        etBatt = findViewById(R.id.etBatt)
        btn = findViewById(R.id.btnToggle)
        btnActiveCooling = findViewById(R.id.btnActiveCooling)
        btnCoreNode = findViewById(R.id.btnCoreNode)
        tvCoreNodeState = findViewById(R.id.tvCoreNodeState)
        btnPoolStats = findViewById(R.id.btnPoolStats)
        btnExportDiagnostics = findViewById(R.id.btnExportDiagnostics)
        btnExportBackup = findViewById(R.id.btnExportBackup)
        btnRestoreBackup = findViewById(R.id.btnRestoreBackup)
        btnVerifyPayout = findViewById(R.id.btnVerifyPayout)
        btnBenchmark = findViewById(R.id.btnBenchmark)
        tvBenchmark = findViewById(R.id.tvBenchmark)
        btnMultiCoreBenchmark = findViewById(R.id.btnMultiCoreBenchmark)
        btnBackgroundRun = findViewById(R.id.btnBackgroundRun)
        btnSustainedBenchmark = findViewById(R.id.btnSustainedBenchmark)
        tvMultiCoreBenchmark = findViewById(R.id.tvMultiCoreBenchmark)
        etMiningPower = findViewById(R.id.etMiningPower)
        etElectricityTariff = findViewById(R.id.etElectricityTariff)
        etPoolFee = findViewById(R.id.etPoolFee)
        btnRefreshProfitability = findViewById(R.id.btnRefreshProfitability)
        tvProfitability = findViewById(R.id.tvProfitability)
        tvStats = findViewById(R.id.tvStats)
        tvExternalStats = findViewById(R.id.tvExternalStats)
        tvLog = findViewById(R.id.tvLog)
        PayoutWatchStore.latest(this)?.let(P2pSoloState::applyPayoutRecord)
        pbSyncProgress = findViewById(R.id.pbSyncProgress)
        tvSyncProgress = findViewById(R.id.tvSyncProgress)

        val cores = Runtime.getRuntime().availableProcessors()
        val p = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        updateActiveCoolingButton(p.getBoolean("activeCoolingModeEnabled", false))
        btnActiveCooling.setOnClickListener {
            val enabled = !p.getBoolean("activeCoolingModeEnabled", false)
            p.edit().putBoolean("activeCoolingModeEnabled", enabled).apply()
            updateActiveCoolingButton(enabled)
            Toast.makeText(
                this,
                if (enabled) {
                    "Active Cooling ON: OEM LIGHT cap ഒഴിവാക്കി; MODERATE/SEVERE, battery safety തുടരും."
                } else {
                    "Active Cooling OFF: പഴയ thermal policy പുനഃസ്ഥാപിച്ചു."
                },
                Toast.LENGTH_LONG
            ).show()
        }
        etAddress.setText(p.getString("address", null)?.takeIf { it.isNotBlank() } ?: MinerDefaults.DEFAULT_PAYOUT_ADDRESS)
        val savedHost = p.getString("host", null)
        val configuredHost = if (savedHost.isNullOrBlank() ||
            savedHost.equals(LEGACY_DEFAULT_POOL_HOST, ignoreCase = true)
        ) DEFAULT_POOL_HOST else savedHost
        etHost.setText(configuredHost)
        etPort.setText(p.getInt("port", DEFAULT_POOL_PORT).toString())
        if (configuredHost != savedHost) p.edit().putString("host", configuredHost).apply()
        etThreads.setText(p.getInt("threads", minOf(8, maxOf(1, cores))).coerceIn(1, 8).toString())
        etTemp.setText(p.getFloat("maxTemp", 40f).toString())
        etBatt.setText(p.getInt("maxBatt", 100).toString())
        lastBenchmarkHps = p.getString("lastBenchmarkHps", "0.0")?.toDoubleOrNull() ?: 0.0
        restoreBenchmarkResults()
        etMiningPower.setText(p.getString("miningPowerWatts", ""))
        etElectricityTariff.setText(p.getString("electricityTariff", ""))
        etPoolFee.setText(p.getString("poolFeePercent", "2.0"))

        btn.setOnClickListener {
            if (CoreSoloState.modeSelected && !MinerState.running) {
                CoreSoloState.modeSelected = false
                startMining()
            } else if (MinerState.running) {
                stopMining()
            } else {
                startMining()
            }
        }
        btnCoreNode.setOnClickListener {
            if (CoreSoloState.modeSelected && MinerState.running) {
                stopMining()
            } else if (MinerState.running) {
                Toast.makeText(this, "ആദ്യം നിലവിലെ mining mode stop ചെയ്യുക.", Toast.LENGTH_LONG).show()
            } else {
                showCoreNodeConfigDialog()
            }
        }
        btnPoolStats.setOnClickListener { openPoolStatistics() }
        btnExportDiagnostics.setOnClickListener { exportVerificationReport() }
        btnExportBackup.setOnClickListener { chooseBackupExport() }
        btnRestoreBackup.setOnClickListener { chooseBackupRestore() }
        btnVerifyPayout.setOnClickListener { verifyLatestPayout() }
        btnBenchmark.setOnClickListener { runSafeBenchmark() }
        btnMultiCoreBenchmark.setOnClickListener { runMultiCoreBenchmark() }
        btnBackgroundRun.setOnClickListener { requestBackgroundRunAllowance() }
        btnSustainedBenchmark.setOnClickListener { runSustainedBenchmark() }
        btnRefreshProfitability.setOnClickListener { refreshBitcoinProfitability() }

        // Keep legacy pool/market controls hidden. Expose the optional Bitcoin Core
        // path separately: the user's own fully synchronized Core node is the
        // consensus/template authority; Direct P2P remains header-only.
        listOf(
            R.id.etHost, R.id.etPort, R.id.btnPoolStats,
            R.id.etMiningPower, R.id.etElectricityTariff, R.id.etPoolFee,
            R.id.btnRefreshProfitability, R.id.tvProfitability, R.id.tvExternalStats,
            R.id.tvProfitabilityHeader, R.id.tvProfitabilityHelp
        ).forEach { id -> findViewById<View>(id)?.visibility = View.GONE }
        btn.text = "Start direct P2P mining"
        updateTextIfChanged(
            tvCoreNodeState,
            "Full-validation mode: connect your own fully synced Bitcoin Core node over private-network HTTPS. Direct P2P is header-only."
        )

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    /**
     * API 35+ enforces edge-to-edge for modern targets. Apply system-bar and
     * display-cutout insets to the scrolling root so controls remain reachable.
     */
    private fun configureEdgeToEdgeInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = findViewById<View>(R.id.rootScroll)
        val initialLeft = root.paddingLeft
        val initialTop = root.paddingTop
        val initialRight = root.paddingRight
        val initialBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
            val safeInsets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                initialLeft + safeInsets.left,
                initialTop + safeInsets.top,
                initialRight + safeInsets.right,
                initialBottom + safeInsets.bottom
            )
            windowInsets
        }
        ViewCompat.requestApplyInsets(root)
    }

    override fun onResume() {
        super.onResume()
        refreshBackgroundRunButton()
        handler.post(refresher)
    }

    private fun refreshBackgroundRunButton() {
        btnBackgroundRun.text = BackgroundRunPolicy.buttonLabel(
            BackgroundRunPolicy.isIgnoringBatteryOptimizations(this)
        )
    }

    /** Optional user-approved exemption; thermal and battery safety limits are unchanged. */
    private fun requestBackgroundRunAllowance() {
        if (BackgroundRunPolicy.isIgnoringBatteryOptimizations(this)) {
            Toast.makeText(this, "Background running is already allowed", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(BackgroundRunPolicy.requestIntent(this))
        } catch (_: Exception) {
            try {
                startActivity(BackgroundRunPolicy.settingsIntent())
            } catch (_: Exception) {
                Toast.makeText(
                    this,
                    "Open Settings > Battery and allow unrestricted background use for this app",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refresher)
    }


    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQUEST_EXPORT_BACKUP -> exportAppBackup(uri)
            REQUEST_IMPORT_BACKUP -> confirmBackupRestore(uri)
        }
    }

    private fun chooseBackupExport() {
        if (MinerState.running) {
            Toast.makeText(this, "Backup എടുക്കുന്നതിന് മുമ്പ് mining stop ചെയ്യുക.", Toast.LENGTH_LONG).show()
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "LotteryMiner-backup-v2.5.zip")
        }
        startActivityForResult(intent, REQUEST_EXPORT_BACKUP)
    }

    private fun chooseBackupRestore() {
        if (MinerState.running || benchmarkRunning || Sha256dBenchmark.isRunning() ||
            MultiCoreSha256dBenchmark.isRunning()
        ) {
            Toast.makeText(this, "Restore ചെയ്യുന്നതിന് മുമ്പ് mining/benchmark stop ചെയ്യുക.", Toast.LENGTH_LONG).show()
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
        }
        startActivityForResult(intent, REQUEST_IMPORT_BACKUP)
    }

    private fun exportAppBackup(uri: Uri) {
        Thread {
            val result = try {
                val output = contentResolver.openOutputStream(uri, "w")
                    ?: error("Backup destination തുറക്കാൻ കഴിഞ്ഞില്ല.")
                output.use { AppDataBackup.export(this, it) }
            } catch (failure: Exception) {
                "Backup പരാജയപ്പെട്ടു: " + (failure.message ?: failure.javaClass.simpleName)
            }
            runOnUiThread {
                Toast.makeText(this, result, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun confirmBackupRestore(uri: Uri) {
        AlertDialog.Builder(this)
            .setTitle("Restore Lottery Miner backup?")
            .setMessage(
                "ഈ backup-ലെ settings, payout history എന്നിവ നിലവിലെ values-ുമായി merge ചെയ്യും. " +
                    "Header journal SHA-256 checksum-നും Mainnet genesis മുതൽ ഓരോ header-ന്റെയും validation-നും ശേഷം മാത്രമേ സ്വീകരിക്കൂ. " +
                    "Mining നിർത്തിയിരിക്കണം. നിലവിലെ chain-നോട് പൊരുത്തമില്ലെങ്കിൽ അത് overwrite ചെയ്യില്ല."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Restore") { _, _ -> restoreAppBackup(uri) }
            .show()
    }

    private fun restoreAppBackup(uri: Uri) {
        if (MinerState.running) {
            Toast.makeText(this, "Mining പ്രവർത്തിക്കുമ്പോൾ restore അനുവദനീയമല്ല.", Toast.LENGTH_LONG).show()
            return
        }
        Thread {
            val result = try {
                val input = contentResolver.openInputStream(uri)
                    ?: error("Backup file തുറക്കാൻ കഴിഞ്ഞില്ല.")
                input.use { AppDataBackup.restore(this, it) }
            } catch (failure: Exception) {
                "Restore നിർത്തി; നിലവിലെ data സംരക്ഷിച്ചു: " +
                    (failure.message ?: failure.javaClass.simpleName)
            }
            runOnUiThread {
                Toast.makeText(this, result, Toast.LENGTH_LONG).show()
                if (result.startsWith("Restore വിജയിച്ചു")) {
                    PayoutWatchStore.latest(this)?.let(P2pSoloState::applyPayoutRecord)
                    val restored = getSharedPreferences("cfg", Context.MODE_PRIVATE)
                    etAddress.setText(restored.getString("address", MinerDefaults.DEFAULT_PAYOUT_ADDRESS))
                    etThreads.setText(restored.getInt("threads", minOf(8, maxOf(1, Runtime.getRuntime().availableProcessors()))).toString())
                    etTemp.setText(restored.getFloat("maxTemp", 40f).toString())
                    etBatt.setText(restored.getInt("maxBatt", 100).toString())
                    etMiningPower.setText(restored.getString("miningPowerWatts", ""))
                    etElectricityTariff.setText(restored.getString("electricityTariff", ""))
                    etPoolFee.setText(restored.getString("poolFeePercent", "2.0"))
                    restoreBenchmarkResults()
                }
            }
        }.start()
    }



    private fun updateActiveCoolingButton(enabled: Boolean) {
        btnActiveCooling.text = if (enabled) {
            "Active Cooling Mode · ON"
        } else {
            "Active Cooling Mode · OFF"
        }
        btnActiveCooling.contentDescription = if (enabled) {
            "Active Cooling Mode enabled. OEM LIGHT worker cap bypassed; MODERATE and SEVERE thermal safeguards remain active."
        } else {
            "Active Cooling Mode disabled. Conservative OEM LIGHT worker cap remains active."
        }
    }

    private fun restoreBenchmarkResults() {
        val preferences = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val singleRate = preferences.getString("lastBenchmarkHps", null)?.toDoubleOrNull()
        val singleHashes = preferences.getLong("lastBenchmarkHashes", 0L)
        val singleDuration = preferences.getLong("lastBenchmarkElapsedMillis", 0L)
        val singleAt = preferences.getLong("lastBenchmarkAtMillis", 0L)
        if (singleRate != null && singleRate.isFinite() && singleRate > 0.0 &&
            singleHashes > 0L && singleDuration > 0L
        ) {
            val hardware = if (preferences.getBoolean("lastBenchmarkHardwareSha", false)) "ON" else "OFF"
            val recordedAt = if (singleAt > 0L) {
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(java.util.Date(singleAt))
            } else "time unavailable"
            tvBenchmark.text = buildString {
                appendLine("ADAPTIVE MINING LAB · SAVED LOCAL MEASUREMENT")
                appendLine("Algorithm: Bitcoin SHA-256d · 1 physical CPU worker")
                appendLine("Measured: ${Util.fmtRate(singleRate)} · hashes: $singleHashes · duration: $singleDuration ms")
                appendLine("Hardware SHA-256: $hardware · recorded: $recordedAt")
                appendLine("Local synthetic-header benchmark; no P2P, block, shares, or earnings.")
            }
        }

        val rows = preferences.getString("lastMultiCoreBenchmarkMeasurements", "").orEmpty()
            .split(';')
            .mapNotNull { row ->
                val fields = row.split(',')
                if (fields.size != 4) return@mapNotNull null
                val workers = fields[0].toIntOrNull()
                val hashes = fields[1].toLongOrNull()
                val elapsed = fields[2].toLongOrNull()
                val rate = fields[3].toDoubleOrNull()
                if (workers == null || workers !in 1..8 || hashes == null || hashes <= 0L ||
                    elapsed == null || elapsed <= 0L || rate == null ||
                    !rate.isFinite() || rate <= 0.0
                ) null else Triple(workers, hashes, elapsed to rate)
            }
        val recommendedWorkers = preferences.getInt("lastMultiCoreBenchmarkWorkers", 0)
        val recommendedRate = preferences.getString("lastMultiCoreBenchmarkHps", null)?.toDoubleOrNull()
        val multiAt = preferences.getLong("lastMultiCoreBenchmarkAtMillis", 0L)
        if (rows.isNotEmpty() && recommendedWorkers in 1..8 &&
            recommendedRate != null && recommendedRate.isFinite() && recommendedRate > 0.0
        ) {
            val hardware = if (preferences.getBoolean("lastMultiCoreBenchmarkHardwareSha", false)) "ON" else "OFF"
            val recordedAt = if (multiAt > 0L) {
                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(java.util.Date(multiAt))
            } else "time unavailable"
            tvMultiCoreBenchmark.text = buildString {
                appendLine("ADAPTIVE MINING LAB · SAVED MULTI-CORE MEASUREMENTS")
                rows.forEach { (workers, hashes, timedRate) ->
                    appendLine(
                        "$workers worker(s): ${String.format(Locale.US, "%.2f MH/s", timedRate.second / 1_000_000.0)} " +
                            "· $hashes hashes · ${timedRate.first} ms"
                    )
                }
                appendLine("Recommended: $recommendedWorkers workers · ${Util.fmtRate(recommendedRate)}")
                appendLine("Hardware SHA-256: $hardware · recorded: $recordedAt")
                appendLine("Local benchmark only; no P2P, block, shares, or earnings.")
            }
        }
    }

    private fun runSafeBenchmark() {
        if (MinerState.running || benchmarkRunning || Sha256dBenchmark.isRunning() ||
            MultiCoreSha256dBenchmark.isRunning()
        ) {
            Toast.makeText(this, "Benchmark നടത്താൻ mining നിർത്തിയിരിക്കണം.", Toast.LENGTH_LONG).show()
            return
        }
        val configuredTemperatureLimit = etTemp.text.toString().trim().toDoubleOrNull()
            ?.takeIf { it.isFinite() && it in 30.0..45.0 } ?: 42.0
        if (!benchmarkSafetyAllowed(configuredTemperatureLimit)) {
            Toast.makeText(this, "Battery/thermal safety guard കാരണം benchmark ഇപ്പോൾ അനുവദിക്കുന്നില്ല.", Toast.LENGTH_LONG).show()
            return
        }
        benchmarkRunning = true
        btnBenchmark.isEnabled = false
        btnMultiCoreBenchmark.isEnabled = false
        btn.isEnabled = false
        tvBenchmark.text = "ADAPTIVE MINING LAB\nSHA-256d benchmark നടക്കുന്നു…\nPool connection ഇല്ല; share submit ചെയ്യില്ല."
        Thread {
            try {
                val result = Sha256dBenchmark.run(5_000L) {
                    benchmarkSafetyAllowed(configuredTemperatureLimit)
                }
                runOnUiThread {
                    lastBenchmarkHps = result.hashesPerSecond
                    getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
                        .putString("lastBenchmarkHps", result.hashesPerSecond.toString())
                        .putLong("lastBenchmarkHashes", result.hashes)
                        .putLong("lastBenchmarkElapsedMillis", result.elapsedMillis)
                        .putBoolean("lastBenchmarkHardwareSha", result.hardwareSha)
                        .putLong("lastBenchmarkAtMillis", System.currentTimeMillis())
                        .apply()
                    tvBenchmark.text = buildString {
                        appendLine("ADAPTIVE MINING LAB · LOCAL MEASUREMENT")
                        appendLine("Algorithm: Bitcoin SHA-256d")
                        appendLine("Workers: 1 physical CPU worker (single-worker measurement)")
                        appendLine("Measured: ${Util.fmtRate(result.hashesPerSecond)}")
                        appendLine("Hashes: ${result.hashes}")
                        appendLine("Duration: ${result.elapsedMillis} ms")
                        appendLine("Hardware SHA-256: ${if (result.hardwareSha) "ON" else "OFF"}")
                        appendLine("Stored as the latest local benchmark for estimates.")
                        appendLine("Other algorithm miners are not installed yet.")
                        appendLine("No pool shares or earnings are generated by this test.")
                    }
                    benchmarkRunning = false
                    btnBenchmark.isEnabled = true
                    btnMultiCoreBenchmark.isEnabled = true
                    btn.isEnabled = true
                }
            } catch (e: Exception) {
                runOnUiThread {
                    tvBenchmark.text = "Benchmark failed: ${e.message ?: e.javaClass.simpleName}"
                    benchmarkRunning = false
                    btnBenchmark.isEnabled = true
                    btnMultiCoreBenchmark.isEnabled = true
                    btn.isEnabled = true
                }
            }
        }.start()
    }

    private fun runMultiCoreBenchmark() {
        val deviceMaxWorkers = minOf(8, maxOf(1, Runtime.getRuntime().availableProcessors()))
        if (MinerState.running || benchmarkRunning || Sha256dBenchmark.isRunning() ||
            MultiCoreSha256dBenchmark.isRunning()
        ) {
            Toast.makeText(this, "Multi-core benchmark നടത്താൻ mining നിർത്തിയിരിക്കണം.", Toast.LENGTH_LONG).show()
            return
        }
        val configuredTemperatureLimit = etTemp.text.toString().trim().toDoubleOrNull()
            ?.takeIf { it.isFinite() && it in 30.0..45.0 } ?: 42.0
        val maxWorkers = minOf(
            deviceMaxWorkers,
            benchmarkWorkerLimit(configuredTemperatureLimit, deviceMaxWorkers)
        )
        if (maxWorkers < 1) {
            Toast.makeText(this, "Battery/thermal safety guard കാരണം benchmark ഇപ്പോൾ അനുവദിക്കുന്നില്ല.", Toast.LENGTH_LONG).show()
            return
        }

        benchmarkRunning = true
        btnBenchmark.isEnabled = false
        btnMultiCoreBenchmark.isEnabled = false
        btn.isEnabled = false
        tvMultiCoreBenchmark.text =
            "ADAPTIVE MINING LAB\n1–" + maxWorkers + " CPU workers അളക്കുന്നു…\nMining, network, pool share submission എല്ലാം നിർത്തിയിരിക്കണം."

        Thread {
            try {
                val result = MultiCoreSha256dBenchmark.run(
                    maxWorkers = maxWorkers,
                    durationPerWorkerMillis = 2_500L,
                    rounds = 3,
                    shouldContinue = { benchmarkSafetyAllowed(configuredTemperatureLimit) },
                    canRunWorkers = { stageWorkers ->
                        val liveLimit = benchmarkWorkerLimit(configuredTemperatureLimit, deviceMaxWorkers)
                        MultiCoreBenchmarkSafetyPolicy.allowsWorkerStage(stageWorkers, liveLimit)
                    },
                    onStageComplete = { stage ->
                        runOnUiThread {
                            tvMultiCoreBenchmark.text =
                                "ADAPTIVE MINING LAB · MULTI-CORE\n" +
                                "Completed " + stage.workers + "/" + maxWorkers + " workers (3-round median): " +
                                String.format(Locale.US, "%.2f MH/s", stage.hashesPerSecond / 1_000_000.0)
                        }
                    }
                )
                runOnUiThread {
                    val suggestedWorkers = result.recommendedWorkers
                    val suggestedRate = result.recommendedHashrateHps
                    etThreads.setText(suggestedWorkers.toString())
                    val measurementRecord = result.measurements.joinToString(";") { measurement ->
                        listOf(
                            measurement.workers.toString(),
                            measurement.hashes.toString(),
                            measurement.elapsedMillis.toString(),
                            measurement.hashesPerSecond.toString()
                        ).joinToString(",")
                    }
                    getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
                        .putInt("threads", suggestedWorkers)
                        .putString("lastMultiCoreBenchmarkHps", suggestedRate.toString())
                        .putInt("lastMultiCoreBenchmarkWorkers", suggestedWorkers)
                        .putString("lastMultiCoreBenchmarkMeasurements", measurementRecord)
                        .putBoolean("lastMultiCoreBenchmarkHardwareSha", result.hardwareSha)
                        .putLong("lastMultiCoreBenchmarkAtMillis", System.currentTimeMillis())
                        .apply()

                    tvMultiCoreBenchmark.text = buildString {
                        appendLine("ADAPTIVE MINING LAB · MULTI-CORE MEASUREMENT")
                        appendLine("Algorithm: Bitcoin SHA-256d · ARM hardware: " + if (result.hardwareSha) "ON" else "OFF")
                        result.measurements.forEach { measurement ->
                            appendLine(
                                measurement.workers.toString() + " worker(s): " +
                                String.format(Locale.US, "%.2f MH/s", measurement.hashesPerSecond / 1_000_000.0) +
                                " · " + measurement.elapsedMillis + " ms · " + measurement.hashes + " hashes · " +
                                measurement.sampleRatesHps.size + " samples"
                            )
                        }
                        appendLine("Suggested setting: " + suggestedWorkers + " workers")
                        appendLine(
                            "Suggested rate: " +
                            String.format(Locale.US, "%.2f MH/s", suggestedRate / 1_000_000.0)
                        )
                        appendLine("Method: 1 warm-up + 3 scored rounds per worker count; order rotated/reversed; rate shown is median.")
                        appendLine("Rule: fewest workers within 3% of the fastest median rate, to avoid needless heat.")
                        appendLine("CPU threads field updated; review it before starting mining.")
                        appendLine("Local synthetic-header benchmark only. No P2P, pool shares, block, or earnings.")
                        appendLine("Repeat later under similar battery/temperature conditions; phone thermal throttling can change results.")
                    }
                    benchmarkRunning = false
                    btnBenchmark.isEnabled = true
                    btnMultiCoreBenchmark.isEnabled = true
                    btn.isEnabled = true
                }
            } catch (problem: Exception) {
                runOnUiThread {
                    tvMultiCoreBenchmark.text =
                        "Multi-core benchmark stopped/failed: " + (problem.message ?: problem.javaClass.simpleName) + "\n" +
                        "No mining work or shares were submitted."
                    benchmarkRunning = false
                    btnBenchmark.isEnabled = true
                    btnMultiCoreBenchmark.isEnabled = true
                    btn.isEnabled = true
                }
            }
        }.start()
    }

    private fun currentBatteryTemperatureC(): Double? {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val raw = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
        return if (raw > 0) raw / 10.0 else null
    }

    /**
     * Sustained, cooldown-gated 4/6/8-worker benchmark. Advisory only: it fills the CPU
     * threads field when (and only when) enough cooled stages were measured. Live thermal
     * and battery limits still override any worker count during mining.
     */
    private fun runSustainedBenchmark() {
        if (MinerState.running || benchmarkRunning || Sha256dBenchmark.isRunning() ||
            MultiCoreSha256dBenchmark.isRunning()
        ) {
            Toast.makeText(this, "Benchmark നടത്താൻ mining നിർത്തിയിരിക്കണം.", Toast.LENGTH_LONG).show()
            return
        }
        val deviceMaxWorkers = minOf(8, maxOf(1, Runtime.getRuntime().availableProcessors()))
        val configuredTemperatureLimit = etTemp.text.toString().trim().toDoubleOrNull()
            ?.takeIf { it.isFinite() && it in 30.0..45.0 } ?: 42.0
        val maxWorkers = minOf(
            deviceMaxWorkers,
            benchmarkWorkerLimit(configuredTemperatureLimit, deviceMaxWorkers)
        )
        if (maxWorkers < 1) {
            Toast.makeText(this, "Battery/thermal safety guard കാരണം benchmark ഇപ്പോൾ അനുവദിക്കുന്നില്ല.", Toast.LENGTH_LONG).show()
            return
        }
        val baselineC = currentBatteryTemperatureC()
        benchmarkRunning = true
        btnBenchmark.isEnabled = false
        btnMultiCoreBenchmark.isEnabled = false
        btnSustainedBenchmark.isEnabled = false
        btn.isEnabled = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tvMultiCoreBenchmark.text =
            "SUSTAINED WORKER TEST\nഇത് ഏകദേശം 5–15 മിനിറ്റ് എടുക്കും; ഓരോ stage-നും മുമ്പ് ഫോൺ തണുക്കാൻ കാത്തിരിക്കും.\n" +
            "Idle battery temperature: " + (baselineC?.let { String.format(Locale.US, "%.1f°C", it) } ?: "unknown")

        fun progress(text: String) = runOnUiThread {
            tvMultiCoreBenchmark.text = "SUSTAINED WORKER TEST\n$text"
        }
        fun finish() {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            benchmarkRunning = false
            btnBenchmark.isEnabled = true
            btnMultiCoreBenchmark.isEnabled = true
            btnSustainedBenchmark.isEnabled = true
            btn.isEnabled = true
        }

        Thread {
            try {
                val result = MultiCoreSha256dBenchmark.runSustained(
                    maxWorkers = maxWorkers,
                    shouldContinue = { benchmarkSafetyAllowed(configuredTemperatureLimit) },
                    canRunWorkers = { stageWorkers ->
                        MultiCoreBenchmarkSafetyPolicy.allowsWorkerStage(
                            stageWorkers, benchmarkWorkerLimit(configuredTemperatureLimit, deviceMaxWorkers)
                        )
                    },
                    awaitCooled = {
                        // Minimum rest first so the SoC (not just the slow battery sensor) recovers,
                        // then wait up to 90 s more for the battery temperature to return near idle.
                        val restUntil = android.os.SystemClock.elapsedRealtime() + 30_000L
                        val giveUpAt = restUntil + 90_000L
                        var cooled = false
                        while (true) {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (!benchmarkSafetyAllowed(configuredTemperatureLimit)) break
                            if (now >= restUntil &&
                                ThermalRecoveryBenchmark.isCooled(currentBatteryTemperatureC(), baselineC)
                            ) { cooled = true; break }
                            if (now >= giveUpAt) break
                            Thread.sleep(1_000L)
                        }
                        cooled
                    },
                    onProgress = ::progress
                )
                runOnUiThread {
                    val selection = result.selection
                    val recommended = selection.recommended
                    if (recommended != null) {
                        etThreads.setText(recommended.workers.toString())
                        getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
                            .putInt("threads", recommended.workers)
                            .putInt("sustainedBenchmarkWorkers", recommended.workers)
                            .putString("sustainedBenchmarkHps", recommended.sustainedHps.toString())
                            .putLong("sustainedBenchmarkAtMillis", System.currentTimeMillis())
                            .apply()
                    }
                    tvMultiCoreBenchmark.text = buildString {
                        appendLine("SUSTAINED WORKER TEST · RESULT")
                        appendLine("Algorithm: Bitcoin SHA-256d · ARM hardware: " + if (result.hardwareSha) "ON" else "OFF")
                        selection.summaries.forEach { s ->
                            appendLine(
                                s.workers.toString() + " workers: sustained " +
                                String.format(Locale.US, "%.2f MH/s", s.sustainedHps / 1_000_000.0) +
                                " · first-slice " + String.format(Locale.US, "%.2f MH/s", s.peakHps / 1_000_000.0) +
                                " · heat loss " + String.format(Locale.US, "%.0f%%", s.dropFraction * 100.0) +
                                " · cooled stages " + s.cooledSamples + "/" + s.totalSamples +
                                (if (s.throttled) " · THROTTLED" else "") +
                                (if (!s.eligible) " · not enough cooled stages" else "")
                            )
                        }
                        if (result.blockedCounts.isNotEmpty()) {
                            appendLine("Not measured (live thermal/power cap forbade them): " + result.blockedCounts.joinToString(", "))
                        }
                        if (recommended != null) {
                            appendLine("Suggested setting: " + recommended.workers + " workers (CPU threads field updated; review before mining)")
                        } else {
                            appendLine("No setting was changed.")
                        }
                        appendLine(selection.reason)
                        appendLine("Local synthetic-header test only. No P2P, block, or earnings. Live safety limits still override worker count.")
                    }
                    finish()
                }
            } catch (problem: Exception) {
                runOnUiThread {
                    tvMultiCoreBenchmark.text =
                        "Sustained test stopped/failed: " + (problem.message ?: problem.javaClass.simpleName) + "\n" +
                        "No setting was changed and no mining work was submitted."
                    finish()
                }
            }
        }.start()
    }

    /**
     * Abort at Android MODERATE thermal status, below 25% battery, or at the
     * configured battery-temperature limit (capped at 42°C for this benchmark).
     */
    /**
     * Returns the maximum worker count currently allowed for diagnostics.
     * Uses the same OEM LIGHT/MODERATE/SEVERE thresholds as live mining.
     */
    private fun benchmarkWorkerLimit(
        configuredTemperatureLimit: Double,
        configuredWorkers: Int
    ): Int {
        val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return 0
        val level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return 0
        val batteryPercent = level * 100 / scale

        val rawTemperature = batteryIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
        val batteryTemperature = if (rawTemperature > 0) rawTemperature / 10.0 else null

        var thermalStatus = ThermalWorkerPolicy.UNKNOWN
        var headroom = Float.NaN
        var thresholds = emptyMap<Int, Float>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            thermalStatus = powerManager.currentThermalStatus
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                headroom = benchmarkThermalSampler.sample(android.os.SystemClock.elapsedRealtime()) {
                    runCatching { powerManager.getThermalHeadroom(10) }.getOrDefault(Float.NaN)
                }
                if (Build.VERSION.SDK_INT >= 35) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    val cached = benchmarkThermalThresholds
                    if (cached == null || benchmarkThermalThresholdsAtMs == Long.MIN_VALUE ||
                        now - benchmarkThermalThresholdsAtMs >= 60_000L
                    ) {
                        val fetched = runCatching { powerManager.getThermalHeadroomThresholds().toMap() }
                            .getOrDefault(cached ?: emptyMap())
                        benchmarkThermalThresholds = fetched
                        benchmarkThermalThresholdsAtMs = now
                        thresholds = fetched
                    } else {
                        thresholds = cached
                    }
                }
            }
        }

        return MultiCoreBenchmarkSafetyPolicy.maximumAllowedWorkers(
            configuredWorkers = configuredWorkers,
            batteryPercent = batteryPercent,
            batteryTemperatureC = batteryTemperature,
            configuredTemperatureLimitC = configuredTemperatureLimit,
            thermalStatus = thermalStatus,
            thermalHeadroom = headroom,
            thermalThresholds = thresholds
        )
    }

    private fun benchmarkSafetyAllowed(configuredTemperatureLimit: Double): Boolean {
        val configuredWorkers = minOf(8, maxOf(1, Runtime.getRuntime().availableProcessors()))
        return benchmarkWorkerLimit(configuredTemperatureLimit, configuredWorkers) >= 1
    }

    private fun refreshBitcoinProfitability() {
        if (profitabilityFetchInFlight) return
        val host = etHost.text.toString().trim().lowercase(Locale.US)
        if (!host.contains("ckpool")) {
            tvProfitability.text = "ഈ estimator നിലവിൽ CKPool solo Bitcoin mining-നു മാത്രമാണ്. മറ്റൊരു pool payout model ഇതിൽ ഉൾപ്പെടുത്തിയിട്ടില്ല."
            return
        }
        val liveRate = if (MinerState.running) {
            MinerState.hashrate.takeIf { it.isFinite() && it > 0.0 }
        } else {
            null
        }
        if (MinerState.running && liveRate == null) {
            tvProfitability.text = "Mining ഇപ്പോൾ 0 H/s ആണ്. Worker വീണ്ടും പ്രവർത്തിക്കുന്നതായി ഉറപ്പാക്കിയ ശേഷം estimate പുതുക്കുക."
            return
        }
        val rate = liveRate ?: lastBenchmarkHps
        if (!rate.isFinite() || rate <= 0.0) {
            tvProfitability.text = "ആദ്യം mining തുടങ്ങുകയോ Mining നിർത്തിയ ശേഷം safe SHA-256d benchmark നടത്തുകയോ ചെയ്യുക."
            return
        }
        val power = etMiningPower.text.toString().trim().toDoubleOrNull()
        val tariff = etElectricityTariff.text.toString().trim().toDoubleOrNull()
        val fee = etPoolFee.text.toString().trim().toDoubleOrNull()
        if (power == null || !power.isFinite() || power !in 0.1..200.0) {
            tvProfitability.text = "USB power meter ഉപയോഗിച്ച് mining മാത്രം ഉപയോഗിക്കുന്ന watts നൽകുക (0.1–200 W)."
            return
        }
        if (tariff == null || !tariff.isFinite() || tariff !in 0.0..1000.0) {
            tvProfitability.text = "നിങ്ങളുടെ വൈദ്യുതി നിരക്ക് ₹/kWh ആയി നൽകുക (0–1000)."
            return
        }
        if (fee == null || !fee.isFinite() || fee !in 0.0..100.0) {
            tvProfitability.text = "Pool fee 0–100% ഇടയിൽ നൽകുക. CKPool-ന്റെ സാധാരണ fee 2% ആണ്."
            return
        }
        getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
            .putString("miningPowerWatts", power.toString())
            .putString("electricityTariff", tariff.toString())
            .putString("poolFeePercent", fee.toString())
            .apply()

        profitabilityFetchInFlight = true
        btnRefreshProfitability.isEnabled = false
        tvProfitability.text = "Live Bitcoin difficulty, block subsidy, BTC/INR data പരിശോധിക്കുന്നു…"
        Thread {
            try {
                val snapshot = BitcoinMarketData.fetchSnapshot()
                val ageSeconds = ((System.currentTimeMillis() - snapshot.fetchedAtMillis) / 1000L).coerceAtLeast(0L)
                val result = MiningStrategy.estimate(
                    MiningEconomicsInput(
                        deviceHashrate = rate,
                        networkHashrate = snapshot.networkHashrateHps,
                        dailyNetworkRewardCoins = snapshot.dailySubsidyBtc,
                        coinPriceFiat = snapshot.btcPriceInr,
                        powerWatts = power,
                        electricityFiatPerKwh = tariff,
                        poolFeePercent = fee,
                        snapshotAgeSeconds = ageSeconds,
                        networkBlocksPerDay = BitcoinProfitSnapshot.AVERAGE_BLOCKS_PER_DAY,
                        payoutModel = PayoutModel.SOLO_BLOCK_REWARD
                    )
                )
                runOnUiThread {
                    val rateSource = if (liveRate != null) "live phone hashrate" else "last safe device benchmark"
                    tvProfitability.text = buildString {
                        appendLine("BITCOIN SOLO · EXPECTED VALUE (INR)")
                        appendLine("Rate source: $rateSource · ${Util.fmtRate(rate)}")
                        appendLine("BTC price: ₹${String.format(Locale.US, "%.2f", snapshot.btcPriceInr)}")
                        appendLine("Network difficulty: ${String.format(Locale.US, "%.4e", snapshot.difficulty)}")
                        appendLine("${NetworkHashrateEstimator.LABEL_NETWORK_FROM_EXTERNAL_DIFFICULTY}: ${Util.fmtRate(snapshot.networkHashrateHps)}")
                        appendLine("Block subsidy: ${String.format(Locale.US, "%.8f", snapshot.blockSubsidyBtc)} BTC")
                        appendLine("Daily subsidy assumption: ${String.format(Locale.US, "%.4f", snapshot.dailySubsidyBtc)} BTC (144 blocks; fees excluded)")
                        appendLine("Expected gross value/day: ${formatInr(result.grossFiatPerDay)}")
                        appendLine("Expected pool fee/day: ${formatInr(result.poolFeeFiatPerDay)} (${String.format(Locale.US, "%.2f", fee)}%)")
                        appendLine("Estimated electricity/day: ${formatInr(result.electricityFiatPerDay)} (${String.format(Locale.US, "%.2f", power)} W × 24 h)")
                        appendLine("Expected net value/day: ${formatInr(result.netFiatPerDay)}")
                        appendLine("Mean block wait estimate: ${formatExpectedBlockDays(result.expectedDaysPerBlock)}")
                        appendLine("Data age: ${ageSeconds}s · ${if (result.isFresh) "FRESH" else "STALE"}")
                        appendLine("WARNING: expected value only, not daily payout or guaranteed profit. Solo block rewards are rare and highly variable.")
                        if (result.netFiatPerDay <= 0.0) appendLine("RESULT: At these inputs, estimated electricity + pool costs exceed expected gross value.")
                        else appendLine("RESULT: Positive mathematical expectation only; payout timing risk remains extreme at phone hashrate.")
                    }
                    profitabilityFetchInFlight = false
                    btnRefreshProfitability.isEnabled = true
                }
            } catch (e: Exception) {
                runOnUiThread {
                    tvProfitability.text = "Profitability data unavailable: ${e.message ?: e.javaClass.simpleName}\nLast data is not reused as live. Try refresh later."
                    profitabilityFetchInFlight = false
                    btnRefreshProfitability.isEnabled = true
                }
            }
        }.start()
    }

    private fun formatInr(value: Double): String {
        if (!value.isFinite()) return "N/A"
        return if (kotlin.math.abs(value) >= 0.01) {
            "₹" + String.format(Locale.US, "%.4f", value)
        } else {
            "₹" + String.format(Locale.US, "%.3e", value)
        }
    }

    private fun formatExpectedBlockDays(days: Double): String {
        if (!days.isFinite() || days <= 0.0) return "not estimable"
        return when {
            days >= 365.0 * 100.0 -> String.format(Locale.US, "%.2e years", days / 365.0)
            days >= 365.0 -> String.format(Locale.US, "%.1f years", days / 365.0)
            days >= 1.0 -> String.format(Locale.US, "%.1f days", days)
            else -> String.format(Locale.US, "%.2f days", days)
        }
    }

    private fun openPoolStatistics() {
        val address = etAddress.text.toString().trim()
        if (!Util.isValidBitcoinAddress(address)) {
            Toast.makeText(this, "ആദ്യം ശരിയായ Bitcoin mainnet address നൽകുക.", Toast.LENGTH_LONG).show()
            return
        }
        val statsUri = Uri.parse("https://stats.ckpool.org/users/").buildUpon()
            .appendPath(address).build()
        startActivity(Intent(Intent.ACTION_VIEW, statsUri))
    }

    private fun exportVerificationReport() {
        val s = MinerState
        val address = etAddress.text.toString().trim().substringBefore('.')
        val maskedAddress = if (address.length >= 12) address.take(5) + "…" + address.takeLast(5)
            else if (address.isNotEmpty()) "provided (masked)" else "not set"
        val df = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US)
        val version = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown" } catch (_: Exception) { "unknown" }
        val headerJournalReport = try {
            val journal = java.io.File(filesDir, "bitcoin-mainnet-headers.dat")
            if (journal.exists()) {
                val bytes = journal.length()
                val completeRecords = bytes / BitcoinHeaderStore.HEADER_BYTES
                val trailingBytes = bytes % BitcoinHeaderStore.HEADER_BYTES
                "$completeRecords complete 80-byte records · $trailingBytes trailing/in-progress bytes · $bytes bytes"
            } else {
                "not created yet; no durable header batch has been saved"
            }
        } catch (failure: Exception) {
            "INTEGRITY ERROR: ${failure.message ?: failure.javaClass.simpleName}"
        }
        val benchmarkPreferences = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val singleBenchmarkRate = benchmarkPreferences.getString("lastBenchmarkHps", null)?.toDoubleOrNull()
        val singleBenchmarkHashes = benchmarkPreferences.getLong("lastBenchmarkHashes", 0L)
        val singleBenchmarkDuration = benchmarkPreferences.getLong("lastBenchmarkElapsedMillis", 0L)
        val singleBenchmarkHardware = benchmarkPreferences.getBoolean("lastBenchmarkHardwareSha", false)
        val singleBenchmarkAt = benchmarkPreferences.getLong("lastBenchmarkAtMillis", 0L)
        val singleBenchmarkDescription = singleBenchmarkRate?.let { rate ->
            val detail = if (singleBenchmarkHashes > 0L && singleBenchmarkDuration > 0L) {
                " · $singleBenchmarkHashes hashes · $singleBenchmarkDuration ms"
            } else {
                " · legacy rate only; rerun the benchmark to capture hashes and duration"
            }
            val hardware = if (singleBenchmarkAt > 0L) {
                if (singleBenchmarkHardware) "ON" else "OFF"
            } else {
                "not captured"
            }
            Util.fmtRate(rate) + detail + " · hardware SHA " + hardware
        } ?: "not measured"
        val multiBenchmarkRate = benchmarkPreferences.getString("lastMultiCoreBenchmarkHps", null)?.toDoubleOrNull()
        val multiBenchmarkWorkers = benchmarkPreferences.getInt("lastMultiCoreBenchmarkWorkers", 0)
        val multiBenchmarkRows = benchmarkPreferences.getString("lastMultiCoreBenchmarkMeasurements", "").orEmpty()
        val multiBenchmarkHardware = benchmarkPreferences.getBoolean("lastMultiCoreBenchmarkHardwareSha", false)
        val multiBenchmarkAt = benchmarkPreferences.getLong("lastMultiCoreBenchmarkAtMillis", 0L)
        // Capture lane, worker, and aggregate counters under the same state lock.
        // Reading each @Volatile property independently can mix different scan updates.
        val candidateDiagnostics = P2pSoloState.candidateDiagnosticsSnapshot()
        val candidateProgress = candidateDiagnostics.progress
        val candidateLaneTotal = candidateProgress.laneHashes.fold(0L) { sum, value ->
            Math.addExact(sum, value)
        }
        val candidateExpectedHashes = candidateProgress.expectedHashes
        val candidateStarted = candidateProgress.candidateHeight > 0L &&
            candidateProgress.scanStatus != "NOT_STARTED"
        val candidateCoveragePercent = if (candidateStarted && candidateExpectedHashes > 0L) {
            candidateProgress.hashes.toDouble() * 100.0 / candidateExpectedHashes.toDouble()
        } else 0.0
        val candidateTarget = P2pSoloState.currentBlockTarget
        val measuredRate = P2pSoloState.hashrate
        val expectedBlockSeconds = if (candidateTarget != null && measuredRate > 0.0) {
            BitcoinMiningProbability.expectedSeconds(candidateTarget, measuredRate)
        } else null
        val probability24h = if (candidateTarget != null && measuredRate > 0.0) {
            BitcoinMiningProbability.probabilityWithinSeconds(candidateTarget, measuredRate, 86_400.0)
        } else null
        val headerReplayPercent = when {
            P2pSoloState.headerReplayTotal > 0L ->
                P2pSoloState.headerReplayHeight.toDouble() * 100.0 /
                    P2pSoloState.headerReplayTotal.toDouble()
            P2pSoloState.headerReplayStatus == "NOT_REQUIRED" -> 100.0
            else -> null
        }
        val miningAiUpdated = candidateDiagnostics.miningAiUpdatedAtMillis.takeIf { it > 0L }
            ?.let { df.format(java.util.Date(it)) } ?: "not yet updated"
        val miningAiSnapshot = candidateDiagnostics.miningAiDecision
        val reportNowMillis = System.currentTimeMillis()
        val sessionStartMillis = P2pSoloState.sessionStartedAtMillis
        val sessionEndMillis = P2pSoloState.sessionStoppedAtMillis.takeIf { it > 0L } ?: reportNowMillis
        val sessionElapsedMillis = if (sessionStartMillis > 0L) {
            (sessionEndMillis - sessionStartMillis).coerceAtLeast(0L)
        } else 0L
        val sessionAverageHps = if (sessionElapsedMillis > 0L) {
            P2pSoloState.totalHashes.toDouble() * 1_000.0 / sessionElapsedMillis.toDouble()
        } else 0.0
        val currentCandidateId = if (candidateStarted) {
            "${candidateProgress.candidateHeight}:${candidateProgress.candidateParentHash}:0x${candidateProgress.extraNonce.toString(16)}"
        } else ""
        val miningAiSnapshotAgeMillis = miningAiSnapshot?.let {
            (android.os.SystemClock.elapsedRealtime() - it.sampledAtElapsedRealtimeMillis).coerceAtLeast(0L)
        }
        val report = buildString {
            appendLine("LOTTERY MINER — REAL DEVICE VERIFICATION")
            appendLine("Generated: ${df.format(java.util.Date())}")
            appendLine("App version: $version")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("CPU cores: ${Runtime.getRuntime().availableProcessors()}")
            appendLine("Active SHA256d backend: " + when (P2pSoloState.nativeSha2HardwareEnabled) {
                true -> "ARM SHA2 hardware acceleration ON (runtime self-test passed)" +
                    if (P2pSoloState.nativeInterleaveWays == 2) {
                        " · 2-way interleaved scan ON (bit-identical to single loop, measured faster on this device)"
                    } else {
                        " · single-nonce scan loop (2-way interleave not active)"
                    }
                false -> "portable scalar SHA256 fallback (runtime self-test passed)"
                null -> "not initialized in this session"
            })
            appendLine("Wallet (masked): $maskedAddress")
            appendLine("Mode: Direct Bitcoin Mainnet P2P; no pool/Gateway")
            appendLine("P2P session lifecycle: ${P2pSoloState.sessionLifecycle}")
            appendLine("P2P session started: " + (P2pSoloState.sessionStartedAtMillis.takeIf { it > 0L }
                ?.let { df.format(java.util.Date(it)) } ?: "not started in this app process"))
            P2pSoloState.sessionStoppedAtMillis.takeIf { it > 0L }?.let {
                appendLine("P2P session stopped: ${df.format(java.util.Date(it))}")
            }
            if (P2pSoloState.sessionError.isNotBlank()) {
                appendLine("P2P session last error: ${P2pSoloState.sessionError}")
            }
            if (P2pSoloState.sessionLifecycle == "NOT_STARTED") {
                appendLine("Session note: mining has not been started in this app process; tap Start Mining to begin a live P2P session.")
            }
            appendLine("Peers: ${P2pSoloState.peerCount}; block-serving peers: ${P2pSoloState.blockRelayPeerCount}; agreement: ${P2pSoloState.peerAgreement}")
            appendLine("Peer-sync header height/hash: ${P2pSoloState.headerHeight}/${P2pSoloState.headerHash.ifBlank { "not peer-synchronized" }}")
            appendLine(
                "Saved journal validation/cache: ${P2pSoloState.headerReplayStatus} · " +
                    "${P2pSoloState.headerReplayHeight}/${P2pSoloState.headerReplayTotal} records" +
                    (headerReplayPercent?.let { " · ${String.format(Locale.US, "%.2f%%", it)}" } ?: "")
            )
            if (P2pSoloState.headerReplayError.isNotBlank()) {
                appendLine("Header replay error: ${P2pSoloState.headerReplayError}")
            }
            appendLine("Persistent header journal: $headerJournalReport")
            val activeCoolingModeEnabled = getSharedPreferences("cfg", Context.MODE_PRIVATE)
                .getBoolean("activeCoolingModeEnabled", false)
            appendLine(
                "Active Cooling Mode (Direct P2P thermal policy): " +
                    if (activeCoolingModeEnabled) {
                        "ON · OEM LIGHT-only worker cap bypassed; MODERATE/SEVERE, battery and safety pauses retained; software policy only"
                    } else {
                        "OFF · conservative OEM LIGHT worker cap active; standard MODERATE/SEVERE, battery and safety pauses retained"
                    }
            )
            appendLine("Current candidate scan cumulative-average hashrate: ${Util.fmtRate(P2pSoloState.hashrate)}")
            appendLine("Session total SHA256d hashes: ${P2pSoloState.totalHashes}")
            appendLine("Session wall-clock average hashrate: ${Util.fmtRate(sessionAverageHps)} over " +
                "${String.format(Locale.US, "%.1f", sessionElapsedMillis / 1_000.0)} s " +
                "(includes connection, sync, and safety-pause time)")
            appendLine("Best SHA256d hash this session: ${P2pSoloState.bestHashDisplay.ifBlank { "not measured" }}")
            if (P2pSoloState.bestHashDisplay.isNotBlank()) {
                appendLine("Best observed hash difficulty (diff1-relative): ${String.format(Locale.US, "%.6g", P2pSoloState.bestHashDiff)}")
                appendLine("Best observed hash nonce/candidate: ${P2pSoloState.bestHashNonce}/${P2pSoloState.bestHashCandidateHeight} · ExtraNonce=0x${P2pSoloState.bestHashExtraNonce.toString(16)}")
                appendLine("Best observed hash is telemetry only; it is not a block unless it meets the active network target.")
            }
            appendLine("Candidate identity: " + if (candidateStarted) {
                "height=${candidateProgress.candidateHeight} · parent=${candidateProgress.candidateParentHash.ifBlank { "N/A" }} · ExtraNonce=0x${candidateProgress.extraNonce.toString(16)}"
            } else "not created (no candidate scan started)")
            appendLine("Candidate scan status: ${candidateProgress.scanStatus}")
            appendLine("Candidate scan coverage: " + if (candidateStarted) {
                "${candidateProgress.hashes}/${candidateExpectedHashes} hashes · ${String.format(Locale.US, "%.4f%%", candidateCoveragePercent)}"
            } else "N/A · no candidate scan started")
            if (miningAiSnapshot != null) {
                appendLine(
                    "Mining AI sample: candidateId=${miningAiSnapshot.sampledCandidateId} · " +
                        "hashes=${miningAiSnapshot.sampledCandidateHashes} · " +
                        "candidateElapsed=${String.format(Locale.US, "%.3f", miningAiSnapshot.sampledCandidateElapsedSeconds)} s · " +
                        "sampleRate=${Util.fmtRate(miningAiSnapshot.sampledHashrateHps)} · " +
                        "age=${miningAiSnapshotAgeMillis ?: 0L} ms"
                )
                when {
                    !candidateStarted -> appendLine("AI/live candidate comparison: no active candidate snapshot available")
                    miningAiSnapshot.sampledCandidateId != currentCandidateId ->
                        appendLine("AI/live candidate comparison: DIFFERENT CANDIDATES · counters are not comparable")
                    candidateProgress.hashes >= miningAiSnapshot.sampledCandidateHashes ->
                        appendLine(
                            "AI/live candidate comparison: SAME CANDIDATE · live=${candidateProgress.hashes} · " +
                                "delta since AI sample=${candidateProgress.hashes - miningAiSnapshot.sampledCandidateHashes} hashes"
                        )
                    else -> appendLine("AI/live candidate comparison: COUNTER REGRESSION · investigate telemetry ordering")
                }
            } else {
                appendLine("Mining AI sample: not yet available")
            }
            appendLine(
                "Mining AI advisory context (snapshot updated: $miningAiUpdated): " +
                    (miningAiSnapshot?.opportunitySummary ?: "Waiting for live mining telemetry")
            )
            miningAiSnapshot?.coinbaseRewardSats?.let {
                appendLine("AI coinbase subsidy (not a payout guarantee): ${String.format(Locale.US, "%.8f", it / 100_000_000.0)} BTC")
            }
            miningAiSnapshot?.candidateChainStatus?.let {
                appendLine("Mining AI candidate-chain status: $it")
            }
            miningAiSnapshot?.feeOpportunityStatus?.let {
                appendLine("Mining AI fee opportunity: $it")
            }
            miningAiSnapshot?.estimatedNetworkHashrateHps?.let {
                appendLine("${miningAiSnapshot?.networkHashrateBasis?.takeIf { b -> b.isNotBlank() } ?: NetworkHashrateEstimator.LABEL_NETWORK_FROM_TARGET}: ${Util.fmtRate(it)}")
            }
            miningAiSnapshot?.estimatedDeviceSharePercent?.let {
                appendLine("${NetworkHashrateEstimator.LABEL_DEVICE_SHARE}: ${NetworkHashrateEstimator.formatSharePercent(it)}")
            }
            miningAiSnapshot?.expectedBlocksPerDay?.let {
                appendLine("${NetworkHashrateEstimator.LABEL_EXPECTED_BLOCKS_PER_DAY}: ${String.format(Locale.US, "%.4e", it)}")
            }
            miningAiSnapshot?.targetDifficulty?.let {
                appendLine("AI target difficulty: ${String.format(Locale.US, "%.6g", it)}")
            }
            miningAiSnapshot?.candidateBestHashDifficulty?.let {
                appendLine("AI best hash in current candidate (diff1-relative): ${String.format(Locale.US, "%.6g", it)} (telemetry only)")
            }
            miningAiSnapshot?.let { snapshot ->
                appendLine("AI adaptive worker measurement: phase=${snapshot.measurementPhase} · samples=${snapshot.measurementSampleCount}")
                snapshot.measuredBestWorkerCount?.let { workers ->
                    val rate = snapshot.measuredBestHashrateHps
                    appendLine("AI best measured worker configuration: $workers worker(s)" +
                        (rate?.let { " · ${Util.fmtRate(it)}" } ?: ""))
                }
                snapshot.pendingWorkerCount?.let {
                    appendLine("AI next worker trial: $it worker(s) on a new candidate")
                }
            }
            appendLine("Last/current candidate hashes: ${candidateProgress.hashes}")
            appendLine("Last/current candidate lane-hash sum: ${candidateLaneTotal}")
            appendLine("Standalone single-worker diagnostic benchmark: $singleBenchmarkDescription")
            if (singleBenchmarkAt > 0L) {
                appendLine("Single-worker benchmark time: ${df.format(java.util.Date(singleBenchmarkAt))}")
            }
            appendLine(
                "Standalone multi-core diagnostic benchmark (separate from AI tuning): " +
                    if (multiBenchmarkWorkers in 1..8 && multiBenchmarkRate != null) {
                        "${multiBenchmarkWorkers} workers · ${Util.fmtRate(multiBenchmarkRate)} · hardware SHA " +
                            (if (multiBenchmarkHardware) "ON" else "OFF")
                    } else "not measured"
            )
            if (multiBenchmarkAt > 0L) {
                appendLine("Multi-core benchmark time: ${df.format(java.util.Date(multiBenchmarkAt))}")
            }
            if (multiBenchmarkRows.isNotBlank()) {
                appendLine("Multi-core measurements (worker count · rate · hashes · duration):")
                multiBenchmarkRows.split(';').forEach { row ->
                    val fields = row.split(',')
                    if (fields.size == 4) {
                        val workers = fields[0].toIntOrNull()
                        val hashes = fields[1].toLongOrNull()
                        val elapsed = fields[2].toLongOrNull()
                        val rate = fields[3].toDoubleOrNull()
                        if (workers != null && hashes != null && elapsed != null && rate != null && rate.isFinite()) {
                            appendLine(
                                "${workers} worker(s) · ${Util.fmtRate(rate)} · ${hashes} hashes · ${elapsed} ms"
                            )
                        }
                    }
                }
            }
            appendLine("Next-block target difficulty: " + if (P2pSoloState.currentNetworkDifficulty > 0.0) String.format(Locale.US, "%.6g", P2pSoloState.currentNetworkDifficulty) else "N/A")
            appendLine("Expected block interval at current measured rate: " + (expectedBlockSeconds?.let { BitcoinMiningProbability.formatExpectedInterval(it) } ?: "N/A"))
            appendLine("Chance of >=1 block in 24h at current measured rate: " + (probability24h?.let { BitcoinMiningProbability.formatProbabilityPercent(it) } ?: "N/A"))
            appendLine("Probability is statistical, not a guaranteed time, reward, or payout.")
            appendLine("Physical CPU threads: ${P2pSoloState.activeWorkers}/${P2pSoloState.configuredWorkers}; " +
                "candidate allocation: ${if (candidateStarted) candidateProgress.candidateWorkerCount.toString() else "N/A"}; allowed: ${P2pSoloState.allowedWorkers}")
            appendLine(
                "Worker policy: configured=${P2pSoloState.configuredWorkers} requested=${P2pSoloState.requestedWorkers} " +
                    "maximumAllowed=${P2pSoloState.maximumAllowedWorkers} effectiveAllowed=${P2pSoloState.allowedWorkers}; " +
                    "reason=${P2pSoloState.workerPolicyReason}"
            )
            appendLine("Lanes with hashes on last/current candidate: " +
                if (candidateStarted) "${candidateProgress.progressedLanes}/${candidateProgress.laneHashes.size}"
                else "N/A · no candidate scan started")
            appendLine("Local block candidate: ${P2pSoloState.lastBlockHash}")
            appendLine("PAYOUT STATUS: ${P2pSoloState.payoutStatus}")
            if (P2pSoloState.payoutTxid.isNotBlank()) {
                appendLine("Coinbase txid: ${P2pSoloState.payoutTxid}")
                appendLine("Local candidate block/height: ${P2pSoloState.payoutBlockHash}/${P2pSoloState.payoutBlockHeight}")
                appendLine("Explorer-confirmed block: ${P2pSoloState.payoutExplorerBlockHash.ifBlank { "not yet verified" }}")
                appendLine("Payout destination (masked): ${P2pSoloState.payoutAddressMasked}")
                appendLine("Coinbase amount: ${String.format(Locale.US, "%.8f BTC", P2pSoloState.payoutAmountSats / 100_000_000.0)}")
                appendLine("Explorer confirmations: ${P2pSoloState.payoutConfirmations}")
                appendLine("Explorer agreement: ${P2pSoloState.payoutSourceAgreement}")
                appendLine("Payout detail: ${P2pSoloState.payoutDetail}")
            }
            appendLine("Unsolicited block payload pushes sent: ${P2pSoloState.blockPayloadPushes}; incoming getdata payloads served: ${P2pSoloState.blockRequestsServed}")
            appendLine("Peer reject messages: ${P2pSoloState.peerRejectMessages}; latest=${P2pSoloState.lastPeerReject.ifBlank { "none" }}")
            appendLine("Peer header observed: ${P2pSoloState.peerHeaderObserved}; zero confirmations unless separately observed")
            appendLine("WARNING: header-only validation; not a full validating Bitcoin node.")
            appendLine("P2P status: ${P2pSoloState.status}")
            appendLine("Peer addresses: ${P2pSoloState.peerAddresses}")
            appendLine("Per-lane hashes (last/current candidate; sum=${candidateLaneTotal}): " +
                if (candidateStarted) candidateProgress.laneHashes.joinToString() else "not started")
            appendLine("Per-physical-worker hashes (sum=${candidateProgress.workerHashes.fold(0L) { sum, value -> Math.addExact(sum, value) }}): " +
                if (candidateStarted) candidateProgress.workerHashes.joinToString() else "not started")
            appendLine("Lane accounting: ${candidateProgress.laneAccountingStatus().name}")
            appendLine("Worker accounting: ${candidateProgress.workerAccountingStatus().name}")
            appendLine("Safety pause: ${P2pSoloState.pauseReason.ifBlank { "none" }}")
            appendLine("Battery/temperature: ${P2pSoloState.batteryPercent}/${P2pSoloState.batteryTemperatureC}")
            appendLine("Android thermal: ${P2pSoloState.thermalStatus}")
            appendLine("Recent direct-P2P log:")
            appendLine(P2pSoloState.logText().ifBlank { "No P2P log entries" })
            appendLine("Recent log:")
            appendLine(s.logText().ifBlank { "No log entries" })
            appendLine("Privacy: full wallet address and credentials are excluded.")
            appendLine("A peer getdata request means the peer requested the block payload; it does not prove acceptance or confirmation.")
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Lottery Miner real-device verification")
            putExtra(Intent.EXTRA_TEXT, report)
        }
        startActivity(Intent.createChooser(send, "Share verification report"))
    }

    private fun pollExternalStatsIfNeeded() {
        val address = etAddress.text.toString().trim()
        if (!Util.isValidBitcoinAddress(address)) {
            externalSnapshot = null
            externalSnapshotAddress = null
            externalError = null
            tvExternalStats.text = "FREE EXTERNAL MINING (OCEAN BTC)\nWallet address നൽകുക.\nഇത് സൗജന്യ hashrate നൽകുന്നില്ല; OCEAN-ൽ ഇതിനകം പ്രവർത്തിക്കുന്ന worker-കളുടെ കണക്കാണ്."
            return
        }
        val now = System.currentTimeMillis()
        if (externalPollInFlight || now - lastExternalPollAt < EXTERNAL_REFRESH_MS) return
        val requestedAddress = address.substringBefore('.')
        externalPollInFlight = true
        lastExternalPollAt = now
        Thread {
            try {
                val result = OceanStats.fetch(requestedAddress)
                runOnUiThread {
                    val currentAddress = etAddress.text.toString().trim().substringBefore('.')
                    externalPollInFlight = false
                    if (Util.isValidBitcoinAddress(currentAddress) && currentAddress == requestedAddress) {
                        externalSnapshot = result
                        externalSnapshotAddress = requestedAddress
                        externalError = null
                    } else {
                        // Never display an old wallet's asynchronous response for a newly edited address.
                        externalSnapshot = null
                        externalSnapshotAddress = null
                        externalError = null
                        lastExternalPollAt = 0L
                    }
                    renderExternalStats()
                }
            } catch (error: Exception) {
                runOnUiThread {
                    val currentAddress = etAddress.text.toString().trim().substringBefore('.')
                    externalPollInFlight = false
                    if (currentAddress == requestedAddress) {
                        externalError = error.message ?: "Connection unavailable"
                    } else {
                        externalSnapshot = null
                        externalSnapshotAddress = null
                        externalError = null
                        lastExternalPollAt = 0L
                    }
                    renderExternalStats()
                }
            }
        }.start()
    }

    private fun renderExternalStats() {
        val currentAddress = etAddress.text.toString().trim().substringBefore('.')
        val snapshot = externalSnapshot.takeIf { externalSnapshotAddress == currentAddress }
        val host = etHost.text.toString().trim().lowercase(Locale.US)
        val sb = StringBuilder()
        sb.append("EXTERNAL WORKER MONITOR · OCEAN BTC\n")
        sb.append("Auto refresh: 30 sec while app is open\n")
        if (snapshot != null) {
            val ageMs = System.currentTimeMillis() - snapshot.fetchedAtMillis
            val snapshotFresh = externalError == null && ageMs in 0..120_000L
            val oceanUserNotFound = snapshot.notice?.contains("no such user", ignoreCase = true) == true
            if (oceanUserNotFound) {
                sb.append("External worker hashrate: N/A (OCEAN user/worker record not found)\n")
                sb.append("Workers detected: സ്ഥിരീകരിക്കാനാവില്ല\n")
            } else {
                sb.append("External worker hashrate: ").append(Util.fmtRate(snapshot.totalHashrate)).append('\n')
                sb.append("Workers detected: ").append(snapshot.workers.size).append('\n')
            }
            snapshot.workers.forEach { worker ->
                sb.append("• ").append(worker.name)
                    .append(": ").append(Util.fmtRate(worker.hashrate))
                    .append(" (5m ").append(Util.fmtRate(worker.hashrate5m)).append(")").append('\n')
            }
            sb.append("Updated: ").append(java.text.SimpleDateFormat("HH:mm:ss", Locale.US)
                .format(java.util.Date(snapshot.fetchedAtMillis))).append('\n')
            if (snapshot.workers.isEmpty()) {
                if (oceanUserNotFound) {
                    sb.append("OCEAN API: ഓൺലൈൻ · ഈ വിലാസത്തിന് OCEAN user/worker record കണ്ടെത്തിയില്ല.\n")
                    sb.append("ഇത് API outage അല്ല; external hashrate സ്ഥിരീകരിക്കാനാവില്ല.\n")
                    if (!host.contains("ocean.xyz")) {
                        sb.append("ഫോൺ CKPool-ലാണ് mining ചെയ്യുന്നത്; CKPool worker-കൾ OCEAN പട്ടികയിൽ വരില്ല.\n")
                    }
                } else if (snapshot.notice != null) {
                    sb.append("OCEAN API: ഓൺലൈൻ · active OCEAN worker കണ്ടെത്തിയില്ല.\n")
                    if (!host.contains("ocean.xyz")) {
                        sb.append("ഫോൺ CKPool-ലാണ് mining ചെയ്യുന്നത്; CKPool worker-കൾ OCEAN പട്ടികയിൽ വരില്ല.\n")
                    } else {
                        sb.append("OCEAN-ൽ accepted worker share ലഭിക്കുന്നതുവരെ external worker കണക്കുകൾ ശൂന്യമായിരിക്കും.\n")
                    }
                } else {
                    sb.append("ഈ wallet-ൽ OCEAN worker ഒന്നും ഇതുവരെ കണ്ടെത്തിയിട്ടില്ല.\n")
                }
            }
            when {
                externalError != null -> {
                    sb.append("API refresh failed: ").append(externalError).append('\n')
                    sb.append("Last successful snapshot is shown for reference only; excluded from combined total.\n")
                }
                !snapshotFresh -> {
                    sb.append("Snapshot stale; excluded from combined total until a fresh response arrives.\n")
                }
                oceanUserNotFound -> {
                    sb.append("Combined total: OCEAN worker status സ്ഥിരീകരിക്കാത്തതിനാൽ കണക്കാക്കുന്നില്ല.\n")
                }
                host.contains("ocean.xyz") -> {
                    sb.append("Combined total: സുരക്ഷിതമായി കണക്കാക്കാനാവില്ല — phone worker OCEAN-ൽ ഉൾപ്പെട്ടിരിക്കാം.\n")
                }
                else -> {
                    sb.append("Combined total (phone + OCEAN external workers): ")
                        .append(Util.fmtRate(MinerState.hashrate + snapshot.totalHashrate)).append('\n')
                }
            }
        } else {
            sb.append("External hashrate: --\n")
            sb.append(if (externalError == null) "API പരിശോധിക്കുന്നു…" else "API unavailable: $externalError").append('\n')
            sb.append("External workers ലഭിക്കുന്നതുവരെ total-ൽ ചേർക്കില്ല.\n")
        }
        sb.append("കുറിപ്പ്: OCEAN API-യിൽ കണ്ടെത്തിയ യഥാർത്ഥ worker കണക്കുകൾ മാത്രം. API monitoring സൗജന്യമാണ്; mining power ലഭ്യമാക്കുന്നില്ല.")
        tvExternalStats.text = sb.toString()
    }

    private fun formatExpectedShareInterval(seconds: Double): String {
        if (!seconds.isFinite() || seconds <= 0.0) return "N/A"
        return when {
            seconds >= 86_400.0 -> String.format(Locale.US, "~%.0f ദിവസം", seconds / 86_400.0)
            seconds >= 3_600.0 -> String.format(Locale.US, "~%.1f മണിക്കൂർ", seconds / 3_600.0)
            seconds >= 60.0 -> String.format(Locale.US, "~%.0f മിനിറ്റ്", seconds / 60.0)
            else -> String.format(Locale.US, "~%.0f സെക്കൻഡ്", seconds)
        }
    }

    private fun startMining() {
        CoreSoloState.modeSelected = false
        if (!AppDataBackup.isAutomaticTimeEnabled(this)) {
            Toast.makeText(
                this,
                "Bitcoin Mainnet header time validation-ന് Android Settings-ൽ Automatic date & time ON ചെയ്യണം.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (benchmarkRunning || Sha256dBenchmark.isRunning() ||
            MultiCoreSha256dBenchmark.isRunning()
        ) {
            Toast.makeText(this, "Benchmark പൂർത്തിയായതിന് ശേഷം mining start ചെയ്യുക.", Toast.LENGTH_LONG).show()
            return
        }
        val addr = etAddress.text.toString().trim()
        if (!Util.isValidBitcoinPayoutAddress(addr)) {
            Toast.makeText(this, "ശരിയായ Bitcoin Mainnet wallet address നൽകുക. Direct P2P-ൽ .worker suffix ഉപയോഗിക്കരുത്.", Toast.LENGTH_LONG).show()
            return
        }
        val maxWorkers = minOf(8, maxOf(1, Runtime.getRuntime().availableProcessors()))
        val threads = etThreads.text.toString().trim().toIntOrNull()
        if (threads == null || threads !in 1..8 || threads > maxWorkers) {
            Toast.makeText(this, "CPU threads 1 മുതൽ $maxWorkers വരെ നൽകുക (പരമാവധി 8). 100 logical mining lanes സ്വയം ഉപയോഗിക്കും.", Toast.LENGTH_LONG).show()
            return
        }
        val maxTemp = etTemp.text.toString().trim().toDoubleOrNull()
        if (maxTemp == null || !maxTemp.isFinite() || maxTemp !in 30.0..45.0) {
            Toast.makeText(this, "സുരക്ഷയ്ക്കായി പരമാവധി താപനില 30–45°C ഇടയിൽ നൽകുക.", Toast.LENGTH_LONG).show()
            return
        }
        val maxBatt = etBatt.text.toString().trim().toIntOrNull()
        if (maxBatt == null || maxBatt !in 10..100) {
            Toast.makeText(this, "ബാറ്ററി പരിധി 10–100% ഇടയിൽ നൽകുക.", Toast.LENGTH_LONG).show()
            return
        }
        getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
            .putString("address", addr)
            .putInt("threads", threads)
            .putFloat("maxTemp", maxTemp.toFloat())
            .putInt("maxBatt", maxBatt)
            .apply()

        val intent = Intent(this, MinerService::class.java)
            .setAction(MinerService.ACTION_START_P2P)
            .putExtra(MinerService.EXTRA_ADDRESS, addr)
            .putExtra(MinerService.EXTRA_THREADS, threads)
            .putExtra(MinerService.EXTRA_MAX_TEMP, maxTemp)
            .putExtra(MinerService.EXTRA_MAX_BATT, maxBatt)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun showCoreNodeConfigDialog() {
        if (benchmarkRunning || Sha256dBenchmark.isRunning() || MultiCoreSha256dBenchmark.isRunning()) {
            Toast.makeText(this, "Benchmark പൂർത്തിയായതിന് ശേഷം Core mining start ചെയ്യുക.", Toast.LENGTH_LONG).show()
            return
        }
        val address = etAddress.text.toString().trim()
        if (!Util.isValidBitcoinPayoutAddress(address)) {
            Toast.makeText(this, "ശരിയായ Bitcoin Mainnet wallet address നൽകുക.", Toast.LENGTH_LONG).show()
            return
        }
        val store = BitcoinCoreRpcConfigStore(this)
        val saved = try { store.load() } catch (failure: Exception) {
            Toast.makeText(this, "Saved RPC credentials തുറക്കാൻ കഴിഞ്ഞില്ല: ${failure.message}", Toast.LENGTH_LONG).show()
            return
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(4))
        }
        val endpoint = EditText(this).apply {
            hint = "https://your-private-node.example:8332/"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setText(saved?.endpoint.orEmpty())
        }
        val username = EditText(this).apply {
            hint = "Bitcoin Core RPC username"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            setText(saved?.authMaterial?.substringBefore(':').orEmpty())
        }
        val password = EditText(this).apply {
            hint = if (saved == null) "Bitcoin Core RPC password" else "New password (leave blank to keep saved password)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        panel.addView(endpoint, LinearLayout.LayoutParams(-1, dp(52)))
        panel.addView(username, LinearLayout.LayoutParams(-1, dp(52)))
        panel.addView(password, LinearLayout.LayoutParams(-1, dp(52)))
        val dialog = AlertDialog.Builder(this)
            .setTitle("Bitcoin Core Mainnet solo mode")
            .setMessage("നിങ്ങളുടെ സ്വന്തം fully synchronized Bitcoin Core node മാത്രം ഉപയോഗിക്കുക. Remote RPC HTTPS/private VPN വഴി മാത്രം; public internet-ൽ RPC port തുറക്കരുത്. ഇത് pool അല്ല.")
            .setView(panel)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save & start", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    val endpointValue = endpoint.text.toString().trim()
                    val usernameValue = username.text.toString().trim().ifBlank {
                        saved?.authMaterial?.substringBefore(':').orEmpty()
                    }
                    val passwordValue = password.text.toString().ifBlank {
                        saved?.authMaterial?.substringAfter(':') ?: ""
                    }
                    store.save(endpointValue, usernameValue, passwordValue)
                    dialog.dismiss()
                    startCoreMining(address)
                } catch (failure: Exception) {
                    Toast.makeText(this, failure.message ?: "Core settings invalid", Toast.LENGTH_LONG).show()
                }
            }
        }
        dialog.show()
    }

    private fun startCoreMining(address: String) {
        val maxWorkers = minOf(8, maxOf(1, Runtime.getRuntime().availableProcessors()))
        val threads = etThreads.text.toString().trim().toIntOrNull()
        if (threads == null || threads !in 1..maxWorkers) {
            Toast.makeText(this, "ഈ ഫോണിൽ അനുവദിച്ച CPU workers 1–$maxWorkers വരെ മാത്രം നൽകുക.", Toast.LENGTH_LONG).show()
            return
        }
        val maxTemp = etTemp.text.toString().trim().toDoubleOrNull()
        if (maxTemp == null || !maxTemp.isFinite() || maxTemp !in 30.0..45.0) {
            Toast.makeText(this, "സുരക്ഷയ്ക്കായി temperature limit 30–45°C നൽകുക.", Toast.LENGTH_LONG).show()
            return
        }
        val maxBattery = etBatt.text.toString().trim().toIntOrNull()
        if (maxBattery == null || maxBattery !in 50..100) {
            Toast.makeText(this, "Core mode battery pause limit 50–100% നൽകുക.", Toast.LENGTH_LONG).show()
            return
        }
        getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
            .putString("address", address)
            .putInt("threads", threads)
            .putFloat("maxTemp", maxTemp.toFloat())
            .putInt("maxBatt", maxBattery)
            .apply()
        CoreSoloState.reset()
        val intent = Intent(this, MinerService::class.java)
            .setAction(MinerService.ACTION_START_CORE)
            .putExtra(MinerService.EXTRA_ADDRESS, address)
            .putExtra(MinerService.EXTRA_THREADS, threads)
            .putExtra(MinerService.EXTRA_MAX_TEMP, maxTemp)
            .putExtra(MinerService.EXTRA_MAX_BATT, maxBattery)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun stopMining() {
        startService(Intent(this, MinerService::class.java).setAction(MinerService.ACTION_STOP))
    }

    /** Read-only dual-explorer payout check; it never signs or broadcasts a transaction. */
    private fun verifyLatestPayout() {
        if (payoutCheckInFlight) return
        val record = PayoutWatchStore.latest(this)
        if (record == null) {
            Toast.makeText(this, "ഇതുവരെ local block candidate ഇല്ല; പരിശോധിക്കാൻ payout record ഇല്ല.", Toast.LENGTH_LONG).show()
            return
        }
        payoutCheckInFlight = true
        btnVerifyPayout.isEnabled = false
        updateTextIfChanged(tvSyncProgress, "Blockstream + mempool.space: public coinbase transaction verification…")
        Thread({
            val result = try {
                BitcoinPayoutExplorerVerifier.verify(record)
            } catch (failure: Exception) {
                PayoutVerification(
                    MinedPayoutRecord.STATUS_UNAVAILABLE, 0, "", 0L,
                    "Explorer check failed", failure.message ?: failure.javaClass.simpleName
                )
            }
            val updated = record.copy(
                status = result.status,
                confirmations = result.confirmations,
                verifiedBlockHash = result.blockHash,
                verifiedBlockHeight = result.blockHeight,
                sourceAgreement = result.sourceAgreement,
                lastCheckedAtMillis = result.checkedAtMillis,
                detail = result.detail
            )
            val saved = PayoutWatchStore.update(this, updated)
            val authoritative = if (saved) {
                PayoutWatchStore.all(this).firstOrNull {
                    it.blockHash.equals(record.blockHash, ignoreCase = true)
                }
            } else null
            runOnUiThread {
                // Apply only the record actually persisted. A slower manual check must
                // not make the dashboard regress behind a newer background verification.
                authoritative?.let(P2pSoloState::applyPayoutRecord)
                payoutCheckInFlight = false
                btnVerifyPayout.isEnabled = true
                updateTextIfChanged(
                    tvSyncProgress,
                    if (authoritative != null) "Payout verification: ${authoritative.status}" else "Verification finished; local record could not be updated"
                )
                refresh()
                Toast.makeText(
                    this,
                    authoritative?.let { "Payout status: ${it.status}" } ?: "Payout result not saved; showing last stored status",
                    Toast.LENGTH_LONG
                ).show()
            }
        }, "lottery-payout-manual-check").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
            start()
        }
    }

    private fun updateTextIfChanged(view: TextView, value: String) {
        if (view.text.toString() != value) view.text = value
    }

    private fun renderP2pLoading(running: Boolean, status: String, hashrate: Double, pauseReason: String) {
        val normalized = status.lowercase(Locale.US)
        val syncing = running && hashrate <= 0.0 && listOf(
            "discover", "connect", "sync", "revalidat", "validat", "verif", "start"
        ).any(normalized::contains)
        val paused = running && pauseReason.isNotBlank()
        pbSyncProgress.visibility = if (syncing) View.VISIBLE else View.GONE
        tvSyncProgress.visibility = if (syncing || paused) View.VISIBLE else View.GONE
        val message = if (paused) "Safety pause: $pauseReason" else status
        updateTextIfChanged(tvSyncProgress, message)
    }

    private fun refresh() {
        val s = MinerState
        if (CoreSoloState.modeSelected) {
            val core = CoreSoloState.snapshot
            val active = s.running
            updateTextIfChanged(btnCoreNode, if (active) "Stop Bitcoin Core solo mining" else if (core.state == BitcoinCoreSoloMiningEngine.State.PAUSED_THERMAL) "Resume Bitcoin Core mining" else "Restart Bitcoin Core solo mining")
            btnCoreNode.isEnabled = true
            updateTextIfChanged(btn, if (active) "Bitcoin Core mode is active" else "Switch to direct P2P mining")
            btn.isEnabled = !active
            updateTextIfChanged(tvCoreNodeState, core.message)
            val coreStats = StringBuilder()
            coreStats.append("MODE: BITCOIN CORE MAINNET SOLO\n")
            coreStats.append("Pool / Gateway / external hashrate: NOT USED\n")
            coreStats.append("State: ").append(core.state.name).append('\n')
            coreStats.append("Message: ").append(core.message).append('\n')
            if (core.height != null) {
                coreStats.append("Template height: ").append(core.height).append('\n')
                coreStats.append("Template parent: ").append(core.parentHash).append('\n')
            }
            if (core.proposalStatus.isNotBlank()) {
                coreStats.append("Template transactions (excl. coinbase): ").append(core.templateTransactions).append('\n')
                coreStats.append("Template fees (node-reported): ").append(core.templateFeesSats)
                    .append(" sats · subsidy ").append(core.templateSubsidySats)
                    .append(" sats · transaction weight ").append(core.templateTransactionWeight).append(" WU\n")
                coreStats.append("Block validation by your Core node: ").append(core.proposalStatus).append('\n')
            }
            coreStats.append("Phone SHA256d: ").append(Util.fmtRate(core.hashesPerSecond)).append('\n')
            coreStats.append("CPU workers: ").append(core.activeWorkers).append('/').append(s.totalThreads).append('\n')
            coreStats.append("Logical nonce lanes: ").append(core.logicalLanes).append(" (not CPU cores)\n")
            coreStats.append("Total real hashes this session: ").append(String.format(Locale.US, "%.3e", core.hashes.toDouble())).append('\n')
            coreStats.append("Full uint32 nonce coverage completed: ").append(if (core.nonceSpaceCompleted) "yes" else "no").append('\n')
            if (core.candidateHash.isNotBlank()) {
                coreStats.append("Candidate / best hash: ").append(core.candidateHash).append('\n')
            }
            if (core.submitResult.isNotBlank()) {
                coreStats.append("submitblock response: ").append(core.submitResult).append('\n')
            }
            coreStats.append("Exact block observed in Core active chain: ").append(if (core.activeChainAccepted) "YES" else "NO / NOT VERIFIED").append('\n')
            coreStats.append("Payout note: coinbase remains immature for 100 confirmations; no payout is claimed before verification.")
            updateTextIfChanged(tvStats, coreStats.toString())
            renderP2pLoading(active, core.message, core.hashesPerSecond, if (core.state == BitcoinCoreSoloMiningEngine.State.PAUSED || core.state == BitcoinCoreSoloMiningEngine.State.PAUSED_THERMAL) core.message else "")
            updateTextIfChanged(tvLog, core.message)
            return
        }
        btnCoreNode.isEnabled = !s.running
        updateTextIfChanged(btnCoreNode, "Use my Bitcoin Core node (optional)")
        btn.isEnabled = true
        if (P2pSoloState.modeSelected) {
            updateTextIfChanged(
                btn,
                if (s.running) "Stop direct P2P mining" else "Start direct P2P mining"
            )
            renderP2pLoading(s.running, P2pSoloState.status, P2pSoloState.hashrate, P2pSoloState.pauseReason)
            val p = P2pSoloState
            val sb = StringBuilder()
            sb.append("MODE: DIRECT BITCOIN MAINNET P2P ONLY\n")
            sb.append("Pool / Gateway: NOT USED\n")
            sb.append("Status: ").append(p.status).append('\n')
            sb.append("Independent header peers: ").append(p.peerCount).append('/').append(2).append(" minimum\n")
            sb.append("Block-serving peers: ").append(p.blockRelayPeerCount)
                .append(" (at least 1 required for block relay)\n")
            if (p.peerAddresses.isNotEmpty()) sb.append("Peer IPs: ").append(p.peerAddresses).append('\n')
            sb.append("Header sync height: ").append(p.headerHeight).append('\n')
            sb.append("Header-chain tip: ").append(p.headerHash.ifBlank { "not peer-synchronized" }).append('\n')
            if (p.headerReplayStatus != "NOT_STARTED") {
                val replayPercent = if (p.headerReplayTotal > 0L) {
                    p.headerReplayHeight.toDouble() * 100.0 / p.headerReplayTotal.toDouble()
                } else if (p.headerReplayStatus == "NOT_REQUIRED") 100.0 else 0.0
                sb.append("Saved journal validation/cache: ").append(p.headerReplayStatus)
                    .append(" · ").append(p.headerReplayHeight).append('/').append(p.headerReplayTotal)
                    .append(" records · ").append(String.format(Locale.US, "%.2f%%", replayPercent)).append('\n')
                if (p.headerReplayError.isNotBlank()) {
                    sb.append("Header replay error: ").append(p.headerReplayError).append('\n')
                }
            }
            sb.append("Peer agreement: ").append(p.peerAgreement).append('\n')
            sb.append("Phone SHA256d: ").append(Util.fmtRate(p.hashrate))
                .append(if (s.hwSha) " [ARM SHA2]" else " [software SHA256]").append('\n')
            sb.append("CPU execution threads: ").append(p.activeWorkers).append('/').append(p.configuredWorkers)
                .append(" · candidate allocation: ").append(p.candidateWorkerCount)
                .append(" · allowed: ").append(p.allowedWorkers).append('\n')
            sb.append("Worker policy: requested ").append(p.requestedWorkers)
                .append(" · thermal/power cap ").append(p.maximumAllowedWorkers)
                .append(" · effective ").append(p.allowedWorkers)
                .append(" · ").append(p.workerPolicyReason).append('\n')
            sb.append("MINING AI AGENT: ").append(p.miningAiStatus).append('\n')
            sb.append("AI action: ").append(p.miningAiAction).append('\n')
            sb.append("Next-candidate worker choice: ").append(p.miningAiWorkerCount)
                .append('/').append(p.maximumAllowedWorkers)
                .append(" (safety cap always wins)").append('\n')
            sb.append("Difficulty trend: ").append(p.miningAiDifficultyForecast)
            p.miningAiDifficultyChangePercent?.let {
                sb.append(" · projected change ").append(String.format(Locale.US, "%.2f%%", it))
            }
            sb.append('\n')
            sb.append("AI-estimated block interval at measured rate: ")
                .append(p.miningAiExpectedBlockInterval).append('\n')
            p.miningAiChance24hPercent?.let {
                sb.append("Current-target 24h chance: ")
                    .append(String.format(Locale.US, "%.4e%%", it)).append('\n')
            }
            p.miningAiEstimatedNetworkHashrateHps?.let {
                sb.append(NetworkHashrateEstimator.LABEL_NETWORK_FROM_TARGET).append(": ").append(Util.fmtRate(it))
                    .append('\n')
            }
            p.miningAiEstimatedDeviceSharePercent?.let {
                sb.append(NetworkHashrateEstimator.LABEL_DEVICE_SHARE).append(": ")
                    .append(NetworkHashrateEstimator.formatSharePercent(it)).append('\n')
            }
            p.miningAiExpectedBlocksPerDay?.let {
                sb.append(NetworkHashrateEstimator.LABEL_EXPECTED_BLOCKS_PER_DAY).append(": ")
                    .append(String.format(Locale.US, "%.4e", it)).append('\n')
            }
            p.miningAiTargetDifficulty?.let {
                sb.append("AI target difficulty: ").append(String.format(Locale.US, "%.6g", it)).append('\n')
            }
            p.miningAiCandidateBestHashDifficulty?.let {
                sb.append("AI best hash in current candidate (diff1-relative): ")
                    .append(String.format(Locale.US, "%.6g", it)).append(" (telemetry only)").append('\n')
            }
            sb.append("AI adaptive worker measurement: ").append(p.miningAiMeasurementPhase)
                .append(" · samples=").append(p.miningAiMeasurementSampleCount).append('\n')
            p.miningAiMeasuredBestWorkerCount?.let { workers ->
                sb.append("AI best measured worker configuration: ").append(workers).append(" worker(s)")
                p.miningAiMeasuredBestHashrateHps?.let { sb.append(" · ").append(Util.fmtRate(it)) }
                sb.append('\n')
            }
            p.miningAiPendingWorkerCount?.let {
                sb.append("AI next worker trial: ").append(it).append(" worker(s) on a new candidate").append('\n')
            }
            p.miningAiCoinbaseRewardSats?.let {
                sb.append("AI coinbase subsidy (not a payout guarantee): ")
                    .append(String.format(Locale.US, "%.8f", it / 100_000_000.0)).append(" BTC").append('\n')
            }
            sb.append("AI candidate-chain status: ").append(p.miningAiCandidateChainStatus).append('\n')
            sb.append("AI fee opportunity: ").append(p.miningAiFeeOpportunityStatus).append('\n')
            sb.append("AI opportunity context: ").append(p.miningAiOpportunitySummary).append('\n')
            if (p.miningAiReason.isNotBlank()) {
                sb.append("AI reasoning: ").append(p.miningAiReason).append('\n')
            }
            sb.append("Logical nonce lanes progressed: ").append(p.progressedLanes).append('/').append(p.configuredLanes)
                .append(" · SHA256d consensus equation unchanged").append('\n')
            sb.append("Total real hashes (P2P session): ").append(String.format(Locale.US, "%.3e", p.totalHashes.toDouble())).append('\n')
            sb.append("Best SHA256d hash this session: ").append(p.bestHashDisplay.ifBlank { "not measured" }).append('\n')
            if (p.bestHashDisplay.isNotBlank()) {
                sb.append("Best observed hash difficulty (diff1-relative): ")
                    .append(String.format(Locale.US, "%.6g", p.bestHashDiff))
                    .append(" · nonce=").append(p.bestHashNonce?.toString() ?: "N/A")
                    .append(" · candidate height=").append(p.bestHashCandidateHeight)
                    .append(" · ExtraNonce=0x").append(p.bestHashExtraNonce.toString(16)).append('\n')
                sb.append("Best observed hash is telemetry only; it is not a block unless it meets the active network target.").append('\n')
            }
            val coveragePercent = if (p.currentCandidateExpectedHashes > 0L) {
                p.currentCandidateHashes.toDouble() * 100.0 / p.currentCandidateExpectedHashes.toDouble()
            } else 0.0
            sb.append("Candidate ID: height=").append(p.currentCandidateHeight)
                .append(" · parent=").append(p.currentCandidateParentHash.take(16).ifBlank { "N/A" })
                .append("… · ExtraNonce=0x").append(p.currentCandidateExtraNonce.toString(16))
                .append(" · status=").append(p.currentCandidateScanStatus).append('\n')
            sb.append("Candidate scan coverage: ").append(p.currentCandidateHashes)
                .append('/').append(p.currentCandidateExpectedHashes).append(" hashes · ")
                .append(String.format(Locale.US, "%.4f%%", coveragePercent)).append('\n')
            sb.append("Current/last candidate hashes: ").append(p.currentCandidateHashes).append('\n')
            p.currentBlockTarget?.let { target ->
                sb.append("Next-block difficulty: ").append(String.format(Locale.US, "%.6g", p.currentNetworkDifficulty)).append('\n')
                if (p.hashrate > 0.0) {
                    val expected = BitcoinMiningProbability.expectedSeconds(target, p.hashrate)
                    val chance24h = BitcoinMiningProbability.probabilityWithinSeconds(target, p.hashrate, 86_400.0)
                    sb.append("Expected block interval (statistical): ").append(BitcoinMiningProbability.formatExpectedInterval(expected)).append('\n')
                    sb.append("24h block probability at current rate: ").append(BitcoinMiningProbability.formatProbabilityPercent(chance24h)).append('\n')
                } else {
                    sb.append("Block odds: waiting for a measured hashrate\n")
                }
                sb.append("These are statistical estimates, not guarantees.\n")
            }
            p.laneHashes.take(10).forEachIndexed { index, count ->
                sb.append("Lane ").append(index + 1).append(": ")
                    .append(String.format(Locale.US, "%.3e", count.toDouble())).append(" hashes\n")
            }
            if (p.laneHashes.size > 10) {
                sb.append("... ").append(p.laneHashes.size - 10).append(" additional lanes tracked\n")
            }
            sb.append("Battery: ").append(p.batteryPercent?.toString() ?: "N/A").append("%")
                .append(" · Temp: ").append(p.batteryTemperatureC?.let { String.format(Locale.US, "%.1f°C", it) } ?: "N/A")
                .append(" · Android thermal: ").append(p.thermalStatus).append('\n')
            if (p.pauseReason.isNotEmpty()) sb.append("Safety: ").append(p.pauseReason).append('\n')
            sb.append("Last local block candidate: ").append(p.lastBlockHash.ifBlank { "none" }).append('\n')
            sb.append("PAYOUT STATUS: ").append(p.payoutStatus).append('\n')
            if (p.payoutTxid.isNotBlank()) {
                sb.append("Coinbase txid: ").append(p.payoutTxid).append('\n')
                sb.append("Local candidate block: ").append(p.payoutBlockHash).append(" · height ").append(p.payoutBlockHeight).append('\n')
                if (p.payoutExplorerBlockHash.isNotBlank()) {
                    sb.append("Explorer-confirmed block: ").append(p.payoutExplorerBlockHash).append('\n')
                }
                sb.append("Payout destination: ").append(p.payoutAddressMasked).append('\n')
                sb.append("Coinbase amount: ").append(String.format(Locale.US, "%.8f BTC", p.payoutAmountSats / 100_000_000.0)).append('\n')
                sb.append("Explorer confirmations: ").append(p.payoutConfirmations).append('\n')
                sb.append("Explorer agreement: ").append(p.payoutSourceAgreement).append('\n')
                sb.append("Payout details: ").append(p.payoutDetail).append('\n')
                if (p.payoutLastCheckedAtMillis > 0L) {
                    sb.append("Payout last checked: ").append(java.text.SimpleDateFormat("HH:mm:ss", Locale.US)
                        .format(java.util.Date(p.payoutLastCheckedAtMillis))).append('\n')
                }
            }
            sb.append("Unsolicited block payload pushes sent: ").append(p.blockPayloadPushes).append('\n')
            sb.append("Requested block payloads served: ").append(p.blockRequestsServed).append('\n')
            sb.append("Peer reject messages: ").append(p.peerRejectMessages)
                .append(" · latest: ").append(p.lastPeerReject.ifBlank { "none" }).append('\n')
            sb.append("Peer header observed: ").append(if (p.peerHeaderObserved) "yes (zero confirmations)" else "no").append('\n')
            sb.append("IMPORTANT: header-only verification, not a full validating node. A socket write or getdata is not acceptance or payout.")
            updateTextIfChanged(tvStats, sb.toString())
            if (p.logVersion != lastP2pLogVersion) {
                updateTextIfChanged(tvLog, p.logText(16))
                lastP2pLogVersion = p.logVersion
            }
            return
        }
        pollExternalStatsIfNeeded()
        renderP2pLoading(false, "", 0.0, "")
        updateTextIfChanged(btn, if (s.running) "സ്റ്റോപ്പ്" else "സ്റ്റാർട്ട്")
        val sb = StringBuilder()
        if (s.blockCandidateDetected) sb.append("പ്രാദേശിക block candidate കണ്ടെത്തി — pool സ്ഥിരീകരിച്ചിട്ടില്ല\n")
        sb.append("PHONE MINING: ").append(Util.fmtRate(s.hashrate))
            .append(if (s.hwSha) "  [ARM SHA2 ✓]" else "").append('\n')
        sb.append("സ്ഥിതി     : ").append(s.status).append('\n')
        sb.append("ത്രെഡ്     : ").append(s.activeThreads).append('/').append(s.totalThreads).append('\n')
        sb.append("Worker tune: ").append(s.workerTuningStatus).append('\n')
        sb.append("ആകെ ഹാഷ്  : ").append(String.format(Locale.US, "%.3e", s.totalHashes.toDouble())).append('\n')
        sb.append("Pool shares: ✓").append(s.accepted.get()).append("  ✗").append(s.rejected.get())
            .append("  (പൂൾ diff ").append(if (s.poolDiff > 0.0) String.format(Locale.US, "%.4g", s.poolDiff) else "N/A").append(")\n")
        if (s.hashrate > 0.0 && s.poolDiff > 0.0) {
            val expectedSeconds = Util.expectedShareIntervalSeconds(s.poolDiff, s.hashrate)
            sb.append("ഏകദേശ share ഇടവേള: ").append(formatExpectedShareInterval(expectedSeconds)).append('\n')
            sb.append("ഇത് feedback share-ന്റെ ശരാശരി മാത്രം; block/payout ഉറപ്പല്ല.\n")
        }
        sb.append("Pool-ലേക്ക് അയച്ചത്: ").append(s.submittedShares.get()).append("\n")
        sb.append("അറിയാത്ത share response: ").append(s.unknownShares.get()).append("\n")
        sb.append("Pool-ലേക്ക് അയക്കാത്തത്: ").append(s.droppedShares.get()).append("\n")
        sb.append("Best local hash diff: ").append(if (s.totalHashes > 0 && s.bestDiff > 0.0) String.format(Locale.US, "%.4g", s.bestDiff) else "N/A").append('\n')
        sb.append("Network diff: ").append(if (s.netDiff > 0.0) String.format(Locale.US, "%.4e", s.netDiff) else "N/A").append('\n')
        sb.append("ബാറ്ററി താപനില: ").append(if (s.tempAvailable) String.format(Locale.US, "%.1f°C", s.tempC) else "N/A")
            .append("   ബാറ്ററി ").append(if (s.batteryAvailable) "${s.battery}%" else "N/A")
            .append(if (s.batteryAvailable && s.plugged) " ⚡" else "").append('\n')
        sb.append("Android thermal: ").append(s.androidThermalStatus).append('\n')
        if (s.pauseReason.isNotEmpty()) sb.append("താൽക്കാലികം: ").append(s.pauseReason).append('\n')
        sb.append("കുറിപ്പ്: accepted share എന്നത് block കണ്ടെത്തലോ payout-ഓ അല്ല.\n")
        updateTextIfChanged(tvStats, sb.toString())
        renderExternalStats()
        updateTextIfChanged(tvLog, s.logText())
    }
}
