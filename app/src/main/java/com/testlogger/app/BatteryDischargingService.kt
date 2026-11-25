package com.testlogger.app

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object BatteryPowerHelper {
    fun isIgnoringBatteryOptimizations(ctx: Context): Boolean {
        val pm = ctx.getSystemService(PowerManager::class.java) ?: return true
        return pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    fun openBatteryOptimizationSettings(ctx: Context) {
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${ctx.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { ctx.startActivity(intent) }.onFailure {
            runCatching { ctx.startActivity(fallback) }
        }
    }

    fun canScheduleExactAlarms(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return true
        return am.canScheduleExactAlarms()
    }

    fun openExactAlarmSettings(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:${ctx.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${ctx.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { ctx.startActivity(intent) }.onFailure {
                runCatching { ctx.startActivity(fallback) }
            }
        }
    }
}

object BatteryAlarmScheduler {
    private const val REQUEST_CODE = 4201
    const val EXTRA_RUN_ID = "battery_alarm_run_id"

    private fun pendingIntent(ctx: Context, runId: Long): PendingIntent {
        val intent = Intent(ctx.applicationContext, BatteryAlarmReceiver::class.java).apply {
            action = "com.testlogger.app.ACTION_BATTERY_ALARM_SAMPLE"
            putExtra(EXTRA_RUN_ID, runId)
        }
        return PendingIntent.getBroadcast(
            ctx.applicationContext,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun scheduleNext(ctx: Context, runId: Long, delayMs: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(1000L)
        val pi = pendingIntent(ctx, runId)
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        }
    }

    fun cancel(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(ctx.applicationContext, BatteryAlarmReceiver::class.java).apply {
            action = "com.testlogger.app.ACTION_BATTERY_ALARM_SAMPLE"
        }
        val pi = PendingIntent.getBroadcast(
            ctx.applicationContext,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pi != null) {
            am.cancel(pi)
            pi.cancel()
        }
    }
}

/** Serialized persistence and stop-condition evaluator shared across Alarms, BroadcastReceiver, and Service. */
object BatterySampleEngine {
    const val CH_MONITOR = "battery_discharging_monitor"
    const val CH_COMPLETE = "battery_discharging_alerts"
    const val NOTIF_ID_ONGOING = 102
    const val NOTIF_ID_DONE = 103

    private val mutex = Mutex()

    data class SampleOutcome(
        val run: BatteryRun?,
        val recorded: Boolean,
        val completed: Boolean,
        val sampleCount: Int,
        val currentBatt: Batt
    )

    suspend fun recordTimeSample(ctx: Context, runId: Long, batt: Batt = readBattery(ctx)): SampleOutcome =
        mutex.withLock {
            val app = ctx.applicationContext
            val dao = Db.get(app).dao()
            val run = dao.batteryRun(runId)
            if (run == null || run.status != "RUNNING") {
                return@withLock SampleOutcome(run, recorded = false, completed = true, sampleCount = 0, currentBatt = batt)
            }
            val now = System.currentTimeMillis()
            dao.insertBatterySample(
                BatterySample(
                    runId = run.id,
                    time = now,
                    batteryPct = batt.pct,
                    tempC = batt.tempC,
                    charging = batt.charging
                )
            )
            val count = dao.batterySamplesOnce(run.id).size
            if (batt.pct >= 0 && batt.pct <= run.targetPct) {
                val finished = run.copy(
                    endTime = now,
                    endCharging = batt.charging,
                    status = "TARGET_REACHED",
                    lastLoggedPct = batt.pct
                )
                dao.updateBatteryRun(finished)
                BatteryAlarmScheduler.cancel(app)
                postCompletionNotification(app, finished, batt.pct)
                SampleOutcome(finished, recorded = true, completed = true, sampleCount = count, currentBatt = batt)
            } else {
                val updated = run.copy(lastLoggedPct = if (batt.pct >= 0) batt.pct else run.lastLoggedPct)
                dao.updateBatteryRun(updated)
                SampleOutcome(updated, recorded = true, completed = false, sampleCount = count, currentBatt = batt)
            }
        }

    suspend fun handleBatteryBroadcast(ctx: Context, runId: Long, batt: Batt): SampleOutcome =
        mutex.withLock {
            val app = ctx.applicationContext
            val dao = Db.get(app).dao()
            val run = dao.batteryRun(runId)
            if (run == null || run.status != "RUNNING" || batt.pct < 0) {
                return@withLock SampleOutcome(run, recorded = false, completed = run?.status != "RUNNING", sampleCount = 0, currentBatt = batt)
            }

            val hitTarget = batt.pct <= run.targetPct
            val hitDropStep = run.samplingMode == BatterySamplingMode.PERCENT_DROP &&
                (run.lastLoggedPct - batt.pct) >= run.samplingValue.coerceAtLeast(1)

            if (!hitTarget && !hitDropStep) {
                val count = dao.batterySamplesOnce(run.id).size
                return@withLock SampleOutcome(run, recorded = false, completed = false, sampleCount = count, currentBatt = batt)
            }

            val now = System.currentTimeMillis()
            dao.insertBatterySample(
                BatterySample(
                    runId = run.id,
                    time = now,
                    batteryPct = batt.pct,
                    tempC = batt.tempC,
                    charging = batt.charging
                )
            )
            val count = dao.batterySamplesOnce(run.id).size

            if (hitTarget) {
                val finished = run.copy(
                    endTime = now,
                    endCharging = batt.charging,
                    status = "TARGET_REACHED",
                    lastLoggedPct = batt.pct
                )
                dao.updateBatteryRun(finished)
                BatteryAlarmScheduler.cancel(app)
                postCompletionNotification(app, finished, batt.pct)
                SampleOutcome(finished, recorded = true, completed = true, sampleCount = count, currentBatt = batt)
            } else {
                val updated = run.copy(lastLoggedPct = batt.pct)
                dao.updateBatteryRun(updated)
                SampleOutcome(updated, recorded = true, completed = false, sampleCount = count, currentBatt = batt)
            }
        }

    suspend fun stopManually(ctx: Context): BatteryRun? =
        mutex.withLock {
            val app = ctx.applicationContext
            val dao = Db.get(app).dao()
            val run = dao.activeBatteryRun() ?: return@withLock null
            val now = System.currentTimeMillis()
            val batt = readBattery(app)
            dao.insertBatterySample(
                BatterySample(
                    runId = run.id,
                    time = now,
                    batteryPct = batt.pct,
                    tempC = batt.tempC,
                    charging = batt.charging
                )
            )
            val stopped = run.copy(
                endTime = now,
                endCharging = batt.charging,
                status = "STOPPED",
                lastLoggedPct = if (batt.pct >= 0) batt.pct else run.lastLoggedPct
            )
            dao.updateBatteryRun(stopped)
            BatteryAlarmScheduler.cancel(app)
            stopped
        }

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CH_MONITOR, "Battery Discharging Test", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_COMPLETE, "Battery Test Completion", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun postCompletionNotification(ctx: Context, run: BatteryRun, finalPct: Int) {
        ensureChannels(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val openIntent = PendingIntent.getActivity(
            ctx,
            1030,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(ctx, CH_COMPLETE)
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentTitle("Battery discharging test completed")
            .setContentText("${run.name} reached $finalPct% (target ${run.targetPct}%)")
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_ID_DONE, n)
    }
}

/** Exact-alarm wakeup receiver for screen-off time-based sampling (>= 60 seconds). */
class BatteryAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val runId = intent.getLongExtra(BatteryAlarmScheduler.EXTRA_RUN_ID, -1L)
        if (runId < 0L) return

        val app = context.applicationContext
        val pm = app.getSystemService(PowerManager::class.java)
        val wakeLock = try {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TestLogger:BatteryAlarmSample")?.apply {
                setReferenceCounted(false)
                acquire(10_000L) // 10-second safety timeout
            }
        } catch (_: Exception) {
            null
        }

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val batt = readBattery(app)
                val outcome = BatterySampleEngine.recordTimeSample(app, runId, batt)
                val run = outcome.run
                if (run != null && !outcome.completed && run.status == "RUNNING") {
                    val intervalMs = run.intervalSeconds() * 1000L
                    BatteryAlarmScheduler.scheduleNext(app, run.id, intervalMs)
                    val refresh = Intent(app, BatteryDischargingService::class.java)
                        .setAction(BatteryDischargingService.ACTION_REFRESH_NOTIFICATION)
                    runCatching { app.startService(refresh) }
                } else {
                    BatteryAlarmScheduler.cancel(app)
                    val finish = Intent(app, BatteryDischargingService::class.java)
                        .setAction(BatteryDischargingService.ACTION_INTERNAL_DONE)
                    runCatching { app.startService(finish) }
                }
            } finally {
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {
                }
                pendingResult.finish()
            }
        }
    }
}

/** Dedicated Foreground Service for reliable screen-off Battery Discharging Tests. */
class BatteryDischargingService : Service() {
    companion object {
        const val ACTION_START = "com.testlogger.app.BATTERY_DISCHARGE_START"
        const val ACTION_STOP = "com.testlogger.app.BATTERY_DISCHARGE_STOP"
        const val ACTION_REFRESH_NOTIFICATION = "com.testlogger.app.BATTERY_DISCHARGE_REFRESH"
        const val ACTION_INTERNAL_DONE = "com.testlogger.app.BATTERY_DISCHARGE_DONE"
        const val EXTRA_RUN_ID = "runId"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var shortLoopJob: Job? = null
    private var shortIntervalWakeLock: PowerManager.WakeLock? = null
    private var activeRunId: Long = -1L
    private var receiverRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val runId = activeRunId
            if (runId < 0L) return
            val batt = parseBatteryIntent(intent)
            scope.launch {
                val outcome = BatterySampleEngine.handleBatteryBroadcast(applicationContext, runId, batt)
                if (outcome.completed) {
                    shutdownCleanly()
                } else if (outcome.run != null) {
                    updateOngoingNotification(outcome.run, batt.pct, outcome.sampleCount)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        BatterySampleEngine.ensureChannels(this)
        when (intent?.action) {
            ACTION_STOP -> {
                shortLoopJob?.cancel()
                BatteryAlarmScheduler.cancel(applicationContext)
                scope.launch {
                    BatterySampleEngine.stopManually(applicationContext)
                    shutdownCleanly()
                }
                return START_NOT_STICKY
            }

            ACTION_INTERNAL_DONE -> {
                shutdownCleanly()
                return START_NOT_STICKY
            }

            ACTION_REFRESH_NOTIFICATION -> {
                scope.launch {
                    val dao = Db.get(applicationContext).dao()
                    val run = dao.activeBatteryRun()
                    if (run == null) {
                        shutdownCleanly()
                    } else {
                        val count = dao.batterySamplesOnce(run.id).size
                        updateOngoingNotification(run, readBattery(applicationContext).pct, count)
                    }
                }
                return START_STICKY
            }

            ACTION_START, null -> {
                val requestedRunId = intent?.getLongExtra(EXTRA_RUN_ID, -1L) ?: -1L
                // Immediately enter foreground before async DB lookup
                ServiceCompat.startForeground(
                    this,
                    BatterySampleEngine.NOTIF_ID_ONGOING,
                    buildNotification(
                        title = "Battery Discharging Test",
                        subtitle = "Preparing screen-off battery logging…"
                    ),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
                scope.launch {
                    val dao = Db.get(applicationContext).dao()
                    val run = if (requestedRunId >= 0L) dao.batteryRun(requestedRunId) else dao.activeBatteryRun()
                    if (run == null || run.status != "RUNNING") {
                        shutdownCleanly()
                        return@launch
                    }
                    startMonitoringRun(run)
                }
                return START_STICKY
            }

            else -> return START_STICKY
        }
    }

    private suspend fun startMonitoringRun(run: BatteryRun) {
        activeRunId = run.id
        shortLoopJob?.cancel()
        releaseShortIntervalWakeLock()
        BatteryAlarmScheduler.cancel(applicationContext)

        val dao = Db.get(applicationContext).dao()
        val currentBatt = readBattery(applicationContext)
        val count = dao.batterySamplesOnce(run.id).size
        updateOngoingNotification(run, currentBatt.pct, count)

        registerBatteryReceiver()

        // Immediate stop-threshold check in case battery already reached target before service started
        if (currentBatt.pct >= 0 && currentBatt.pct <= run.targetPct) {
            BatterySampleEngine.handleBatteryBroadcast(applicationContext, run.id, currentBatt)
            shutdownCleanly()
            return
        }

        if (run.samplingMode == BatterySamplingMode.TIME) {
            val intervalSec = run.intervalSeconds()
            if (intervalSec >= 60L) {
                // Exact Doze-safe wakeup via AlarmManager (no continuous WakeLock)
                BatteryAlarmScheduler.scheduleNext(applicationContext, run.id, intervalSec * 1000L)
            } else {
                // Sub-minute sampling: hold PARTIAL_WAKE_LOCK with drift-compensated elapsedRealtime loop
                acquireShortIntervalWakeLock()
                startShortIntervalLoop(run.id, intervalSec * 1000L)
            }
        }
        // In PERCENT_DROP mode, the dynamically registered ACTION_BATTERY_CHANGED receiver handles logging.
    }

    private fun startShortIntervalLoop(runId: Long, intervalMs: Long) {
        shortLoopJob?.cancel()
        shortLoopJob = scope.launch {
            var nextTickAt = SystemClock.elapsedRealtime() + intervalMs
            while (isActive) {
                val sleepMs = (nextTickAt - SystemClock.elapsedRealtime()).coerceAtLeast(100L)
                delay(sleepMs)
                val outcome = BatterySampleEngine.recordTimeSample(applicationContext, runId)
                if (outcome.completed || outcome.run == null) {
                    shutdownCleanly()
                    break
                }
                updateOngoingNotification(outcome.run, outcome.currentBatt.pct, outcome.sampleCount)
                nextTickAt += intervalMs
                val nowElapsed = SystemClock.elapsedRealtime()
                if (nextTickAt <= nowElapsed) {
                    nextTickAt = nowElapsed + intervalMs
                }
            }
        }
    }

    private fun registerBatteryReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ContextCompat.registerReceiver(
            this,
            batteryReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true
    }

    private fun unregisterBatteryReceiver() {
        if (!receiverRegistered) return
        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: Exception) {
        }
        receiverRegistered = false
    }

    private fun acquireShortIntervalWakeLock() {
        try {
            val pm = getSystemService(PowerManager::class.java) ?: return
            if (shortIntervalWakeLock?.isHeld != true) {
                shortIntervalWakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "TestLogger:ShortIntervalBatterySampling"
                ).apply {
                    setReferenceCounted(false)
                    acquire(12 * 60 * 60 * 1000L)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseShortIntervalWakeLock() {
        try {
            if (shortIntervalWakeLock?.isHeld == true) shortIntervalWakeLock?.release()
        } catch (_: Exception) {
        }
        shortIntervalWakeLock = null
    }

    private fun buildNotification(title: String, subtitle: String): Notification {
        val openPending = PendingIntent.getActivity(
            this,
            1020,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPending = PendingIntent.getService(
            this,
            1021,
            Intent(this, BatteryDischargingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, BatterySampleEngine.CH_MONITOR)
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setStyle(NotificationCompat.BigTextStyle().bigText(subtitle))
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateOngoingNotification(run: BatteryRun, currentPct: Int, sampleCount: Int) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val pctStr = if (currentPct >= 0) "$currentPct%" else "–"
        val text = "Battery: $pctStr • Samples: $sampleCount • ${run.samplingSummary()} • Stop at ${run.targetPct}%"
        nm.notify(
            BatterySampleEngine.NOTIF_ID_ONGOING,
            buildNotification(title = run.name, subtitle = text)
        )
    }

    private fun shutdownCleanly() {
        shortLoopJob?.cancel()
        shortLoopJob = null
        activeRunId = -1L
        BatteryAlarmScheduler.cancel(applicationContext)
        unregisterBatteryReceiver()
        releaseShortIntervalWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        shortLoopJob?.cancel()
        unregisterBatteryReceiver()
        releaseShortIntervalWakeLock()
        scope.cancel()
        super.onDestroy()
    }
}
