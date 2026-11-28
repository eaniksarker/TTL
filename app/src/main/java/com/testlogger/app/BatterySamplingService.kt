package com.testlogger.app

import android.Manifest
import android.annotation.SuppressLint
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
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class BatteryDiagnosticState(
    val serviceRunning: Boolean = false,
    val statusLabel: String = "Idle",
    val activeRunId: Long? = null,
    val samplesCollected: Int = 0,
    val lastSampleTimeMs: Long? = null,
    val lastSamplePct: Int? = null,
    val nextScheduledTimeMs: Long? = null,
    val usingFallbackAlarm: Boolean = false,
    val wakeLockHeld: Boolean = false,
    val warningMessage: String? = null,
    val errorMessage: String? = null,
    val eventLogs: List<String> = emptyList()
)

object BatteryDiagnostics {
    private const val PREFS = "battery_diagnostic_log"
    private const val KEY_LOGS = "events"
    private const val MAX_EVENTS = 60

    private val _state = MutableStateFlow(BatteryDiagnosticState())
    val state: StateFlow<BatteryDiagnosticState> = _state.asStateFlow()

    @Volatile private var hydrated = false

    fun formatHms(timeMs: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timeMs))

    fun hydrate(ctx: Context) {
        if (hydrated) return
        hydrated = true
        val raw = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LOGS, null) ?: return
        val restored = raw.split("\n").filter { it.isNotBlank() }.takeLast(MAX_EVENTS)
        if (restored.isNotEmpty()) {
            _state.update { current ->
                if (current.eventLogs.isEmpty()) current.copy(eventLogs = restored) else current
            }
        }
    }

    fun logEvent(ctx: Context?, message: String) {
        val entry = "[${formatHms()}] $message"
        Log.i("BatteryDiagnostics", entry)
        var snapshot: List<String> = emptyList()
        _state.update { current ->
            val updated = (current.eventLogs + entry).takeLast(MAX_EVENTS)
            snapshot = updated
            current.copy(eventLogs = updated)
        }
        ctx?.applicationContext?.let { app ->
            runCatching {
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_LOGS, snapshot.joinToString("\n"))
                    .apply()
            }
        }
    }

    fun clearLogs(ctx: Context) {
        _state.update { it.copy(eventLogs = emptyList()) }
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_LOGS)
            .apply()
    }

    fun update(transform: (BatteryDiagnosticState) -> BatteryDiagnosticState) {
        _state.update(transform)
    }

    fun reportError(message: String, ctx: Context? = null) {
        Log.e("BatteryDiagnostics", message)
        logEvent(ctx, "ERROR: $message")
        _state.update {
            it.copy(
                statusLabel = if (it.serviceRunning) "Running (Error)" else "Error",
                errorMessage = message
            )
        }
    }

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }

    fun markStopped(label: String = "Idle") {
        _state.update {
            it.copy(
                serviceRunning = false,
                statusLabel = label,
                activeRunId = null,
                nextScheduledTimeMs = null,
                usingFallbackAlarm = false,
                wakeLockHeld = false,
                warningMessage = null
            )
        }
    }
}

/** Lightweight persistent session state stored in SharedPreferences alongside Room for instant receiver/watchdog recovery. */
object BatterySessionStore {
    private const val PREFS = "battery_sampling_session"
    private const val KEY_RUN_ID = "active_run_id"
    private const val KEY_MODE = "sampling_mode"
    private const val KEY_VALUE = "sampling_value"
    private const val KEY_UNIT = "sampling_unit"
    private const val KEY_INTERVAL_MS = "interval_ms"
    private const val KEY_TARGET = "target_pct"
    private const val KEY_LAST_PCT = "last_logged_pct"
    private const val KEY_TEST_TYPE = "test_type"
    private const val KEY_START_WALL_MS = "start_wall_ms"
    private const val KEY_START_ELAPSED_MS = "start_elapsed_ms"
    private const val KEY_START_ELAPSED_RUN_ID = "start_elapsed_run_id"

    data class SessionSnapshot(
        val runId: Long,
        val samplingMode: String,
        val intervalMs: Long,
        val testType: String,
        val startWallMs: Long
    )

    fun save(ctx: Context, run: BatteryRun) {
        val intervalMs = if (run.samplingMode == BatterySamplingMode.TIME) {
            run.intervalSeconds() * 1000L
        } else {
            60_000L
        }
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_RUN_ID, run.id)
            .putString(KEY_MODE, run.samplingMode)
            .putInt(KEY_VALUE, run.samplingValue)
            .putString(KEY_UNIT, run.samplingUnit)
            .putLong(KEY_INTERVAL_MS, intervalMs)
            .putInt(KEY_TARGET, run.targetPct)
            .putInt(KEY_LAST_PCT, run.lastLoggedPct)
            .putString(KEY_TEST_TYPE, run.testType)
            .putLong(KEY_START_WALL_MS, run.startTime)
            .apply()
    }

    fun saveStartElapsed(ctx: Context, runId: Long, elapsedMs: Long) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_START_ELAPSED_RUN_ID, runId)
            .putLong(KEY_START_ELAPSED_MS, elapsedMs)
            .apply()
    }

    /**
     * Resolves the monotonic SystemClock.elapsedRealtime() anchor for a run.
     * Preserves the exact initial anchor across service revivals, and cleanly reconstructs it
     * from wall-clock run.startTime if the device rebooted in between.
     */
    fun resolveStartElapsed(ctx: Context, run: BatteryRun): Long {
        val sp = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val savedRunId = sp.getLong(KEY_START_ELAPSED_RUN_ID, -1L)
        val savedElapsed = sp.getLong(KEY_START_ELAPSED_MS, -1L)
        val nowElapsed = SystemClock.elapsedRealtime()
        if (savedRunId == run.id && savedElapsed in 1L..nowElapsed) {
            return savedElapsed
        }
        val wallAgeMs = (System.currentTimeMillis() - run.startTime).coerceAtLeast(0L)
        val reconstructed = nowElapsed - wallAgeMs
        saveStartElapsed(ctx, run.id, reconstructed)
        return reconstructed
    }

    fun snapshot(ctx: Context): SessionSnapshot? {
        val sp = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = sp.getLong(KEY_RUN_ID, -1L)
        if (id < 0L) return null
        val mode = sp.getString(KEY_MODE, BatterySamplingMode.TIME) ?: BatterySamplingMode.TIME
        val intervalMs = sp.getLong(KEY_INTERVAL_MS, 60_000L).coerceAtLeast(1_000L)
        val testType = sp.getString(KEY_TEST_TYPE, BatteryTestType.DISCHARGING) ?: BatteryTestType.DISCHARGING
        val startWallMs = sp.getLong(KEY_START_WALL_MS, System.currentTimeMillis())
        return SessionSnapshot(id, mode, intervalMs, testType, startWallMs)
    }

    fun activeRunId(ctx: Context): Long {
        return ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_RUN_ID, -1L)
    }

    fun clear(ctx: Context) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .clear()
            .apply()
    }
}

object BatteryPowerHelper {
    fun isIgnoringBatteryOptimizations(ctx: Context): Boolean {
        val pm = ctx.getSystemService(PowerManager::class.java) ?: return true
        return pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    fun openBatteryOptimizationSettings(ctx: Context) {
        val directRequest = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${ctx.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val listSettings = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${ctx.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { ctx.startActivity(directRequest) }.onFailure {
            runCatching { ctx.startActivity(listSettings) }.onFailure {
                runCatching { ctx.startActivity(appDetails) }
            }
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

    fun areNotificationsAllowed(ctx: Context): Boolean {
        val enabled = NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        if (!enabled) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun openNotificationSettings(ctx: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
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

/**
 * Schedules Doze-exempt wall-clock AlarmManager.setAlarmClock() alarms for both
 * battery sampling and the 60-second service watchdog.
 */
object BatteryAlarmScheduler {
    private const val TAG = "BatteryAlarmScheduler"
    private const val REQUEST_CODE_SHOW_APP = 4200
    private const val REQUEST_CODE_SAMPLE = 4201
    private const val REQUEST_CODE_WATCHDOG = 4202

    const val ACTION_BATTERY_ALARM_SAMPLE = "com.testlogger.app.ACTION_BATTERY_ALARM_SAMPLE"
    const val ACTION_BATTERY_WATCHDOG = "com.testlogger.app.ACTION_BATTERY_WATCHDOG"
    const val EXTRA_RUN_ID = "battery_alarm_run_id"
    const val WATCHDOG_INTERVAL_MS = 60_000L

    data class ScheduleResult(
        val scheduled: Boolean,
        val triggerWallMs: Long?,
        val usedAlarmClock: Boolean,
        val warning: String? = null
    )

    private fun showAppPendingIntent(ctx: Context): PendingIntent {
        val app = ctx.applicationContext
        val showIntent = Intent(app, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return PendingIntent.getActivity(
            app,
            REQUEST_CODE_SHOW_APP,
            showIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun samplePendingIntent(ctx: Context, runId: Long): PendingIntent {
        val app = ctx.applicationContext
        val intent = Intent(app, BatteryAlarmReceiver::class.java).apply {
            action = ACTION_BATTERY_ALARM_SAMPLE
            putExtra(EXTRA_RUN_ID, runId)
        }
        return PendingIntent.getBroadcast(
            app,
            REQUEST_CODE_SAMPLE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun watchdogPendingIntent(ctx: Context, runId: Long): PendingIntent {
        val app = ctx.applicationContext
        val intent = Intent(app, BatteryAlarmReceiver::class.java).apply {
            action = ACTION_BATTERY_WATCHDOG
            putExtra(EXTRA_RUN_ID, runId)
        }
        return PendingIntent.getBroadcast(
            app,
            REQUEST_CODE_WATCHDOG,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * Computes the next exact fixed-grid wall-clock trigger timestamp anchored to [startWallMs].
     * Prevents cumulative cadence drift (e.g. :12 -> :18) even if a wakeup fires late.
     */
    fun nextFixedGridWallMs(
        startWallMs: Long,
        intervalMs: Long,
        nowWallMs: Long = System.currentTimeMillis()
    ): Long {
        val safeInterval = intervalMs.coerceAtLeast(1_000L)
        if (nowWallMs < startWallMs) return startWallMs + safeInterval
        val elapsed = nowWallMs - startWallMs
        val nextIndex = (elapsed / safeInterval) + 1L
        return startWallMs + nextIndex * safeInterval
    }

    fun scheduleSampleAlarm(ctx: Context, runId: Long, delayMs: Long, logToDiagnostics: Boolean = true): ScheduleResult {
        val safeDelay = delayMs.coerceAtLeast(1_000L)
        return scheduleSampleAlarmAt(ctx, runId, System.currentTimeMillis() + safeDelay, logToDiagnostics)
    }

    fun scheduleSampleAlarmAt(ctx: Context, runId: Long, triggerAtWallMs: Long, logToDiagnostics: Boolean = true): ScheduleResult {
        val app = ctx.applicationContext
        val am = app.getSystemService(AlarmManager::class.java)
        val safeTriggerWallMs = triggerAtWallMs.coerceAtLeast(System.currentTimeMillis() + 1_000L)

        if (am == null) {
            val msg = "AlarmManager unavailable — falling back to held PARTIAL_WAKE_LOCK timer."
            Log.e(TAG, msg)
            if (logToDiagnostics) BatteryDiagnostics.logEvent(app, msg)
            return ScheduleResult(scheduled = false, triggerWallMs = safeTriggerWallMs, usedAlarmClock = false, warning = msg)
        }

        val opPi = samplePendingIntent(app, runId)
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                val clockInfo = AlarmManager.AlarmClockInfo(safeTriggerWallMs, showAppPendingIntent(app))
                am.setAlarmClock(clockInfo, opPi)
                if (logToDiagnostics) {
                    BatteryDiagnostics.logEvent(app, "Next alarm set for ${BatteryDiagnostics.formatHms(safeTriggerWallMs)} (AlarmClock)")
                }
                ScheduleResult(scheduled = true, triggerWallMs = safeTriggerWallMs, usedAlarmClock = true)
            } else {
                val warn = "Exact Alarms denied — using held PARTIAL_WAKE_LOCK timer in Foreground Service. Allow Exact Alarms for Deep-Doze AlarmClock wakeups."
                Log.w(TAG, warn)
                if (logToDiagnostics) {
                    BatteryDiagnostics.logEvent(app, "Exact Alarms denied — WakeLock fallback active (next ~${BatteryDiagnostics.formatHms(safeTriggerWallMs)})")
                }
                ScheduleResult(scheduled = false, triggerWallMs = safeTriggerWallMs, usedAlarmClock = false, warning = warn)
            }
        } catch (se: SecurityException) {
            val warn = "Exact Alarm permission revoked — holding PARTIAL_WAKE_LOCK timer in Foreground Service."
            Log.w(TAG, warn, se)
            if (logToDiagnostics) BatteryDiagnostics.logEvent(app, warn)
            ScheduleResult(scheduled = false, triggerWallMs = safeTriggerWallMs, usedAlarmClock = false, warning = warn)
        } catch (e: Exception) {
            val msg = "setAlarmClock error: ${e.message ?: e.javaClass.simpleName}"
            Log.e(TAG, msg, e)
            if (logToDiagnostics) BatteryDiagnostics.logEvent(app, msg)
            ScheduleResult(scheduled = false, triggerWallMs = safeTriggerWallMs, usedAlarmClock = false, warning = msg)
        }
    }

    fun scheduleWatchdogAlarm(ctx: Context, runId: Long, delayMs: Long = WATCHDOG_INTERVAL_MS): Boolean {
        val app = ctx.applicationContext
        val am = app.getSystemService(AlarmManager::class.java) ?: return false
        val triggerAtWallMs = System.currentTimeMillis() + delayMs.coerceAtLeast(15_000L)
        val opPi = watchdogPendingIntent(app, runId)
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                val clockInfo = AlarmManager.AlarmClockInfo(triggerAtWallMs, showAppPendingIntent(app))
                am.setAlarmClock(clockInfo, opPi)
                true
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtWallMs, opPi)
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, "Watchdog alarm scheduling failed: ${e.message}", e)
            false
        }
    }

    fun cancelAll(ctx: Context) {
        val app = ctx.applicationContext
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        listOf(
            REQUEST_CODE_SAMPLE to ACTION_BATTERY_ALARM_SAMPLE,
            REQUEST_CODE_WATCHDOG to ACTION_BATTERY_WATCHDOG
        ).forEach { (code, action) ->
            val intent = Intent(app, BatteryAlarmReceiver::class.java).setAction(action)
            val pi = PendingIntent.getBroadcast(
                app,
                code,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pi != null) {
                am.cancel(pi)
                pi.cancel()
            }
        }
    }
}

/**
 * Fault-tolerant background confirmation beeper using Android's built-in ToneGenerator.
 * Plays a short 150ms beep on STREAM_NOTIFICATION (respecting volume and Silent/Vibrate/DND)
 * and awaits completion before releasing native audio resources so WakeLocks stay held until done.
 */
object BatterySampleBeeper {
    private const val TAG = "BatterySampleBeeper"
    private const val BEEP_DURATION_MS = 150
    private const val RELEASE_DELAY_MS = 250L

    suspend fun playSampleBeep(ctx: Context) {
        val app = ctx.applicationContext
        if (!Prefs.batteryBeepOn(app)) return
        var tg: ToneGenerator? = null
        try {
            val am = app.getSystemService(AudioManager::class.java)
            val ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
            if (ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                Log.d(TAG, "Skipping sample beep: ringerMode=$ringerMode (Silent/Vibrate)")
                return
            }
            val streamVol = am?.getStreamVolume(AudioManager.STREAM_NOTIFICATION) ?: 1
            if (streamVol <= 0) {
                Log.d(TAG, "Skipping sample beep: notification volume is 0")
                return
            }
            tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, ToneGenerator.MAX_VOLUME)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, BEEP_DURATION_MS)
            delay(RELEASE_DELAY_MS)
        } catch (e: Exception) {
            Log.w(TAG, "Sample beep skipped due to audio error: ${e.message}", e)
        } finally {
            try {
                tg?.release()
            } catch (e: Exception) {
                Log.w(TAG, "Error releasing ToneGenerator", e)
            }
        }
    }
}

/**
 * Mutex-serialized persistence, live notification updater, and stop-condition evaluator
 * shared directly by BatterySamplingService and BatteryAlarmReceiver.
 */
object BatterySampleEngine {
    private const val TAG = "BatterySampleEngine"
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
        val lastSampleTimeMs: Long?,
        val currentBatt: Batt
    )

    private fun formatTimeHms(timeMs: Long?): String {
        if (timeMs == null) return "--:--:--"
        return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timeMs))
    }

    suspend fun createRunAndRecordBaseline(
        ctx: Context,
        name: String,
        samplingMode: String,
        samplingValue: Int,
        samplingUnit: String,
        targetPct: Int,
        testType: String = BatteryTestType.DISCHARGING
    ): BatteryRun? {
        var createdBaseline = false
        val app = ctx.applicationContext
        val normalizedType = if (testType == BatteryTestType.CHARGING) BatteryTestType.CHARGING else BatteryTestType.DISCHARGING
        val isCharging = normalizedType == BatteryTestType.CHARGING

        val result = mutex.withLock {
            val dao = Db.get(app).dao()

            val existing = dao.activeBatteryRun()
            if (existing != null) {
                Log.i(TAG, "Resuming already-active BatteryRun id=${existing.id}")
                BatterySessionStore.save(app, existing)
                return@withLock existing
            }

            val batt = readBattery(app)
            if (batt.pct < 0) {
                BatteryDiagnostics.reportError("Unable to read current battery level from device.", app)
                return@withLock null
            }

            val safeTarget = if (isCharging) targetPct.coerceIn(1, 100) else targetPct.coerceIn(0, 99)
            if (isCharging && batt.pct >= safeTarget) {
                BatteryDiagnostics.reportError("Current battery (${batt.pct}%) is already at or above stop target ($safeTarget%).", app)
                return@withLock null
            }
            if (!isCharging && batt.pct <= safeTarget) {
                BatteryDiagnostics.reportError("Current battery (${batt.pct}%) is already at or below stop target ($safeTarget%).", app)
                return@withLock null
            }

            val safeValue = when (samplingMode) {
                BatterySamplingMode.PERCENT_DROP -> samplingValue.coerceIn(1, 50)
                else -> samplingValue.coerceAtLeast(1)
            }
            val safeUnit = when (samplingMode) {
                BatterySamplingMode.PERCENT_DROP -> BatteryTimeUnit.PERCENT
                else -> samplingUnit
            }
            val approxMinutes = when {
                samplingMode == BatterySamplingMode.PERCENT_DROP -> 0
                safeUnit == BatteryTimeUnit.HOURS -> safeValue * 60
                safeUnit == BatteryTimeUnit.SECONDS -> (safeValue / 60).coerceAtLeast(1)
                else -> safeValue
            }

            val now = System.currentTimeMillis()
            val startElapsed = SystemClock.elapsedRealtime()
            val defaultName = if (isCharging) "Battery charging test" else "Idle battery discharging"
            val insertedRun = BatteryRun(
                name = name.ifBlank { defaultName },
                startTime = now,
                startPct = batt.pct,
                targetPct = safeTarget,
                intervalMinutes = approxMinutes,
                startCharging = batt.charging,
                samplingMode = samplingMode,
                samplingValue = safeValue,
                samplingUnit = safeUnit,
                lastLoggedPct = batt.pct,
                testType = normalizedType
            )
            val id = dao.insertBatteryRun(insertedRun)
            val run = insertedRun.copy(id = id)

            dao.insertBatterySample(
                BatterySample(
                    runId = id,
                    time = now,
                    batteryPct = batt.pct,
                    tempC = batt.tempC,
                    charging = batt.charging
                )
            )
            BatterySessionStore.save(app, run)
            BatterySessionStore.saveStartElapsed(app, id, startElapsed)
            updateOngoingNotification(app, run, batt.pct, sampleCount = 1, lastSampleTimeMs = now)
            BatteryDiagnostics.update {
                it.copy(
                    serviceRunning = true,
                    statusLabel = "Running (Foreground)",
                    activeRunId = id,
                    samplesCollected = 1,
                    lastSampleTimeMs = now,
                    lastSamplePct = batt.pct,
                    errorMessage = null
                )
            }
            val modeLabel = if (isCharging) "Charging" else "Discharging"
            BatteryDiagnostics.logEvent(app, "$modeLabel test started: ${run.name} (${run.samplingSummary()}, target ${run.targetPct}%)")
            BatteryDiagnostics.logEvent(app, "Sample #1 saved (${batt.pct}%, ${batt.tempC?.let { String.format(Locale.US, "%.1f°C", it) } ?: "--"})")
            createdBaseline = true
            run
        }
        if (createdBaseline) {
            BatterySampleBeeper.playSampleBeep(app)
        }
        return result
    }

    suspend fun recordTimeSample(
        ctx: Context,
        runId: Long,
        batt: Batt = readBattery(ctx),
        source: String = "ALARM"
    ): SampleOutcome {
        val app = ctx.applicationContext
        val outcome = mutex.withLock {
            val dao = Db.get(app).dao()
            val run = dao.batteryRun(runId)
            if (run == null || run.status != "RUNNING") {
                BatterySessionStore.clear(app)
                BatteryAlarmScheduler.cancelAll(app)
                return@withLock SampleOutcome(run, recorded = false, completed = true, sampleCount = 0, lastSampleTimeMs = null, currentBatt = batt)
            }

            val existing = dao.batterySamplesOnce(run.id)
            val lastSample = existing.lastOrNull()
            val now = System.currentTimeMillis()
            val intervalMs = run.intervalSeconds() * 1000L
            val dedupWindowMs = (intervalMs * 0.45).toLong().coerceIn(400L, 15_000L)

            // Deduplicate if both setAlarmClock() and the wake-locked executor tick near the same timestamp
            if (source != "BASELINE" && lastSample != null && (now - lastSample.time) < dedupWindowMs) {
                Log.d(TAG, "Deduplicated $source sample for run=${run.id} (delta=${now - lastSample.time}ms)")
                updateOngoingNotification(app, run, lastSample.batteryPct, existing.size, lastSample.time)
                return@withLock SampleOutcome(
                    run = run,
                    recorded = false,
                    completed = false,
                    sampleCount = existing.size,
                    lastSampleTimeMs = lastSample.time,
                    currentBatt = batt
                )
            }

            val effectivePct = if (batt.pct >= 0) batt.pct else run.lastLoggedPct
            dao.insertBatterySample(
                BatterySample(
                    runId = run.id,
                    time = now,
                    batteryPct = effectivePct,
                    tempC = batt.tempC,
                    charging = batt.charging
                )
            )
            val newCount = existing.size + 1
            val tempText = batt.tempC?.let { String.format(Locale.US, "%.1f°C", it) } ?: "--"
            BatteryDiagnostics.logEvent(app, "Sample #$newCount saved ($effectivePct%, $tempText via $source)")

            val hitTarget = if (run.isChargingTest()) {
                effectivePct in 0..100 && effectivePct >= run.targetPct
            } else {
                effectivePct >= 0 && effectivePct <= run.targetPct
            }
            if (hitTarget) {
                val finished = run.copy(
                    endTime = now,
                    endCharging = batt.charging,
                    status = "TARGET_REACHED",
                    lastLoggedPct = effectivePct
                )
                dao.updateBatteryRun(finished)
                BatterySessionStore.clear(app)
                BatteryAlarmScheduler.cancelAll(app)
                cancelOngoingNotification(app)
                postCompletionNotification(app, finished, effectivePct, newCount)
                val cmp = if (run.isChargingTest()) ">=" else "<="
                BatteryDiagnostics.logEvent(app, "Target reached ($effectivePct% $cmp ${run.targetPct}%) — test completed")
                BatteryDiagnostics.update {
                    it.copy(
                        serviceRunning = false,
                        statusLabel = "Target reached ($effectivePct%)",
                        activeRunId = null,
                        samplesCollected = newCount,
                        lastSampleTimeMs = now,
                        lastSamplePct = effectivePct,
                        nextScheduledTimeMs = null,
                        usingFallbackAlarm = false,
                        wakeLockHeld = false,
                        warningMessage = null,
                        errorMessage = null
                    )
                }
                SampleOutcome(finished, recorded = true, completed = true, sampleCount = newCount, lastSampleTimeMs = now, currentBatt = batt)
            } else {
                val updated = run.copy(lastLoggedPct = effectivePct)
                dao.updateBatteryRun(updated)
                BatterySessionStore.save(app, updated)
                updateOngoingNotification(app, updated, effectivePct, newCount, now)
                BatteryDiagnostics.update {
                    it.copy(
                        activeRunId = updated.id,
                        samplesCollected = newCount,
                        lastSampleTimeMs = now,
                        lastSamplePct = effectivePct,
                        errorMessage = null
                    )
                }
                SampleOutcome(updated, recorded = true, completed = false, sampleCount = newCount, lastSampleTimeMs = now, currentBatt = batt)
            }
        }
        if (outcome.recorded) {
            BatterySampleBeeper.playSampleBeep(app)
        }
        return outcome
    }

    suspend fun handleBatteryBroadcast(
        ctx: Context,
        runId: Long,
        batt: Batt,
        source: String = "BROADCAST"
    ): SampleOutcome {
        val app = ctx.applicationContext
        val outcome = mutex.withLock {
            val dao = Db.get(app).dao()
            val run = dao.batteryRun(runId)
            if (run == null || run.status != "RUNNING") {
                BatterySessionStore.clear(app)
                BatteryAlarmScheduler.cancelAll(app)
                return@withLock SampleOutcome(run, recorded = false, completed = true, sampleCount = 0, lastSampleTimeMs = null, currentBatt = batt)
            }
            val existing = dao.batterySamplesOnce(run.id)
            val lastSample = existing.lastOrNull()
            if (batt.pct < 0) {
                Log.w(TAG, "Ignoring invalid battery reading (-1%) from $source for run=${run.id}")
                return@withLock SampleOutcome(run, recorded = false, completed = false, sampleCount = existing.size, lastSampleTimeMs = lastSample?.time, currentBatt = batt)
            }

            val hitTarget = if (run.isChargingTest()) {
                batt.pct >= run.targetPct
            } else {
                batt.pct <= run.targetPct
            }
            val deltaSinceLast = if (run.isChargingTest()) {
                batt.pct - run.lastLoggedPct
            } else {
                run.lastLoggedPct - batt.pct
            }
            val hitChangeStep = run.samplingMode == BatterySamplingMode.PERCENT_DROP &&
                deltaSinceLast >= run.samplingValue.coerceAtLeast(1)

            if (!hitTarget && !hitChangeStep) {
                return@withLock SampleOutcome(run, recorded = false, completed = false, sampleCount = existing.size, lastSampleTimeMs = lastSample?.time, currentBatt = batt)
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
            val newCount = existing.size + 1
            val tempText = batt.tempC?.let { String.format(Locale.US, "%.1f°C", it) } ?: "--"
            BatteryDiagnostics.logEvent(app, "Sample #$newCount saved (${batt.pct}%, $tempText via $source)")

            if (hitTarget) {
                val finished = run.copy(
                    endTime = now,
                    endCharging = batt.charging,
                    status = "TARGET_REACHED",
                    lastLoggedPct = batt.pct
                )
                dao.updateBatteryRun(finished)
                BatterySessionStore.clear(app)
                BatteryAlarmScheduler.cancelAll(app)
                cancelOngoingNotification(app)
                postCompletionNotification(app, finished, batt.pct, newCount)
                val cmp = if (run.isChargingTest()) ">=" else "<="
                BatteryDiagnostics.logEvent(app, "Target reached (${batt.pct}% $cmp ${run.targetPct}%) — test completed")
                BatteryDiagnostics.update {
                    it.copy(
                        serviceRunning = false,
                        statusLabel = "Target reached (${batt.pct}%)",
                        activeRunId = null,
                        samplesCollected = newCount,
                        lastSampleTimeMs = now,
                        lastSamplePct = batt.pct,
                        nextScheduledTimeMs = null,
                        usingFallbackAlarm = false,
                        wakeLockHeld = false,
                        warningMessage = null,
                        errorMessage = null
                    )
                }
                SampleOutcome(finished, recorded = true, completed = true, sampleCount = newCount, lastSampleTimeMs = now, currentBatt = batt)
            } else {
                val updated = run.copy(lastLoggedPct = batt.pct)
                dao.updateBatteryRun(updated)
                BatterySessionStore.save(app, updated)
                updateOngoingNotification(app, updated, batt.pct, newCount, now)
                BatteryDiagnostics.update {
                    it.copy(
                        activeRunId = updated.id,
                        samplesCollected = newCount,
                        lastSampleTimeMs = now,
                        lastSamplePct = batt.pct,
                        errorMessage = null
                    )
                }
                SampleOutcome(updated, recorded = true, completed = false, sampleCount = newCount, lastSampleTimeMs = now, currentBatt = batt)
            }
        }
        if (outcome.recorded) {
            BatterySampleBeeper.playSampleBeep(app)
        }
        return outcome
    }

    suspend fun stopManually(ctx: Context): BatteryRun? = mutex.withLock {
        val app = ctx.applicationContext
        val dao = Db.get(app).dao()
        val run = dao.activeBatteryRun() ?: run {
            BatterySessionStore.clear(app)
            BatteryAlarmScheduler.cancelAll(app)
            cancelOngoingNotification(app)
            BatteryDiagnostics.markStopped("Stopped")
            return@withLock null
        }
        val now = System.currentTimeMillis()
        val batt = readBattery(app)
        val effectivePct = if (batt.pct >= 0) batt.pct else run.lastLoggedPct
        dao.insertBatterySample(
            BatterySample(
                runId = run.id,
                time = now,
                batteryPct = effectivePct,
                tempC = batt.tempC,
                charging = batt.charging
            )
        )
        val total = dao.batterySamplesOnce(run.id).size
        val stopped = run.copy(
            endTime = now,
            endCharging = batt.charging,
            status = "STOPPED",
            lastLoggedPct = effectivePct
        )
        dao.updateBatteryRun(stopped)
        BatterySessionStore.clear(app)
        BatteryAlarmScheduler.cancelAll(app)
        cancelOngoingNotification(app)
        BatteryDiagnostics.logEvent(app, "Test stopped manually at $effectivePct% ($total total samples)")
        BatteryDiagnostics.update {
            it.copy(
                serviceRunning = false,
                statusLabel = "Stopped",
                activeRunId = null,
                samplesCollected = total,
                lastSampleTimeMs = now,
                lastSamplePct = effectivePct,
                nextScheduledTimeMs = null,
                usingFallbackAlarm = false,
                wakeLockHeld = false,
                warningMessage = null
            )
        }
        stopped
    }

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CH_MONITOR, "Battery Test Monitor", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Live sample counter while a Battery Charging or Discharging Test is running."
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_COMPLETE, "Battery Test Completion", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Alerts when a Battery Test reaches its target battery percentage."
            }
        )
    }

    fun buildOngoingNotification(ctx: Context, title: String, contentLine: String): Notification {
        val app = ctx.applicationContext
        val openPending = PendingIntent.getActivity(
            app,
            1020,
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPending = PendingIntent.getService(
            app,
            1021,
            Intent(app, BatterySamplingService::class.java).setAction(BatterySamplingService.ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(app, CH_MONITOR)
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentTitle(title)
            .setContentText(contentLine)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentLine))
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    fun updateOngoingNotification(
        ctx: Context,
        run: BatteryRun,
        lastPct: Int,
        sampleCount: Int,
        lastSampleTimeMs: Long?
    ) {
        val app = ctx.applicationContext
        ensureChannels(app)
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        val pctStr = if (lastPct >= 0) "$lastPct%" else "--%"
        val lastStr = formatTimeHms(lastSampleTimeMs)
        val line = "Test: ${run.name} | Samples: $sampleCount | Last: $pctStr at $lastStr"
        val title = if (run.isChargingTest()) "TTL Battery Charging Test" else "TTL Battery Discharging Test"
        try {
            nm.notify(
                NOTIF_ID_ONGOING,
                buildOngoingNotification(app, title = title, contentLine = line)
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update ongoing notification", e)
        }
    }

    private fun cancelOngoingNotification(ctx: Context) {
        try {
            ctx.applicationContext.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID_ONGOING)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to cancel ongoing notification", e)
        }
    }

    private fun postCompletionNotification(ctx: Context, run: BatteryRun, finalPct: Int, sampleCount: Int) {
        val app = ctx.applicationContext
        ensureChannels(app)
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        val openIntent = PendingIntent.getActivity(
            app,
            1030,
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val doneTitle = if (run.isChargingTest()) "Battery charging test completed" else "Battery discharging test completed"
        val n = NotificationCompat.Builder(app, CH_COMPLETE)
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentTitle(doneTitle)
            .setContentText("Test: ${run.name} | Samples: $sampleCount | Reached $finalPct% (target ${run.targetPct}%)")
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(NOTIF_ID_DONE, n)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to post completion notification", e)
        }
    }
}

/**
 * Manifest-registered BroadcastReceiver woken by Doze-exempt AlarmManager.setAlarmClock().
 * Handles both sample alarms and 60-second service watchdog checks.
 * Always schedules the next setAlarmClock() FIRST so the chain can never break.
 */
class BatteryAlarmReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "BatteryAlarmReceiver"
        private const val ALARM_WAKELOCK_MS = 15_000L
        private const val DROP_CHECK_INTERVAL_MS = 60_000L
    }

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        BatteryDiagnostics.hydrate(app)
        val pendingResult = goAsync()

        val pm = app.getSystemService(PowerManager::class.java)
        val wakeLock = try {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TTL:BatteryAlarmClock")?.apply {
                setReferenceCounted(false)
                acquire(ALARM_WAKELOCK_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire 15s alarm WakeLock: ${e.message}", e)
            null
        }

        val action = intent.action
        val runIdExtra = intent.getLongExtra(BatteryAlarmScheduler.EXTRA_RUN_ID, -1L)

        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (action == BatteryAlarmScheduler.ACTION_BATTERY_WATCHDOG) {
                    handleWatchdog(app, runIdExtra)
                } else {
                    handleSampleAlarm(app, runIdExtra)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Unhandled error in BatteryAlarmReceiver ($action)", e)
                BatteryDiagnostics.reportError("Alarm receiver error: ${e.message ?: e.javaClass.simpleName}", app)
            } finally {
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (e: Exception) {
                    Log.w(TAG, "Error releasing 15s alarm WakeLock", e)
                }
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleSampleAlarm(app: Context, runIdExtra: Long) {
        BatteryDiagnostics.logEvent(app, "Alarm fired at ${BatteryDiagnostics.formatHms()}")

        val session = BatterySessionStore.snapshot(app)
        val dao = Db.get(app).dao()
        val runId = if (runIdExtra >= 0L) runIdExtra else session?.runId ?: dao.activeBatteryRun()?.id ?: -1L
        if (runId < 0L) {
            BatteryAlarmScheduler.cancelAll(app)
            return
        }

        val run = dao.batteryRun(runId)
        if (run == null || run.status != "RUNNING") {
            BatterySessionStore.clear(app)
            BatteryAlarmScheduler.cancelAll(app)
            app.stopService(Intent(app, BatterySamplingService::class.java))
            return
        }

        // STEP 1: Schedule the NEXT fixed-grid setAlarmClock() FIRST so the sampling chain can never break or drift
        val nextRes = if (run.samplingMode == BatterySamplingMode.TIME) {
            val intervalMs = run.intervalSeconds() * 1000L
            // Add a small 500ms cushion so an alarm arriving a few ms early still advances to the next fixed-grid slot
            val nextGridWall = BatteryAlarmScheduler.nextFixedGridWallMs(
                startWallMs = run.startTime,
                intervalMs = intervalMs,
                nowWallMs = System.currentTimeMillis() + 500L
            )
            BatteryAlarmScheduler.scheduleSampleAlarmAt(
                ctx = app,
                runId = run.id,
                triggerAtWallMs = nextGridWall,
                logToDiagnostics = true
            )
        } else {
            BatteryAlarmScheduler.scheduleSampleAlarm(
                ctx = app,
                runId = run.id,
                delayMs = DROP_CHECK_INTERVAL_MS,
                logToDiagnostics = false
            )
        }
        BatteryDiagnostics.update {
            it.copy(
                nextScheduledTimeMs = if (run.samplingMode == BatterySamplingMode.TIME) nextRes.triggerWallMs else null,
                usingFallbackAlarm = !nextRes.usedAlarmClock,
                warningMessage = nextRes.warning
            )
        }

        // STEP 2: Read battery synchronously & write directly to Room (+ beep + update notification + threshold check)
        val batt = readBattery(app)
        val outcome = if (run.samplingMode == BatterySamplingMode.TIME) {
            BatterySampleEngine.recordTimeSample(app, run.id, batt, source = "AlarmClock")
        } else {
            BatterySampleEngine.handleBatteryBroadcast(app, run.id, batt, source = "AlarmClockChangeCheck")
        }

        // STEP 3: If target was reached or run ended, cancel the pre-scheduled alarm and stop the service
        if (outcome.completed || outcome.run == null || outcome.run.status != "RUNNING") {
            BatteryAlarmScheduler.cancelAll(app)
            app.stopService(Intent(app, BatterySamplingService::class.java))
        }
    }

    private suspend fun handleWatchdog(app: Context, runIdExtra: Long) {
        val dao = Db.get(app).dao()
        val run = (if (runIdExtra >= 0L) dao.batteryRun(runIdExtra) else null) ?: dao.activeBatteryRun()
        if (run == null || run.status != "RUNNING") {
            BatterySessionStore.clear(app)
            BatteryAlarmScheduler.cancelAll(app)
            return
        }

        // Reschedule next 60s watchdog alarm FIRST
        BatteryAlarmScheduler.scheduleWatchdogAlarm(app, run.id, BatteryAlarmScheduler.WATCHDOG_INTERVAL_MS)

        val isSubMinute = run.samplingMode == BatterySamplingMode.TIME && run.intervalSeconds() < 60L
        val needsWakeLock = isSubMinute || Prefs.batteryStrictWakeLock(app) || !BatteryPowerHelper.canScheduleExactAlarms(app)

        // If the OS killed BatterySamplingService or dropped the continuous WakeLock, revive immediately
        if (!BatterySamplingService.isServiceAlive || (needsWakeLock && !BatterySamplingService.isWakeLockHeld)) {
            val reviveIntent = Intent(app, BatterySamplingService::class.java)
                .setAction(BatterySamplingService.ACTION_START)
                .putExtra(BatterySamplingService.EXTRA_RUN_ID, run.id)
            try {
                ContextCompat.startForegroundService(app, reviveIntent)
                BatteryDiagnostics.logEvent(app, "Watchdog revived service & WakeLock for run #${run.id}")
            } catch (e: Exception) {
                Log.e(TAG, "Watchdog could not revive Foreground Service", e)
                BatteryDiagnostics.reportError("Watchdog revive blocked: ${e.message ?: e.javaClass.simpleName}", app)
            }
        }

        // Safety catch-up: if TIME mode sample is overdue by > 15s (e.g., after an OS hiccup), record immediately
        if (run.samplingMode == BatterySamplingMode.TIME) {
            val intervalMs = run.intervalSeconds() * 1000L
            val lastSampleTime = dao.batterySamplesOnce(run.id).lastOrNull()?.time ?: run.startTime
            if (System.currentTimeMillis() - lastSampleTime >= intervalMs + 15_000L) {
                val batt = readBattery(app)
                val outcome = BatterySampleEngine.recordTimeSample(app, run.id, batt, source = "WatchdogCatchup")
                if (outcome.completed) {
                    BatteryAlarmScheduler.cancelAll(app)
                    app.stopService(Intent(app, BatterySamplingService::class.java))
                } else if (!isSubMinute) {
                    // Only reschedule sample AlarmClock for >= 60s tests, strictly snapped back to the fixed grid.
                    // Never schedule a short sub-minute sample alarm here (the revived fixed-grid thread owns sub-minute ticks).
                    val nextGridWall = BatteryAlarmScheduler.nextFixedGridWallMs(
                        startWallMs = run.startTime,
                        intervalMs = intervalMs,
                        nowWallMs = System.currentTimeMillis() + 500L
                    )
                    val res = BatteryAlarmScheduler.scheduleSampleAlarmAt(app, run.id, nextGridWall)
                    BatteryDiagnostics.update {
                        it.copy(
                            nextScheduledTimeMs = res.triggerWallMs,
                            usingFallbackAlarm = !res.usedAlarmClock
                        )
                    }
                }
            }
        }
    }
}

/** Resumes any interrupted RUNNING battery discharging test after device reboot. */
class BatteryBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val activeRun = Db.get(app).dao().activeBatteryRun()
                if (activeRun != null) {
                    BatteryDiagnostics.logEvent(app, "Boot completed — resuming active test (${activeRun.name})")
                    val resumeIntent = Intent(app, BatterySamplingService::class.java)
                        .setAction(BatterySamplingService.ACTION_START)
                        .putExtra(BatterySamplingService.EXTRA_RUN_ID, activeRun.id)
                    runCatching { ContextCompat.startForegroundService(app, resumeIntent) }
                }
            } catch (e: Exception) {
                Log.e("BatteryBootReceiver", "Failed to resume test after boot", e)
            } finally {
                pendingResult.finish()
            }
        }
    }
}

/**
 * Dedicated START_STICKY Foreground Service (specialUse) for zero-miss Battery Discharging Tests
 * across On-Screen, Background, Idle (Deep Doze), and Locked-Screen states.
 */
class BatterySamplingService : Service() {
    companion object {
        private const val TAG = "BatterySamplingService"
        @Volatile var isServiceAlive: Boolean = false
        @Volatile var isWakeLockHeld: Boolean = false

        const val ACTION_START = "com.testlogger.app.BATTERY_SAMPLING_START"
        const val ACTION_STOP = "com.testlogger.app.BATTERY_SAMPLING_STOP"
        const val ACTION_UPDATE_SETTINGS = "com.testlogger.app.BATTERY_SAMPLING_UPDATE_SETTINGS"

        const val EXTRA_RUN_ID = "run_id"
        const val EXTRA_NAME = "test_name"
        const val EXTRA_SAMPLING_MODE = "sampling_mode"
        const val EXTRA_SAMPLING_VALUE = "sampling_value"
        const val EXTRA_SAMPLING_UNIT = "sampling_unit"
        const val EXTRA_TARGET_PCT = "target_pct"
        const val EXTRA_TEST_TYPE = "test_type"

        private const val DROP_ALARM_CHECK_MS = 60_000L
        private const val SLEEP_SLICE_MS = 500L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loopRunning = AtomicBoolean(false)
    @Volatile private var samplingThread: Thread? = null
    private var serviceWakeLock: PowerManager.WakeLock? = null
    @Volatile private var activeRunId: Long = -1L
    private var receiverRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val runId = activeRunId
            if (runId < 0L) return
            val batt = parseBatteryIntent(intent, applicationContext)
            scope.launch {
                try {
                    val outcome = BatterySampleEngine.handleBatteryBroadcast(
                        applicationContext,
                        runId,
                        batt,
                        source = "Broadcast"
                    )
                    if (outcome.completed) {
                        shutdownCleanly()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error processing ACTION_BATTERY_CHANGED", e)
                    BatteryDiagnostics.reportError("Battery broadcast error: ${e.message}", applicationContext)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        BatteryDiagnostics.hydrate(applicationContext)
        BatterySampleEngine.ensureChannels(this)

        when (intent?.action) {
            ACTION_STOP -> {
                enterForeground("TTL Battery Test", "Stopping battery test…")
                stopFixedGridLoop()
                BatteryAlarmScheduler.cancelAll(applicationContext)
                scope.launch {
                    try {
                        BatterySampleEngine.stopManually(applicationContext)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error stopping battery test", e)
                        BatteryDiagnostics.reportError("Stop error: ${e.message}", applicationContext)
                    } finally {
                        shutdownCleanly()
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_UPDATE_SETTINGS -> {
                scope.launch {
                    val run = Db.get(applicationContext).dao().activeBatteryRun()
                    if (run != null && run.status == "RUNNING") {
                        applyWakeLockPolicy(run)
                    }
                }
                return START_STICKY
            }

            ACTION_START, null -> {
                val startTestType = intent?.getStringExtra(EXTRA_TEST_TYPE)
                    ?: BatterySessionStore.snapshot(applicationContext)?.testType
                    ?: BatteryTestType.DISCHARGING
                val isCharging = startTestType == BatteryTestType.CHARGING
                val notifTitle = if (isCharging) "TTL Battery Charging Test" else "TTL Battery Discharging Test"
                val initialName = intent?.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotBlank() }
                    ?: if (isCharging) "Battery charging test" else "Battery discharging test"
                val startedForeground = enterForeground(
                    notifTitle,
                    "Test: $initialName | Initializing background sampling…"
                )
                if (!startedForeground) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                isServiceAlive = true

                val requestedRunId = intent?.getLongExtra(EXTRA_RUN_ID, -1L) ?: -1L
                val hasStartParams = intent?.action == ACTION_START && requestedRunId < 0L && intent.hasExtra(EXTRA_TARGET_PCT)
                val startName = intent?.getStringExtra(EXTRA_NAME) ?: initialName
                val startMode = intent?.getStringExtra(EXTRA_SAMPLING_MODE) ?: BatterySamplingMode.TIME
                val startValue = intent?.getIntExtra(EXTRA_SAMPLING_VALUE, 10) ?: 10
                val startUnit = intent?.getStringExtra(EXTRA_SAMPLING_UNIT) ?: BatteryTimeUnit.MINUTES
                val startTarget = intent?.getIntExtra(EXTRA_TARGET_PCT, if (isCharging) 100 else 20)
                    ?: if (isCharging) 100 else 20

                scope.launch {
                    try {
                        val dao = Db.get(applicationContext).dao()
                        val run = when {
                            hasStartParams -> BatterySampleEngine.createRunAndRecordBaseline(
                                ctx = applicationContext,
                                name = startName,
                                samplingMode = startMode,
                                samplingValue = startValue,
                                samplingUnit = startUnit,
                                targetPct = startTarget,
                                testType = startTestType
                            )
                            requestedRunId >= 0L -> dao.batteryRun(requestedRunId)
                            else -> {
                                val storedId = BatterySessionStore.activeRunId(applicationContext)
                                (if (storedId >= 0L) dao.batteryRun(storedId) else null) ?: dao.activeBatteryRun()
                            }
                        }

                        if (run == null || run.status != "RUNNING") {
                            Log.i(TAG, "No active BatteryRun found; stopping BatterySamplingService")
                            shutdownCleanly()
                            return@launch
                        }
                        startMonitoringRun(run)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to initialize BatterySamplingService", e)
                        BatteryDiagnostics.reportError("Service startup failed: ${e.message ?: e.javaClass.simpleName}", applicationContext)
                        shutdownCleanly()
                    }
                }
                return START_STICKY
            }

            else -> return START_STICKY
        }
    }

    private fun enterForeground(title: String, contentLine: String): Boolean {
        return try {
            val notification = BatterySampleEngine.buildOngoingNotification(this, title, contentLine)
            ServiceCompat.startForeground(
                this,
                BatterySampleEngine.NOTIF_ID_ONGOING,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "ServiceCompat.startForeground failed", e)
            BatteryDiagnostics.reportError("Foreground service blocked: ${e.message ?: e.javaClass.simpleName}", applicationContext)
            false
        }
    }

    private suspend fun startMonitoringRun(run: BatteryRun) {
        activeRunId = run.id
        isServiceAlive = true
        stopFixedGridLoop()
        BatteryAlarmScheduler.cancelAll(applicationContext)
        BatterySessionStore.save(applicationContext, run)

        val dao = Db.get(applicationContext).dao()
        val currentBatt = readBattery(applicationContext)
        var existing = dao.batterySamplesOnce(run.id)

        if (existing.isEmpty()) {
            val baseOutcome = BatterySampleEngine.recordTimeSample(applicationContext, run.id, currentBatt, source = "BASELINE")
            if (baseOutcome.completed) {
                shutdownCleanly()
                return
            }
            existing = dao.batterySamplesOnce(run.id)
        }

        val lastSample = existing.lastOrNull()
        BatterySampleEngine.updateOngoingNotification(
            applicationContext,
            run,
            lastSample?.batteryPct ?: run.lastLoggedPct,
            existing.size,
            lastSample?.time
        )

        BatteryDiagnostics.update {
            it.copy(
                serviceRunning = true,
                statusLabel = "Running (Foreground)",
                activeRunId = run.id,
                samplesCollected = existing.size,
                lastSampleTimeMs = lastSample?.time,
                lastSamplePct = lastSample?.batteryPct ?: run.lastLoggedPct,
                errorMessage = null
            )
        }

        registerBatteryReceiver()

        val alreadyAtTarget = if (run.isChargingTest()) {
            currentBatt.pct in 0..100 && currentBatt.pct >= run.targetPct
        } else {
            currentBatt.pct >= 0 && currentBatt.pct <= run.targetPct
        }
        if (alreadyAtTarget) {
            BatterySampleEngine.handleBatteryBroadcast(applicationContext, run.id, currentBatt, source = "InitCheck")
            shutdownCleanly()
            return
        }

        // Always start the 60-second AlarmClock Watchdog to verify/revive BatterySamplingService & WakeLock
        BatteryAlarmScheduler.scheduleWatchdogAlarm(applicationContext, run.id, BatteryAlarmScheduler.WATCHDOG_INTERVAL_MS)

        val strictWakeLock = Prefs.batteryStrictWakeLock(applicationContext)
        val canExact = BatteryPowerHelper.canScheduleExactAlarms(applicationContext)

        if (run.samplingMode == BatterySamplingMode.TIME) {
            val intervalSec = run.intervalSeconds()
            val intervalMs = intervalSec * 1000L
            val nextGridWall = BatteryAlarmScheduler.nextFixedGridWallMs(
                startWallMs = run.startTime,
                intervalMs = intervalMs,
                nowWallMs = System.currentTimeMillis()
            )

            if (intervalSec < 60L) {
                // Sub-minute intervals (1–59s): continuous PARTIAL_WAKE_LOCK + dedicated elapsedRealtime fixed-grid thread
                acquireContinuousWakeLock()
                BatteryDiagnostics.logEvent(applicationContext, "Sub-minute fixed-grid sampler active (every ${intervalSec}s with continuous WakeLock)")
                BatteryDiagnostics.update {
                    it.copy(
                        nextScheduledTimeMs = nextGridWall,
                        usingFallbackAlarm = false,
                        wakeLockHeld = isWakeLockHeld,
                        warningMessage = null
                    )
                }
                startFixedGridTimeLoop(run, intervalMs, rescheduleAlarmClock = false)
            } else {
                // >= 60s intervals: Doze-exempt AlarmManager.setAlarmClock() strictly anchored to fixed grid
                val alarmRes = BatteryAlarmScheduler.scheduleSampleAlarmAt(applicationContext, run.id, nextGridWall)
                val shouldHoldWakeLock = strictWakeLock || !alarmRes.usedAlarmClock

                if (shouldHoldWakeLock) {
                    acquireContinuousWakeLock()
                    // Run fixed-grid wake-locked thread aligned with AlarmClock (deduplicated in mutex)
                    startFixedGridTimeLoop(run, intervalMs, rescheduleAlarmClock = alarmRes.usedAlarmClock)
                } else {
                    releaseWakeLock()
                }

                BatteryDiagnostics.update {
                    it.copy(
                        nextScheduledTimeMs = alarmRes.triggerWallMs ?: nextGridWall,
                        usingFallbackAlarm = !alarmRes.usedAlarmClock,
                        wakeLockHeld = isWakeLockHeld,
                        warningMessage = alarmRes.warning
                    )
                }
            }
        } else {
            // % Drop / % Gain mode: dynamic ACTION_BATTERY_CHANGED receiver + periodic 60s AlarmClock check
            val alarmRes = BatteryAlarmScheduler.scheduleSampleAlarm(
                ctx = applicationContext,
                runId = run.id,
                delayMs = DROP_ALARM_CHECK_MS,
                logToDiagnostics = false
            )
            val modeVerb = if (run.isChargingTest()) "% Gain" else "% Drop"
            BatteryDiagnostics.logEvent(
                applicationContext,
                if (alarmRes.usedAlarmClock) "$modeVerb mode active: dynamic receiver + 60s AlarmClock check"
                else "$modeVerb mode active: dynamic receiver + WakeLock 30s safety check"
            )
            val shouldHoldWakeLock = strictWakeLock || !canExact
            if (shouldHoldWakeLock) {
                acquireContinuousWakeLock()
                startFixedGridChangeLoop(run)
            } else {
                releaseWakeLock()
            }
            BatteryDiagnostics.update {
                it.copy(
                    nextScheduledTimeMs = null,
                    usingFallbackAlarm = !alarmRes.usedAlarmClock,
                    wakeLockHeld = isWakeLockHeld,
                    warningMessage = if (!alarmRes.usedAlarmClock) alarmRes.warning else null
                )
            }
        }
    }

    private fun applyWakeLockPolicy(run: BatteryRun) {
        val strict = Prefs.batteryStrictWakeLock(applicationContext)
        val canExact = BatteryPowerHelper.canScheduleExactAlarms(applicationContext)
        val subMinute = run.samplingMode == BatterySamplingMode.TIME && run.intervalSeconds() < 60L
        val shouldHold = strict || subMinute || !canExact

        if (shouldHold) {
            acquireContinuousWakeLock()
            if (!loopRunning.get()) {
                if (run.samplingMode == BatterySamplingMode.TIME) {
                    val intervalMs = run.intervalSeconds() * 1000L
                    startFixedGridTimeLoop(run, intervalMs, rescheduleAlarmClock = canExact && !subMinute)
                } else {
                    startFixedGridChangeLoop(run)
                }
            }
            BatteryDiagnostics.logEvent(applicationContext, "Strict WakeLock enabled (continuous CPU wake lock active)")
        } else {
            stopFixedGridLoop()
            releaseWakeLock()
            BatteryDiagnostics.logEvent(applicationContext, "Strict WakeLock disabled (relying on fixed-grid AlarmClock wakeups)")
        }
        BatteryDiagnostics.update { it.copy(wakeLockHeld = isWakeLockHeld) }
    }

    /**
     * Dedicated monotonic fixed-grid sampler thread anchored to SystemClock.elapsedRealtime().
     * Computes every tick as `startElapsedMs + (sampleIndex * intervalMs)` so latency never
     * accumulates into cadence drift, and waits in short <= 500ms slices while holding a
     * continuous PARTIAL_WAKE_LOCK so deep CPU sleep cannot freeze sampling.
     */
    private fun startFixedGridTimeLoop(
        run: BatteryRun,
        intervalMs: Long,
        rescheduleAlarmClock: Boolean
    ) {
        stopFixedGridLoop()
        val safeInterval = intervalMs.coerceAtLeast(1_000L)
        val startElapsedMs = BatterySessionStore.resolveStartElapsed(applicationContext, run)
        loopRunning.set(true)

        val worker = Thread({
            try {
                val initNowElapsed = SystemClock.elapsedRealtime()
                var sampleIndex = (((initNowElapsed - startElapsedMs).coerceAtLeast(0L)) / safeInterval) + 1L

                while (loopRunning.get() && activeRunId == run.id) {
                    val nextSampleElapsed = startElapsedMs + (sampleIndex * safeInterval)
                    val nextSampleWall = run.startTime + (sampleIndex * safeInterval)

                    BatteryDiagnostics.update {
                        if (it.activeRunId == run.id) it.copy(nextScheduledTimeMs = nextSampleWall) else it
                    }

                    // Sleep in short bounded slices against SystemClock.elapsedRealtime()
                    while (loopRunning.get() && activeRunId == run.id) {
                        val remaining = nextSampleElapsed - SystemClock.elapsedRealtime()
                        if (remaining <= 0L) break
                        try {
                            Thread.sleep(remaining.coerceAtMost(SLEEP_SLICE_MS))
                        } catch (_: InterruptedException) {
                            if (!loopRunning.get() || activeRunId != run.id) return@Thread
                        }
                    }

                    if (!loopRunning.get() || activeRunId != run.id) break

                    // Ensure continuous WakeLock stays held before reading/logging/beeping
                    acquireContinuousWakeLock()

                    try {
                        val batt = readBattery(applicationContext)
                        val outcome = runBlocking {
                            BatterySampleEngine.recordTimeSample(
                                ctx = applicationContext,
                                runId = run.id,
                                batt = batt,
                                source = if (safeInterval < 60_000L) "FixedGridSubMin" else "FixedGridWakeLock"
                            )
                        }
                        if (outcome.completed || outcome.run == null) {
                            shutdownCleanly()
                            break
                        }

                        // Strictly advance to the next fixed-grid index (never `now + intervalMs`)
                        val afterElapsed = SystemClock.elapsedRealtime()
                        val computedNext = (((afterElapsed - startElapsedMs).coerceAtLeast(0L)) / safeInterval) + 1L
                        sampleIndex = maxOf(sampleIndex + 1L, computedNext)

                        if (rescheduleAlarmClock && outcome.recorded) {
                            val nextAlarmWall = run.startTime + (sampleIndex * safeInterval)
                            BatteryAlarmScheduler.scheduleSampleAlarmAt(applicationContext, run.id, nextAlarmWall)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in fixed-grid sampling tick", e)
                        BatteryDiagnostics.reportError("Sampler tick error: ${e.message ?: e.javaClass.simpleName}", applicationContext)
                        val afterErrElapsed = SystemClock.elapsedRealtime()
                        sampleIndex = (((afterErrElapsed - startElapsedMs).coerceAtLeast(0L)) / safeInterval) + 1L
                    }
                }
            } finally {
                if (Thread.currentThread() === samplingThread) {
                    loopRunning.set(false)
                }
            }
        }, "TTL-FixedGridSampler").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
        }

        samplingThread = worker
        worker.start()
    }

    /** Periodic 30-second WakeLock-backed safety poll for % Drop / % Gain mode. */
    private fun startFixedGridChangeLoop(run: BatteryRun) {
        stopFixedGridLoop()
        val pollMs = 30_000L
        loopRunning.set(true)

        val worker = Thread({
            try {
                var nextCheckElapsed = SystemClock.elapsedRealtime() + pollMs
                while (loopRunning.get() && activeRunId == run.id) {
                    while (loopRunning.get() && activeRunId == run.id) {
                        val remaining = nextCheckElapsed - SystemClock.elapsedRealtime()
                        if (remaining <= 0L) break
                        try {
                            Thread.sleep(remaining.coerceAtMost(SLEEP_SLICE_MS))
                        } catch (_: InterruptedException) {
                            if (!loopRunning.get() || activeRunId != run.id) return@Thread
                        }
                    }
                    if (!loopRunning.get() || activeRunId != run.id) break
                    nextCheckElapsed += pollMs
                    if (nextCheckElapsed <= SystemClock.elapsedRealtime()) {
                        nextCheckElapsed = SystemClock.elapsedRealtime() + pollMs
                    }

                    acquireContinuousWakeLock()
                    try {
                        val batt = readBattery(applicationContext)
                        val outcome = runBlocking {
                            BatterySampleEngine.handleBatteryBroadcast(
                                ctx = applicationContext,
                                runId = run.id,
                                batt = batt,
                                source = "StrictChangeCheck"
                            )
                        }
                        if (outcome.completed || outcome.run == null) {
                            shutdownCleanly()
                            break
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in % Change safety check", e)
                    }
                }
            } finally {
                if (Thread.currentThread() === samplingThread) {
                    loopRunning.set(false)
                }
            }
        }, "TTL-FixedGridChangeCheck").apply {
            isDaemon = true
        }

        samplingThread = worker
        worker.start()
    }

    private fun stopFixedGridLoop() {
        loopRunning.set(false)
        val t = samplingThread
        samplingThread = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.interrupt() }
        }
    }

    private fun registerBatteryReceiver() {
        if (receiverRegistered) return
        try {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            ContextCompat.registerReceiver(
                this,
                batteryReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register ACTION_BATTERY_CHANGED receiver", e)
            BatteryDiagnostics.reportError("Failed to register battery receiver: ${e.message}", applicationContext)
        }
    }

    private fun unregisterBatteryReceiver() {
        if (!receiverRegistered) return
        try {
            unregisterReceiver(batteryReceiver)
        } catch (e: Exception) {
            Log.w(TAG, "Error unregistering battery receiver", e)
        }
        receiverRegistered = false
    }

    /**
     * Holds a continuous service-scoped PARTIAL_WAKE_LOCK with NO short timeout so the CPU
     * cannot enter deep sleep mid-test. Released explicitly only on STOP, target reached, or onDestroy().
     */
    @SuppressLint("WakelockTimeout")
    private fun acquireContinuousWakeLock() {
        try {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val wl = serviceWakeLock ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "TTL:BatterySamplingContinuousWakeLock"
            ).apply {
                setReferenceCounted(false)
            }.also { serviceWakeLock = it }
            if (!wl.isHeld) {
                wl.acquire()
            }
            isWakeLockHeld = wl.isHeld
            BatteryDiagnostics.update { it.copy(wakeLockHeld = isWakeLockHeld) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire continuous PARTIAL_WAKE_LOCK", e)
            BatteryDiagnostics.reportError("WakeLock acquisition failed: ${e.message}", applicationContext)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (serviceWakeLock?.isHeld == true) serviceWakeLock?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing PARTIAL_WAKE_LOCK", e)
        }
        serviceWakeLock = null
        isWakeLockHeld = false
        BatteryDiagnostics.update { it.copy(wakeLockHeld = false) }
    }

    private fun shutdownCleanly() {
        isServiceAlive = false
        stopFixedGridLoop()
        activeRunId = -1L
        BatteryAlarmScheduler.cancelAll(applicationContext)
        unregisterBatteryReceiver()
        releaseWakeLock()
        BatteryDiagnostics.update {
            it.copy(
                serviceRunning = false,
                nextScheduledTimeMs = null,
                wakeLockHeld = false
            )
        }
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Log.w(TAG, "stopForeground warning", e)
        }
        stopSelf()
    }

    override fun onDestroy() {
        isServiceAlive = false
        stopFixedGridLoop()
        unregisterBatteryReceiver()
        releaseWakeLock()
        BatteryDiagnostics.update {
            if (it.serviceRunning) it.copy(serviceRunning = false, wakeLockHeld = false, statusLabel = "Service stopped") else it
        }
        scope.cancel()
        super.onDestroy()
    }
}
