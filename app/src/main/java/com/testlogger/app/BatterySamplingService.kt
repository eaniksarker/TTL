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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

/**
 * Synchronous SharedPreferences state store for the pure AlarmManager.setAlarmClock() chain.
 * Persists testStartWallTimeMs, intervalMs, sampleIndex, and isRunning using commit() so
 * BroadcastReceiver wakeups always read consistent fixed-grid anchor values immediately.
 */
object BatterySessionStore {
    private const val PREFS = "battery_sampling_session"
    private const val KEY_IS_RUNNING = "is_running"
    private const val KEY_RUN_ID = "active_run_id"
    private const val KEY_START_WALL_MS = "test_start_wall_time_ms"
    private const val KEY_INTERVAL_MS = "interval_ms"
    private const val KEY_SAMPLE_INDEX = "sample_index"
    private const val KEY_MODE = "sampling_mode"
    private const val KEY_VALUE = "sampling_value"
    private const val KEY_UNIT = "sampling_unit"
    private const val KEY_TARGET = "target_pct"
    private const val KEY_LAST_PCT = "last_logged_pct"
    private const val KEY_TEST_TYPE = "test_type"

    const val CHANGE_MODE_BACKUP_MS = 30_000L

    data class SessionSnapshot(
        val isRunning: Boolean,
        val runId: Long,
        val testStartWallTimeMs: Long,
        val intervalMs: Long,
        val sampleIndex: Long,
        val samplingMode: String,
        val testType: String
    )

    @SuppressLint("ApplySharedPref")
    fun startSession(ctx: Context, run: BatteryRun, initialSampleIndex: Long = 0L) {
        val intervalMs = if (run.samplingMode == BatterySamplingMode.TIME) {
            (run.intervalSeconds() * 1000L).coerceAtLeast(1_000L)
        } else {
            CHANGE_MODE_BACKUP_MS
        }
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_IS_RUNNING, true)
            .putLong(KEY_RUN_ID, run.id)
            .putLong(KEY_START_WALL_MS, run.startTime)
            .putLong(KEY_INTERVAL_MS, intervalMs)
            .putLong(KEY_SAMPLE_INDEX, initialSampleIndex.coerceAtLeast(0L))
            .putString(KEY_MODE, run.samplingMode)
            .putInt(KEY_VALUE, run.samplingValue)
            .putString(KEY_UNIT, run.samplingUnit)
            .putInt(KEY_TARGET, run.targetPct)
            .putInt(KEY_LAST_PCT, run.lastLoggedPct)
            .putString(KEY_TEST_TYPE, run.testType)
            .commit()
    }

    /** Ensures session exists for a resumed run without resetting sampleIndex if already matching. */
    @SuppressLint("ApplySharedPref")
    fun ensureSession(ctx: Context, run: BatteryRun) {
        val current = snapshot(ctx)
        if (current != null && current.isRunning && current.runId == run.id) {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_LAST_PCT, run.lastLoggedPct)
                .commit()
            return
        }
        val intervalMs = if (run.samplingMode == BatterySamplingMode.TIME) {
            (run.intervalSeconds() * 1000L).coerceAtLeast(1_000L)
        } else {
            CHANGE_MODE_BACKUP_MS
        }
        val elapsed = (System.currentTimeMillis() - run.startTime).coerceAtLeast(0L)
        val reconstructedIndex = elapsed / intervalMs
        startSession(ctx, run, initialSampleIndex = reconstructedIndex)
    }

    @SuppressLint("ApplySharedPref")
    fun saveSampleIndex(ctx: Context, newIndex: Long) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_SAMPLE_INDEX, newIndex.coerceAtLeast(0L))
            .commit()
    }

    fun updateLastLoggedPct(ctx: Context, pct: Int) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_LAST_PCT, pct)
            .apply()
    }

    fun snapshot(ctx: Context): SessionSnapshot? {
        val sp = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val running = sp.getBoolean(KEY_IS_RUNNING, false)
        val id = sp.getLong(KEY_RUN_ID, -1L)
        if (!running || id < 0L) return null
        val startWall = sp.getLong(KEY_START_WALL_MS, System.currentTimeMillis())
        val intervalMs = sp.getLong(KEY_INTERVAL_MS, CHANGE_MODE_BACKUP_MS).coerceAtLeast(1_000L)
        val sampleIndex = sp.getLong(KEY_SAMPLE_INDEX, 0L).coerceAtLeast(0L)
        val mode = sp.getString(KEY_MODE, BatterySamplingMode.TIME) ?: BatterySamplingMode.TIME
        val testType = sp.getString(KEY_TEST_TYPE, BatteryTestType.DISCHARGING) ?: BatteryTestType.DISCHARGING
        return SessionSnapshot(
            isRunning = running,
            runId = id,
            testStartWallTimeMs = startWall,
            intervalMs = intervalMs,
            sampleIndex = sampleIndex,
            samplingMode = mode,
            testType = testType
        )
    }

    fun activeRunId(ctx: Context): Long {
        val sp = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return if (sp.getBoolean(KEY_IS_RUNNING, false)) sp.getLong(KEY_RUN_ID, -1L) else -1L
    }

    @SuppressLint("ApplySharedPref")
    fun clear(ctx: Context) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .clear()
            .putBoolean(KEY_IS_RUNNING, false)
            .commit()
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
 * Pure AlarmManager.setAlarmClock() fixed-grid scheduler.
 * Drives EVERY time-based battery sample (1s, 10s, minutes, hours) and the 30-second
 * % Drop / % Gain backup check so Android exits Doze and low-power states without deferring delivery.
 */
object BatteryAlarmScheduler {
    private const val TAG = "BatteryAlarmScheduler"
    private const val REQUEST_CODE_SHOW_APP = 4200
    private const val REQUEST_CODE_SAMPLE = 4201
    private const val LEGACY_REQUEST_CODE_WATCHDOG = 4202

    const val ACTION_BATTERY_ALARM_SAMPLE = "com.testlogger.app.ACTION_BATTERY_ALARM_SAMPLE"
    private const val LEGACY_ACTION_BATTERY_WATCHDOG = "com.testlogger.app.ACTION_BATTERY_WATCHDOG"
    const val EXTRA_RUN_ID = "battery_alarm_run_id"
    const val EXTRA_SAMPLE_INDEX = "battery_alarm_sample_index"

    data class ScheduleResult(
        val scheduled: Boolean,
        val triggerWallMs: Long?,
        val usedAlarmClock: Boolean,
        val warning: String? = null
    )

    data class FixedGridTarget(
        val nextSampleIndex: Long,
        val nextTriggerMs: Long
    )

    /**
     * Computes the exact next fixed-grid trigger from [testStartWallTimeMs]:
     *   nextTriggerMs = testStartWallTimeMs + ((sampleIndex + 1) * intervalMs)
     * If a clock jump or severe OS delay pushes that slot into the past, advances to the
     * next future fixed-grid multiple so cadence NEVER drifts off the original anchor.
     */
    fun computeNextFixedGridTarget(
        testStartWallTimeMs: Long,
        intervalMs: Long,
        sampleIndex: Long,
        nowWallMs: Long = System.currentTimeMillis()
    ): FixedGridTarget {
        val safeInterval = intervalMs.coerceAtLeast(1_000L)
        var targetIndex = sampleIndex + 1L
        var targetTriggerMs = testStartWallTimeMs + (targetIndex * safeInterval)
        if (targetTriggerMs <= nowWallMs + 200L) {
            val futureIndex = (((nowWallMs + 200L) - testStartWallTimeMs).coerceAtLeast(0L) / safeInterval) + 1L
            targetIndex = maxOf(targetIndex, futureIndex)
            targetTriggerMs = testStartWallTimeMs + (targetIndex * safeInterval)
        }
        return FixedGridTarget(nextSampleIndex = targetIndex, nextTriggerMs = targetTriggerMs)
    }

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

    private fun samplePendingIntent(ctx: Context, runId: Long, targetSampleIndex: Long): PendingIntent {
        val app = ctx.applicationContext
        val intent = Intent(app, BatteryAlarmReceiver::class.java).apply {
            action = ACTION_BATTERY_ALARM_SAMPLE
            putExtra(EXTRA_RUN_ID, runId)
            putExtra(EXTRA_SAMPLE_INDEX, targetSampleIndex)
        }
        return PendingIntent.getBroadcast(
            app,
            REQUEST_CODE_SAMPLE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun scheduleAlarmClockAt(
        ctx: Context,
        runId: Long,
        triggerAtWallMs: Long,
        targetSampleIndex: Long = 0L,
        logToDiagnostics: Boolean = true
    ): ScheduleResult {
        val app = ctx.applicationContext
        val am = app.getSystemService(AlarmManager::class.java)
        val safeTriggerWallMs = triggerAtWallMs.coerceAtLeast(System.currentTimeMillis() + 250L)

        if (am == null) {
            val msg = "AlarmManager unavailable — unable to schedule setAlarmClock()."
            Log.e(TAG, msg)
            if (logToDiagnostics) BatteryDiagnostics.logEvent(app, msg)
            return ScheduleResult(scheduled = false, triggerWallMs = safeTriggerWallMs, usedAlarmClock = false, warning = msg)
        }

        val opPi = samplePendingIntent(app, runId, targetSampleIndex)
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                val clockInfo = AlarmManager.AlarmClockInfo(safeTriggerWallMs, showAppPendingIntent(app))
                am.setAlarmClock(clockInfo, opPi)
                if (logToDiagnostics) {
                    BatteryDiagnostics.logEvent(
                        app,
                        "Next AlarmClock #$targetSampleIndex set for ${BatteryDiagnostics.formatHms(safeTriggerWallMs)}"
                    )
                }
                ScheduleResult(scheduled = true, triggerWallMs = safeTriggerWallMs, usedAlarmClock = true)
            } else {
                val warn = "Exact Alarms permission is denied. Tap Allow so AlarmManager.setAlarmClock() can wake the device from Doze."
                Log.w(TAG, warn)
                if (logToDiagnostics) BatteryDiagnostics.logEvent(app, warn)
                // Best-effort non-exact fallback so nothing crashes, while prominently warning user
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, safeTriggerWallMs, opPi)
                ScheduleResult(scheduled = true, triggerWallMs = safeTriggerWallMs, usedAlarmClock = false, warning = warn)
            }
        } catch (se: SecurityException) {
            val warn = "Exact Alarm permission revoked — allow Exact Alarms in Settings for Doze-exempt setAlarmClock()."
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

    fun cancelAll(ctx: Context) {
        val app = ctx.applicationContext
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        listOf(
            REQUEST_CODE_SAMPLE to ACTION_BATTERY_ALARM_SAMPLE,
            LEGACY_REQUEST_CODE_WATCHDOG to LEGACY_ACTION_BATTERY_WATCHDOG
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
                BatterySessionStore.ensureSession(app, existing)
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
            // Persist fixed-grid anchor immediately (sampleIndex = 0, isRunning = true)
            BatterySessionStore.startSession(app, run, initialSampleIndex = 0L)
            updateOngoingNotification(app, run, batt.pct, sampleCount = 1, lastSampleTimeMs = now)
            BatteryDiagnostics.update {
                it.copy(
                    serviceRunning = true,
                    statusLabel = "Running (AlarmClock)",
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
        source: String = "AlarmClock"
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
            val intervalMs = (run.intervalSeconds() * 1000L).coerceAtLeast(1_000L)
            // Tiny dedup guard ONLY against accidental double-delivery on the same second
            val dedupWindowMs = (intervalMs * 0.25).toLong().coerceIn(300L, 4_000L)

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
                BatterySessionStore.updateLastLoggedPct(app, effectivePct)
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
        source: String = "Broadcast"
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
                BatterySessionStore.updateLastLoggedPct(app, batt.pct)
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
 * Manifest-registered BroadcastReceiver driven purely by AlarmManager.setAlarmClock().
 * On EVERY wakeup (10s, 30s, minutes, hours, or % Change 30s backup):
 *   1. Calls goAsync() + acquires a fresh 20-second PARTIAL_WAKE_LOCK.
 *   2. Increments sampleIndex and IMMEDIATELY schedules the NEXT fixed-grid setAlarmClock() FIRST.
 *   3. Reads battery synchronously from sticky ACTION_BATTERY_CHANGED, saves to Room,
 *      updates notification, plays optional beep, and checks stop threshold.
 *   4. Releases WakeLock and calls pendingResult.finish() in finally.
 */
class BatteryAlarmReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "BatteryAlarmReceiver"
        private const val ALARM_WAKELOCK_MS = 20_000L
    }

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        BatteryDiagnostics.hydrate(app)
        val pendingResult = goAsync()

        val pm = app.getSystemService(PowerManager::class.java)
        val wakeLock = try {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TTL:BatteryAlarmClockWake")?.apply {
                setReferenceCounted(false)
                acquire(ALARM_WAKELOCK_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire 20s alarm WakeLock: ${e.message}", e)
            null
        }

        val runIdExtra = intent.getLongExtra(BatteryAlarmScheduler.EXTRA_RUN_ID, -1L)

        CoroutineScope(Dispatchers.IO).launch {
            try {
                handleAlarmClockTick(app, runIdExtra)
            } catch (e: Exception) {
                Log.e(TAG, "Unhandled error in BatteryAlarmReceiver", e)
                BatteryDiagnostics.reportError("Alarm receiver error: ${e.message ?: e.javaClass.simpleName}", app)
            } finally {
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (e: Exception) {
                    Log.w(TAG, "Error releasing 20s alarm WakeLock", e)
                }
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleAlarmClockTick(app: Context, runIdExtra: Long) {
        val nowMs = System.currentTimeMillis()
        BatteryDiagnostics.logEvent(app, "AlarmClock fired at ${BatteryDiagnostics.formatHms(nowMs)}")

        val session = BatterySessionStore.snapshot(app)
        val dao = Db.get(app).dao()

        // Resolve active run from SharedPreferences first, falling back to Room
        val resolvedRunId = when {
            session != null && session.isRunning -> session.runId
            runIdExtra >= 0L -> runIdExtra
            else -> dao.activeBatteryRun()?.id ?: -1L
        }
        if (resolvedRunId < 0L) {
            BatterySessionStore.clear(app)
            BatteryAlarmScheduler.cancelAll(app)
            return
        }

        val run = dao.batteryRun(resolvedRunId)
        if (run == null || run.status != "RUNNING") {
            BatterySessionStore.clear(app)
            BatteryAlarmScheduler.cancelAll(app)
            app.stopService(Intent(app, BatterySamplingService::class.java))
            return
        }

        // STEP 1 (CRITICAL): Increment sampleIndex & schedule the NEXT fixed-grid setAlarmClock() FIRST
        // before any battery read, Room write, notification update, or audio beep so the chain NEVER breaks.
        val nextRes = if (run.samplingMode == BatterySamplingMode.TIME) {
            val startWall = session?.testStartWallTimeMs ?: run.startTime
            val intervalMs = (session?.intervalMs ?: (run.intervalSeconds() * 1000L)).coerceAtLeast(1_000L)
            val currentIdx = session?.sampleIndex ?: ((nowMs - startWall).coerceAtLeast(0L) / intervalMs)
            val firedIdx = currentIdx + 1L
            val nextTarget = BatteryAlarmScheduler.computeNextFixedGridTarget(
                testStartWallTimeMs = startWall,
                intervalMs = intervalMs,
                sampleIndex = firedIdx,
                nowWallMs = nowMs
            )
            // Persist fired sampleIndex immediately before scheduling next slot
            BatterySessionStore.saveSampleIndex(app, nextTarget.nextSampleIndex - 1L)
            BatteryAlarmScheduler.scheduleAlarmClockAt(
                ctx = app,
                runId = run.id,
                triggerAtWallMs = nextTarget.nextTriggerMs,
                targetSampleIndex = nextTarget.nextSampleIndex,
                logToDiagnostics = true
            )
        } else {
            // % Drop / % Gain mode: 30-second setAlarmClock() backup check
            val nextBackupMs = nowMs + BatterySessionStore.CHANGE_MODE_BACKUP_MS
            BatteryAlarmScheduler.scheduleAlarmClockAt(
                ctx = app,
                runId = run.id,
                triggerAtWallMs = nextBackupMs,
                targetSampleIndex = (session?.sampleIndex ?: 0L) + 1L,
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

        // STEP 2: Read battery synchronously via sticky ACTION_BATTERY_CHANGED + save to Room + beep + target check
        val batt = readBattery(app)
        val outcome = if (run.samplingMode == BatterySamplingMode.TIME) {
            BatterySampleEngine.recordTimeSample(app, run.id, batt, source = "AlarmClock")
        } else {
            BatterySampleEngine.handleBatteryBroadcast(app, run.id, batt, source = "AlarmClock30sCheck")
        }

        // STEP 3: If completed, cancel the pre-scheduled alarm and stop the protector service;
        // otherwise ensure the Foreground Service protector stays alive without disturbing the alarm chain.
        if (outcome.completed || outcome.run == null || outcome.run.status != "RUNNING") {
            BatterySessionStore.clear(app)
            BatteryAlarmScheduler.cancelAll(app)
            app.stopService(Intent(app, BatterySamplingService::class.java))
        } else if (!BatterySamplingService.isServiceAlive) {
            val reviveIntent = Intent(app, BatterySamplingService::class.java)
                .setAction(BatterySamplingService.ACTION_REVIVE_PROTECTOR)
                .putExtra(BatterySamplingService.EXTRA_RUN_ID, run.id)
            runCatching {
                ContextCompat.startForegroundService(app, reviveIntent)
                BatteryDiagnostics.logEvent(app, "Protector service revived for run #${run.id}")
            }.onFailure { e ->
                Log.w(TAG, "Unable to revive protector service: ${e.message}", e)
            }
        }
    }
}

/** Resumes any interrupted RUNNING battery test after device reboot. */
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
 * START_STICKY Foreground Service protector (specialUse).
 * Keeps the process at foreground priority with the live notification and dynamically listens to
 * ACTION_BATTERY_CHANGED for instant % Drop / % Gain and target-reached detection.
 *
 * ZERO in-process sampling timers exist here: ALL timed sampling is driven exclusively by
 * BatteryAlarmReceiver via fixed-grid AlarmManager.setAlarmClock() chaining.
 */
class BatterySamplingService : Service() {
    companion object {
        private const val TAG = "BatterySamplingService"
        @Volatile var isServiceAlive: Boolean = false
        @Volatile var isWakeLockHeld: Boolean = false

        const val ACTION_START = "com.testlogger.app.BATTERY_SAMPLING_START"
        const val ACTION_REVIVE_PROTECTOR = "com.testlogger.app.BATTERY_SAMPLING_REVIVE"
        const val ACTION_STOP = "com.testlogger.app.BATTERY_SAMPLING_STOP"
        const val ACTION_UPDATE_SETTINGS = "com.testlogger.app.BATTERY_SAMPLING_UPDATE_SETTINGS"

        const val EXTRA_RUN_ID = "run_id"
        const val EXTRA_NAME = "test_name"
        const val EXTRA_SAMPLING_MODE = "sampling_mode"
        const val EXTRA_SAMPLING_VALUE = "sampling_value"
        const val EXTRA_SAMPLING_UNIT = "sampling_unit"
        const val EXTRA_TARGET_PCT = "target_pct"
        const val EXTRA_TEST_TYPE = "test_type"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var protectorWakeLock: PowerManager.WakeLock? = null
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
                BatterySessionStore.clear(applicationContext)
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
                        applyOptionalProtectorWakeLock()
                    }
                }
                return START_STICKY
            }

            ACTION_REVIVE_PROTECTOR -> {
                val session = BatterySessionStore.snapshot(applicationContext)
                val isCharging = session?.testType == BatteryTestType.CHARGING
                val notifTitle = if (isCharging) "TTL Battery Charging Test" else "TTL Battery Discharging Test"
                if (!enterForeground(notifTitle, "Restoring foreground monitor…")) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                isServiceAlive = true
                val requestedRunId = intent.getLongExtra(EXTRA_RUN_ID, session?.runId ?: -1L)
                scope.launch {
                    try {
                        val dao = Db.get(applicationContext).dao()
                        val run = (if (requestedRunId >= 0L) dao.batteryRun(requestedRunId) else null) ?: dao.activeBatteryRun()
                        if (run == null || run.status != "RUNNING") {
                            shutdownCleanly()
                            return@launch
                        }
                        attachProtectorOnly(run)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to revive protector service", e)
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
                    "Test: $initialName | Scheduling AlarmClock…"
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
                        startProtectorAndScheduleFirstAlarm(run)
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

    /** Re-attaches foreground notification + dynamic broadcast receiver WITHOUT touching the active AlarmClock chain. */
    private suspend fun attachProtectorOnly(run: BatteryRun) {
        activeRunId = run.id
        isServiceAlive = true
        BatterySessionStore.ensureSession(applicationContext, run)
        val existing = Db.get(applicationContext).dao().batterySamplesOnce(run.id)
        val lastSample = existing.lastOrNull()
        BatterySampleEngine.updateOngoingNotification(
            applicationContext,
            run,
            lastSample?.batteryPct ?: run.lastLoggedPct,
            existing.size,
            lastSample?.time
        )
        registerBatteryReceiver()
        applyOptionalProtectorWakeLock()
        BatteryDiagnostics.update {
            it.copy(
                serviceRunning = true,
                statusLabel = "Running (AlarmClock)",
                activeRunId = run.id,
                samplesCollected = existing.size,
                lastSampleTimeMs = lastSample?.time,
                lastSamplePct = lastSample?.batteryPct ?: run.lastLoggedPct,
                wakeLockHeld = isWakeLockHeld,
                errorMessage = null
            )
        }
    }

    /**
     * Initializes the foreground protector + dynamic ACTION_BATTERY_CHANGED receiver and kicks off
     * the pure AlarmManager.setAlarmClock() chain. Does NOT start any in-process timer or thread.
     */
    private suspend fun startProtectorAndScheduleFirstAlarm(run: BatteryRun) {
        activeRunId = run.id
        isServiceAlive = true
        BatteryAlarmScheduler.cancelAll(applicationContext)
        BatterySessionStore.ensureSession(applicationContext, run)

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

        registerBatteryReceiver()
        applyOptionalProtectorWakeLock()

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

        val session = BatterySessionStore.snapshot(applicationContext)
        if (run.samplingMode == BatterySamplingMode.TIME) {
            val startWall = session?.testStartWallTimeMs ?: run.startTime
            val intervalMs = (run.intervalSeconds() * 1000L).coerceAtLeast(1_000L)
            val currentIdx = session?.sampleIndex ?: 0L
            val firstTarget = BatteryAlarmScheduler.computeNextFixedGridTarget(
                testStartWallTimeMs = startWall,
                intervalMs = intervalMs,
                sampleIndex = currentIdx,
                nowWallMs = System.currentTimeMillis()
            )
            BatterySessionStore.saveSampleIndex(applicationContext, firstTarget.nextSampleIndex - 1L)
            val alarmRes = BatteryAlarmScheduler.scheduleAlarmClockAt(
                ctx = applicationContext,
                runId = run.id,
                triggerAtWallMs = firstTarget.nextTriggerMs,
                targetSampleIndex = firstTarget.nextSampleIndex,
                logToDiagnostics = true
            )
            BatteryDiagnostics.update {
                it.copy(
                    serviceRunning = true,
                    statusLabel = "Running (AlarmClock)",
                    activeRunId = run.id,
                    samplesCollected = existing.size,
                    lastSampleTimeMs = lastSample?.time,
                    lastSamplePct = lastSample?.batteryPct ?: run.lastLoggedPct,
                    nextScheduledTimeMs = alarmRes.triggerWallMs,
                    usingFallbackAlarm = !alarmRes.usedAlarmClock,
                    wakeLockHeld = isWakeLockHeld,
                    warningMessage = alarmRes.warning,
                    errorMessage = null
                )
            }
        } else {
            // % Drop / % Gain mode: dynamic ACTION_BATTERY_CHANGED receiver + 30-second setAlarmClock() backup check
            val nextBackupMs = System.currentTimeMillis() + BatterySessionStore.CHANGE_MODE_BACKUP_MS
            val alarmRes = BatteryAlarmScheduler.scheduleAlarmClockAt(
                ctx = applicationContext,
                runId = run.id,
                triggerAtWallMs = nextBackupMs,
                targetSampleIndex = (session?.sampleIndex ?: 0L) + 1L,
                logToDiagnostics = false
            )
            val modeVerb = if (run.isChargingTest()) "% Gain" else "% Drop"
            BatteryDiagnostics.logEvent(
                applicationContext,
                "$modeVerb mode active: dynamic receiver + 30s AlarmClock backup"
            )
            BatteryDiagnostics.update {
                it.copy(
                    serviceRunning = true,
                    statusLabel = "Running (AlarmClock)",
                    activeRunId = run.id,
                    samplesCollected = existing.size,
                    lastSampleTimeMs = lastSample?.time,
                    lastSamplePct = lastSample?.batteryPct ?: run.lastLoggedPct,
                    nextScheduledTimeMs = null,
                    usingFallbackAlarm = !alarmRes.usedAlarmClock,
                    wakeLockHeld = isWakeLockHeld,
                    warningMessage = if (!alarmRes.usedAlarmClock) alarmRes.warning else null,
                    errorMessage = null
                )
            }
        }
    }

    /** Optional process-protector WakeLock (runs NO duplicate timer; AlarmClock solely triggers samples). */
    @SuppressLint("WakelockTimeout")
    private fun applyOptionalProtectorWakeLock() {
        val strict = Prefs.batteryStrictWakeLock(applicationContext)
        if (strict) {
            try {
                val pm = getSystemService(PowerManager::class.java) ?: return
                val wl = protectorWakeLock ?: pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "TTL:BatteryServiceProtector"
                ).apply {
                    setReferenceCounted(false)
                }.also { protectorWakeLock = it }
                if (!wl.isHeld) wl.acquire()
                isWakeLockHeld = wl.isHeld
            } catch (e: Exception) {
                Log.w(TAG, "Protector WakeLock warning: ${e.message}", e)
                isWakeLockHeld = false
            }
        } else {
            releaseWakeLock()
        }
        BatteryDiagnostics.update { it.copy(wakeLockHeld = isWakeLockHeld) }
    }

    private fun releaseWakeLock() {
        try {
            if (protectorWakeLock?.isHeld == true) protectorWakeLock?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing protector PARTIAL_WAKE_LOCK", e)
        }
        protectorWakeLock = null
        isWakeLockHeld = false
        BatteryDiagnostics.update { it.copy(wakeLockHeld = false) }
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

    private fun shutdownCleanly() {
        isServiceAlive = false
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
        unregisterBatteryReceiver()
        releaseWakeLock()
        BatteryDiagnostics.update {
            if (it.serviceRunning) it.copy(serviceRunning = false, wakeLockHeld = false, statusLabel = "Service stopped") else it
        }
        scope.cancel()
        super.onDestroy()
    }
}
