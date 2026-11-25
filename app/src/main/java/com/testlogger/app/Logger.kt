package com.testlogger.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        getSystemService(ConnectivityManager::class.java)
            .registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    CoroutineScope(Dispatchers.IO).launch { Weather.syncPending(applicationContext) }
                }
            })
    }
}

object BatteryLogger {
    fun start(
        ctx: Context,
        name: String,
        samplingMode: String,
        samplingValue: Int,
        samplingUnit: String,
        targetPct: Int
    ) {
        val app = ctx.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            val dao = Db.get(app).dao()
            // Avoid two independent battery runs at once.
            val existing = dao.activeBatteryRun()
            if (existing != null) return@launch
            val b = readBattery(app)
            val safeTarget = targetPct.coerceIn(0, 99)
            if (b.pct <= safeTarget) return@launch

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
            val id = dao.insertBatteryRun(
                BatteryRun(
                    name = name.ifBlank { "Idle battery discharging" },
                    startTime = now,
                    startPct = b.pct,
                    targetPct = safeTarget,
                    intervalMinutes = approxMinutes,
                    startCharging = b.charging,
                    samplingMode = samplingMode,
                    samplingValue = safeValue,
                    samplingUnit = safeUnit,
                    lastLoggedPct = b.pct
                )
            )
            // Log initial baseline sample immediately
            dao.insertBatterySample(
                BatterySample(
                    runId = id,
                    time = now,
                    batteryPct = b.pct,
                    tempC = b.tempC,
                    charging = b.charging
                )
            )
            val intent = Intent(app, BatteryDischargingService::class.java)
                .setAction(BatteryDischargingService.ACTION_START)
                .putExtra(BatteryDischargingService.EXTRA_RUN_ID, id)
            ContextCompat.startForegroundService(app, intent)
        }
    }

    fun stop(ctx: Context) {
        val app = ctx.applicationContext
        val intent = Intent(app, BatteryDischargingService::class.java)
            .setAction(BatteryDischargingService.ACTION_STOP)
        runCatching { app.startService(intent) }.onFailure {
            CoroutineScope(Dispatchers.IO).launch { BatterySampleEngine.stopManually(app) }
        }
    }
}

object Logger {
    private fun svc(ctx: Context, action: String, t: TestCase) {
        val i = Intent(ctx, MonitorService::class.java).setAction(action)
            .putExtra("testId", t.id).putExtra("interval", t.intervalSec).putExtra("afterMin", t.trackAfterMin)
        ContextCompat.startForegroundService(ctx, i)
    }

    suspend fun start(ctx: Context, name: String, appName: String?, role: String, locationName: String?, track: Boolean, interval: Int, afterMin: Int) =
        withContext(Dispatchers.IO) {
            val app = ctx.applicationContext
            val dao = Db.get(app).dao()
            val b = readBattery(app)
            val now = System.currentTimeMillis()
            val id = dao.insertTest(
                TestCase(name = name, startTime = now, appName = appName, role = role, locationName = locationName, startBattery = b.pct, startTempC = b.tempC,
                    startCharging = b.charging, trackTemp = track, intervalSec = interval,
                    trackAfterMin = afterMin)
            )
            makeSample(app, id, "DURING", b)?.let { dao.insertSample(it) }
            if (track) dao.test(id)?.let { svc(app, MonitorService.ACTION_START, it) }
            Loc.get(app)?.let { (la, lo) -> dao.test(id)?.let { dao.updateTest(it.copy(lat = la, lon = lo)) } }
            Weather.syncPending(app)
        }

    suspend fun finish(ctx: Context, t: TestCase, result: String?, notes: String?, tags: String?) =
        withContext(Dispatchers.IO) {
            val app = ctx.applicationContext
            val dao = Db.get(app).dao()
            val b = readBattery(app)
            val now = System.currentTimeMillis()
            val cur = dao.test(t.id) ?: return@withContext
            dao.updateTest(cur.copy(endTime = now, endBattery = b.pct, endTempC = b.tempC, endCharging = b.charging,
                result = result, notes = notes, tags = tags))
            makeSample(app, t.id, "DURING", b)?.let { dao.insertSample(it) }
            if (cur.trackTemp) svc(app, if (cur.trackAfterMin > 0) MonitorService.ACTION_AFTER else MonitorService.ACTION_STOP, cur)
        }
}

/** Foreground service: samples battery temp + sensors during the test and (optionally) after it. */
class MonitorService : Service() {
    companion object {
        const val ACTION_START = "start"; const val ACTION_AFTER = "after"; const val ACTION_STOP = "stop"
        const val ACTION_BATTERY_START = "battery_start"; const val ACTION_BATTERY_STOP = "battery_stop"
        private const val CH = "monitor"; private const val CH_ALERT = "alerts"
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var lastAlert = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_BATTERY_STOP) {
            job?.cancel()
            scope.launch {
                val dao = Db.get(applicationContext).dao()
                dao.activeBatteryRun()?.let { r ->
                    val b = readBattery(applicationContext)
                    dao.insertBatterySample(BatterySample(runId = r.id, time = System.currentTimeMillis(), batteryPct = b.pct, tempC = b.tempC, charging = b.charging))
                    dao.updateBatteryRun(r.copy(endTime = System.currentTimeMillis(), endCharging = b.charging, status = "STOPPED"))
                }
                releaseWakeLock(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            }
            return START_NOT_STICKY
        }
        if (intent == null) {
            // START_STICKY may restart the service without the original Intent. Resume a persisted battery run if present.
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH, "TestLogger monitoring", NotificationManager.IMPORTANCE_LOW))
            ServiceCompat.startForeground(this, 1, NotificationCompat.Builder(this, CH)
                .setSmallIcon(android.R.drawable.ic_lock_idle_charging).setContentTitle("TestLogger")
                .setContentText("Restoring background monitoring…").setOngoing(true).build(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            scope.launch {
                val dao = Db.get(applicationContext).dao()
                val activeTest = dao.testsOnce().firstOrNull { it.endTime == null && it.trackTemp }
                val run = dao.activeBatteryRun()
                if (run != null) {
                    ContextCompat.startForegroundService(
                        applicationContext,
                        Intent(applicationContext, BatteryDischargingService::class.java)
                            .setAction(BatteryDischargingService.ACTION_START)
                            .putExtra(BatteryDischargingService.EXTRA_RUN_ID, run.id)
                    )
                }
                if (activeTest != null) {
                    ContextCompat.startForegroundService(
                        applicationContext,
                        Intent(applicationContext, MonitorService::class.java).setAction(ACTION_START)
                            .putExtra("testId", activeTest.id).putExtra("interval", activeTest.intervalSec)
                            .putExtra("afterMin", activeTest.trackAfterMin)
                    )
                } else {
                    releaseWakeLock(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
                }
            }
            return START_STICKY
        }
        if (action == ACTION_STOP) {
            job?.cancel(); releaseWakeLock(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY
        }
        if (action == ACTION_BATTERY_START) {
            startBatteryLogging(intent)
            return START_STICKY
        }
        val testId = intent.getLongExtra("testId", -1)
        val interval = intent.getIntExtra("interval", 30).coerceAtLeast(5)
        val afterMin = intent.getIntExtra("afterMin", 0)
        val phase = if (action == ACTION_AFTER) "AFTER" else "DURING"

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Temperature logging", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_ALERT, "High temperature alerts", NotificationManager.IMPORTANCE_HIGH))
        val n = NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentTitle("Test Logger")
            .setContentText(if (phase == "AFTER") "Logging battery temperature after test" else "Logging battery temperature")
            .setOngoing(true).build()
        ServiceCompat.startForeground(this, 1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)

        try {
            val pm = getSystemService(PowerManager::class.java)
            if (wakeLock?.isHeld != true) wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TestLogger:TestSampling").apply {
                setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) { }
        job?.cancel()
        job = scope.launch {
            val dao = Db.get(applicationContext).dao()
            val end = if (phase == "AFTER") System.currentTimeMillis() + afterMin * 60_000L else Long.MAX_VALUE
            while (isActive && System.currentTimeMillis() < end) {
                val b = readBattery(applicationContext)
                makeSample(applicationContext, testId, phase, b)?.let { dao.insertSample(it); checkAlert(nm, it.tempC) }
                delay(interval * 1000L)
            }
            releaseWakeLock(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
        }
        return START_STICKY
    }

    private fun startBatteryLogging(intent: Intent) {
        val runId = intent.getLongExtra("batteryRunId", -1L)
        val intervalMin = intent.getIntExtra("batteryIntervalMinutes", 10).coerceIn(1, 1440)
        val target = intent.getIntExtra("batteryTargetPct", 20).coerceIn(0, 99)
        if (runId < 0) { stopSelf(); return }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "TestLogger monitoring", NotificationManager.IMPORTANCE_LOW))
        ServiceCompat.startForeground(this, 1, NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentTitle("TestLogger battery drain test")
            .setContentText("Sampling every $intervalMin min • stop at $target% • screen may stay off")
            .setOngoing(true).build(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        try {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TestLogger:BatterySampling").apply {
                setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) { }
        job?.cancel()
        job = scope.launch {
            val dao = Db.get(applicationContext).dao()
            while (isActive) {
                val run = dao.batteryRun(runId) ?: break
                if (run.status != "RUNNING") break
                val b = readBattery(applicationContext)
                dao.insertBatterySample(BatterySample(runId = runId, time = System.currentTimeMillis(), batteryPct = b.pct, tempC = b.tempC, charging = b.charging))
                if (b.pct <= target) {
                    dao.updateBatteryRun(run.copy(endTime = System.currentTimeMillis(), endCharging = b.charging, status = "TARGET_REACHED"))
                    nm.notify(3, NotificationCompat.Builder(this@MonitorService, CH_ALERT)
                        .setSmallIcon(android.R.drawable.ic_lock_idle_charging).setContentTitle("Battery test completed")
                        .setContentText("Target reached: ${b.pct}% (target $target%)").setAutoCancel(true).build())
                    break
                }
                delay(intervalMin * 60_000L)
            }
            releaseWakeLock(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
        }
    }

    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) { }
        wakeLock = null
    }

    private fun checkAlert(nm: NotificationManager, temp: Float) {
        val now = System.currentTimeMillis()
        if (!Prefs.alertOn(this) || temp < Prefs.alertLimit(this) || now - lastAlert < 60_000) return
        lastAlert = now
        nm.notify(2, NotificationCompat.Builder(this, CH_ALERT)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("High battery temperature")
            .setContentText("%.1f °C (limit %.1f °C)".format(temp, Prefs.alertLimit(this)))
            .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true).build())
    }

    override fun onDestroy() { releaseWakeLock(); scope.cancel(); super.onDestroy() }
}
