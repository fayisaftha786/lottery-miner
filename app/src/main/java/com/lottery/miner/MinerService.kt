package com.lottery.miner

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.util.concurrent.atomic.AtomicBoolean

class MinerService : Service() {

    companion object {
        const val ACTION_START = "com.lottery.miner.START"
        const val ACTION_STOP = "com.lottery.miner.STOP"
        const val ACTION_START_P2P = "com.lottery.miner.START_P2P"
        const val ACTION_START_CORE = "com.lottery.miner.START_CORE"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_THREADS = "threads"
        const val EXTRA_ONLY_CHARGING = "onlyCharging"
        const val EXTRA_MAX_TEMP = "maxTemp"
        const val EXTRA_MAX_BATT = "maxBatt"
        private const val CHANNEL = "mining"
        private const val NOTIF_ID = 1
    }

    private var engine: MinerEngine? = null
    private var p2pEngine: BitcoinP2pSoloEngine? = null
    private var coreEngine: BitcoinCoreSoloMiningEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private val shutdownInProgress = AtomicBoolean(false)
    private val stopSelfAfterShutdown = AtomicBoolean(false)

    private val ticker = object : Runnable {
        override fun run() {
            if ((engine != null || p2pEngine != null || coreEngine != null) && !MinerState.running) {
                stopMining(stopServiceWhenDone = true)
                return
            }
            updateWakeLock()
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification())
            handler.postDelayed(this, 5000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startMining(intent)
            ACTION_START_P2P -> startP2pMining(intent)
            ACTION_START_CORE -> startCoreMining(intent)
            ACTION_STOP -> stopMining(stopServiceWhenDone = true)
        }
        return START_NOT_STICKY
    }

    private fun startMining(i: Intent) {
        if (shutdownInProgress.get()) return
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL, "Mining", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )
        if (engine != null || p2pEngine != null || coreEngine != null) return
        shutdownInProgress.set(false)
        CoreSoloState.modeSelected = false

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lotteryminer:cpu").also { it.acquire() }

        val cfg = MinerConfig(
            address = i.getStringExtra(EXTRA_ADDRESS) ?: "",
            host = i.getStringExtra(EXTRA_HOST) ?: MinerDefaults.POOL_HOST,
            port = i.getIntExtra(EXTRA_PORT, MinerDefaults.POOL_PORT),
            threads = i.getIntExtra(EXTRA_THREADS, 1),
            onlyCharging = i.getBooleanExtra(EXTRA_ONLY_CHARGING, true),
            maxTemp = i.getDoubleExtra(EXTRA_MAX_TEMP, 40.0),
            maxBattery = i.getIntExtra(EXTRA_MAX_BATT, 100)
        )
        val e = MinerEngine(applicationContext, cfg)
        engine = e
        e.start()
        handler.postDelayed(ticker, 5000)
    }

    private fun startP2pMining(i: Intent) {
        if (shutdownInProgress.get()) return
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL, "Direct Bitcoin P2P mining", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )
        if (engine != null || p2pEngine != null || coreEngine != null) return
        CoreSoloState.modeSelected = false

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lotteryminer:p2p-cpu").also { it.acquire() }
        val e = BitcoinP2pSoloEngine(
            context = applicationContext,
            payoutAddress = i.getStringExtra(EXTRA_ADDRESS) ?: "",
            configuredWorkers = i.getIntExtra(EXTRA_THREADS, 8),
            maxTemperatureC = i.getDoubleExtra(EXTRA_MAX_TEMP, 40.0),
            maximumBatteryPercent = i.getIntExtra(EXTRA_MAX_BATT, 100)
        )
        p2pEngine = e
        e.start()
        handler.postDelayed(ticker, 5_000)
    }

    private fun startCoreMining(i: Intent) {
        if (shutdownInProgress.get()) return
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, "Bitcoin Core solo mining", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )
        if (engine != null || p2pEngine != null || coreEngine != null) return

        MinerState.running = true
        MinerState.status = "Bitcoin Core RPC preflight starting"
        CoreSoloState.reset()
        try {
            val saved = BitcoinCoreRpcConfigStore(applicationContext).load()
                ?: throw IllegalStateException("Bitcoin Core RPC settings are not configured")
            val rpc = BitcoinCoreRpcClient(saved.endpoint, cookie = saved.authMaterial)
            val requestedWorkers = i.getIntExtra(EXTRA_THREADS, 1).coerceIn(1, 8)
            val maxTemp = i.getDoubleExtra(EXTRA_MAX_TEMP, 40.0).coerceIn(30.0, 65.0)
            val maxBattery = i.getIntExtra(EXTRA_MAX_BATT, 100).coerceIn(50, 100)
            val safety = CoreMiningSafetyMonitor(applicationContext, requestedWorkers, maxTemp, maxBattery)
            val selection = safety.selectWorkers()
            CoreSoloState.reset()
            if (selection.workers <= 0) {
                CoreSoloState.update(BitcoinCoreSoloMiningEngine.Snapshot(
                    BitcoinCoreSoloMiningEngine.State.PAUSED,
                    selection.reason
                ))
                MinerState.running = false
                MinerState.pauseReason = selection.reason
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }

            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lotteryminer:core-cpu").also { it.acquire() }
            MinerState.running = true
            MinerState.status = "Bitcoin Core solo mining starting"
            MinerState.totalThreads = selection.workers
            MinerState.pauseReason = ""
            MinerState.hwSha = Native.initCore() > 0

            val mining = BitcoinCoreSoloMiningEngine(
                rpc = rpc,
                payoutAddress = i.getStringExtra(EXTRA_ADDRESS) ?: "",
                workerCount = selection.workers,
                safetyCheck = { safety.pauseReason(selection.workers) },
                onUpdate = { snapshot ->
                    CoreSoloState.update(snapshot)
                    if (snapshot.transactionId.isNotBlank() &&
                        snapshot.candidateHash.isNotBlank() &&
                        snapshot.amountSats > 0L &&
                        snapshot.payoutScriptHex.isNotBlank() &&
                        PayoutWatchStore.all(applicationContext).none {
                            it.blockHash.equals(snapshot.candidateHash, ignoreCase = true)
                        }
                    ) {
                        val payoutAddress = i.getStringExtra(EXTRA_ADDRESS).orEmpty()
                        val record = MinedPayoutRecord(
                            blockHash = snapshot.candidateHash,
                            transactionId = snapshot.transactionId,
                            blockHeight = snapshot.height ?: 0L,
                            amountSats = snapshot.amountSats,
                            payoutScriptHex = snapshot.payoutScriptHex,
                            payoutAddressMasked = if (payoutAddress.length >= 12) {
                                payoutAddress.take(5) + "…" + payoutAddress.takeLast(5)
                            } else {
                                "provided (masked)"
                            },
                            foundAtMillis = System.currentTimeMillis(),
                            status = MinedPayoutRecord.STATUS_LOCAL_CANDIDATE,
                            confirmations = 0,
                            sourceAgreement = "Bitcoin Core submission/active-chain check pending",
                            detail = "Exact coinbase transaction and payout script were built from the Bitcoin Core template. Explorer verification is still required."
                        )
                        val saved = PayoutWatchStore.saveCandidate(applicationContext, record)
                        P2pSoloState.applyPayoutRecord(
                            if (saved) record else record.copy(
                                detail = "Core candidate was constructed, but durable payout-watch storage failed. No payout is claimed."
                            )
                        )
                    }
                    MinerState.running = snapshot.state !in setOf(
                        BitcoinCoreSoloMiningEngine.State.STOPPED,
                        BitcoinCoreSoloMiningEngine.State.PAUSED,
                        BitcoinCoreSoloMiningEngine.State.PAUSED_THERMAL,
                        BitcoinCoreSoloMiningEngine.State.ERROR
                    )
                    MinerState.status = snapshot.message
                    MinerState.hashrate = snapshot.hashesPerSecond
                    MinerState.totalHashes = snapshot.hashes
                    MinerState.activeThreads = snapshot.activeWorkers
                    MinerState.totalThreads = selection.workers
                    MinerState.pauseReason = if (snapshot.state == BitcoinCoreSoloMiningEngine.State.PAUSED ||
                        snapshot.state == BitcoinCoreSoloMiningEngine.State.PAUSED_THERMAL ||
                        snapshot.state == BitcoinCoreSoloMiningEngine.State.ERROR) snapshot.message else ""
                    MinerState.blockCandidateDetected = snapshot.activeChainAccepted
                    // The service ticker observes the engine's terminal running=false state
                    // and performs the ordinary asynchronous shutdown path.
                }
            )
            coreEngine = mining
            shutdownInProgress.set(false)
            if (!mining.start()) throw IllegalStateException("Bitcoin Core mining controller did not start")
            handler.postDelayed(ticker, 5_000)
        } catch (failure: Exception) {
            MinerState.running = false
            MinerState.activeThreads = 0
            MinerState.hashrate = 0.0
            MinerState.pauseReason = failure.message ?: "Bitcoin Core preflight failed"
            CoreSoloState.modeSelected = true
            CoreSoloState.update(BitcoinCoreSoloMiningEngine.Snapshot(
                BitcoinCoreSoloMiningEngine.State.ERROR,
                failure.message ?: failure.javaClass.simpleName
            ))
            MinerState.running = false
            MinerState.status = CoreSoloState.snapshot.message
            MinerState.pauseReason = CoreSoloState.snapshot.message
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun updateWakeLock() {
        val p2pNeedsCpu = p2pEngine != null && MinerState.running && P2pSoloState.pauseReason.isBlank()
        val coreNeedsCpu = coreEngine != null && MinerState.running &&
            CoreSoloState.snapshot.state == BitcoinCoreSoloMiningEngine.State.MINING
        if (MinerState.activeThreads > 0 || p2pNeedsCpu || coreNeedsCpu) {
            if (wakeLock?.isHeld != true) {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lotteryminer:cpu").also { it.acquire() }
            }
        } else {
            try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) { }
            wakeLock = null
        }
    }

    /**
     * Engine.stop() may wait for a scanner/native batch and peer sockets to close.
     * Never perform that join on Android's service/main thread: the Activity shares
     * the process main looper and would otherwise freeze for up to the join timeout.
     */
    private fun stopMining(stopServiceWhenDone: Boolean = false) {
        if (stopServiceWhenDone) stopSelfAfterShutdown.set(true)
        handler.removeCallbacks(ticker)

        var oldEngine: MinerEngine? = null
        var oldP2pEngine: BitcoinP2pSoloEngine? = null
        var oldCoreEngine: BitcoinCoreSoloMiningEngine? = null
        var oldWakeLock: PowerManager.WakeLock? = null
        synchronized(this) {
            if (!shutdownInProgress.compareAndSet(false, true)) return
            oldEngine = engine
            oldP2pEngine = p2pEngine
            oldCoreEngine = coreEngine
            oldWakeLock = wakeLock
            engine = null
            p2pEngine = null
            coreEngine = null
            wakeLock = null
        }

        if (oldEngine == null && oldP2pEngine == null && oldCoreEngine == null && oldWakeLock == null) {
            shutdownInProgress.set(false)
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            finishStopIfRequested()
            return
        }

        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIF_ID, buildStoppingNotification())

        Thread({
            try {
                try { oldEngine?.stop() } catch (_: Exception) { }
                try { oldP2pEngine?.stop() } catch (_: Exception) { }
                try { oldCoreEngine?.stop() } catch (_: Exception) { }
            } finally {
                try {
                    if (oldWakeLock?.isHeld == true) oldWakeLock?.release()
                } catch (_: Exception) {
                    // WakeLock may already have been released by a concurrent teardown.
                }
                handler.post {
                    shutdownInProgress.set(false)
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    finishStopIfRequested()
                }
            }
        }, "lottery-miner-shutdown").apply {
            isDaemon = false
            priority = Thread.NORM_PRIORITY
            start()
        }
    }

    private fun finishStopIfRequested() {
        if (stopSelfAfterShutdown.compareAndSet(true, false)) stopSelf()
    }

    private fun buildStoppingNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("Lottery Miner")
            .setContentText("Stopping mining safely and releasing CPU…")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MinerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = if (coreEngine != null) {
            CoreSoloState.snapshot.message
        } else if (P2pSoloState.modeSelected) {
            P2pSoloState.pauseReason.ifBlank { Util.fmtRate(P2pSoloState.hashrate) + " · " + P2pSoloState.peerCount + " P2P peers" }
        } else if (MinerState.pauseReason.isNotEmpty()) {
            MinerState.pauseReason
        } else {
            Util.fmtRate(MinerState.hashrate) + "  ✓" + MinerState.accepted.get()
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("Lottery Miner")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    override fun onDestroy() {
        stopMining(stopServiceWhenDone = false)
        super.onDestroy()
    }
}
