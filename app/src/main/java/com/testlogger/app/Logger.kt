package com.testlogger.app

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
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
    private const val TAG = "BatteryLogger"

    fun start(
        ctx: Context,
        name: String,
        samplingMode: String,
        samplingValue: Int,
        samplingUnit: String,
        targetPct: Int,
        testType: String = BatteryTestType.DISCHARGING
    ) {
        val app = ctx.applicationContext
        BatteryDiagnostics.clearError()
        val defaultName = if (testType == BatteryTestType.CHARGING) "Battery charging test" else "Idle battery discharging"
        val intent = Intent(app, BatterySamplingService::class.java)
            .setAction(BatterySamplingService.ACTION_START)
            .putExtra(BatterySamplingService.EXTRA_NAME, name.ifBlank { defaultName })
            .putExtra(BatterySamplingService.EXTRA_SAMPLING_MODE, samplingMode)
            .putExtra(BatterySamplingService.EXTRA_SAMPLING_VALUE, samplingValue)
            .putExtra(BatterySamplingService.EXTRA_SAMPLING_UNIT, samplingUnit)
            .putExtra(BatterySamplingService.EXTRA_TARGET_PCT, targetPct)
            .putExtra(BatterySamplingService.EXTRA_TEST_TYPE, testType)
        try {
            ContextCompat.startForegroundService(app, intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start BatterySamplingService", e)
            BatteryDiagnostics.reportError("Could not start foreground service: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun resume(ctx: Context, runId: Long) {
        val app = ctx.applicationContext
        BatteryDiagnostics.clearError()
        val intent = Intent(app, BatterySamplingService::class.java)
            .setAction(BatterySamplingService.ACTION_START)
            .putExtra(BatterySamplingService.EXTRA_RUN_ID, runId)
        try {
            ContextCompat.startForegroundService(app, intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resume BatterySamplingService for run=$runId", e)
            BatteryDiagnostics.reportError("Could not resume foreground service: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun stop(ctx: Context) {
        val app = ctx.applicationContext
        val intent = Intent(app, BatterySamplingService::class.java)
            .setAction(BatterySamplingService.ACTION_STOP)
        try {
            ContextCompat.startForegroundService(app, intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to dispatch STOP intent to BatterySamplingService", e)
            BatteryDiagnostics.reportError("Stop failed: ${e.message ?: e.javaClass.simpleName}", app)
        }
    }

    fun notifySettingsChanged(ctx: Context) {
        if (!BatterySamplingService.isServiceAlive) return
        val app = ctx.applicationContext
        val intent = Intent(app, BatterySamplingService::class.java)
            .setAction(BatterySamplingService.ACTION_UPDATE_SETTINGS)
        runCatching { app.startService(intent) }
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
        private const val CH = "monitor"; private const val CH_ALERT = "alerts"
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var lastAlert = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (intent == null) {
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
                        Intent(applicationContext, BatterySamplingService::class.java)
                            .setAction(BatterySamplingService.ACTION_START)
                            .putExtra(BatterySamplingService.EXTRA_RUN_ID, run.id)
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
