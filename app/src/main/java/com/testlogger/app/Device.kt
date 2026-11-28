package com.testlogger.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.CancellationSignal
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

data class Batt(val pct: Int, val tempC: Float?, val charging: String)

/** Parses level, scale, temperature, and charging state from an ACTION_BATTERY_CHANGED intent. */
fun parseBatteryIntent(i: Intent?, ctx: Context? = null): Batt {
    val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
    var pct = if (level >= 0 && scale > 0) Math.round(level * 100f / scale).coerceIn(0, 100) else -1
    if (pct < 0 && ctx != null) {
        val bm = ctx.getSystemService(BatteryManager::class.java)
        val prop = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: Int.MIN_VALUE
        if (prop in 0..100) pct = prop
    }
    val raw = i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
    val plugged = i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
    val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        ?: BatteryManager.BATTERY_STATUS_UNKNOWN
    val charging = when {
        plugged == BatteryManager.BATTERY_PLUGGED_AC -> "Charging (AC)"
        plugged == BatteryManager.BATTERY_PLUGGED_USB -> "Charging (USB)"
        plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Charging (Wireless)"
        plugged != 0 -> "Charging"
        status == BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
        status == BatteryManager.BATTERY_STATUS_FULL -> "Full"
        else -> "Not charging"
    }
    return Batt(pct, if (raw == Int.MIN_VALUE) null else raw / 10f, charging)
}

/** Works fully offline: reads the sticky battery broadcast synchronously with BatteryManager fallback. */
fun readBattery(ctx: Context): Batt =
    parseBatteryIntent(
        ctx.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)),
        ctx.applicationContext
    )

/** Best-effort extra sensors. Anything the phone blocks simply returns null. */
object Sensors {
    /** Average current CPU frequency (MHz). Android 8+ blocks real CPU % for apps, so this is a load proxy. */
    fun cpuMhz(): Float? = try {
        val freqs = File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu\\d+")) }
            ?.mapNotNull { File(it, "cpufreq/scaling_cur_freq").takeIf { f -> f.canRead() }?.readText()?.trim()?.toLongOrNull() }
        if (freqs.isNullOrEmpty()) null else (freqs.average() / 1000.0).toFloat()
    } catch (e: Exception) { null }

    fun memUsedPct(ctx: Context): Int? = try {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        if (mi.totalMem > 0) (100 - mi.availMem * 100 / mi.totalMem).toInt() else null
    } catch (e: Exception) { null }

    fun brightPct(ctx: Context): Int? = try {
        Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS) * 100 / 255
    } catch (e: Exception) { null }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun net(ctx: Context): String = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        when {
            caps == null -> "No network"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                val rssi = try { (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo.rssi } catch (e: Exception) { null }
                "WiFi" + (rssi?.takeIf { it > -127 }?.let { " ${it}dBm" } ?: "")
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                val tm = ctx.getSystemService(TelephonyManager::class.java)
                val gen = try {
                    when (tm.dataNetworkType) {
                        TelephonyManager.NETWORK_TYPE_NR -> "5G"
                        TelephonyManager.NETWORK_TYPE_LTE -> "4G"
                        TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSPAP,
                        TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA,
                        TelephonyManager.NETWORK_TYPE_UMTS -> "3G"
                        TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_EDGE -> "2G"
                        else -> "Cell"
                    }
                } catch (e: Exception) { "Cell" }
                val lvl = try { if (Build.VERSION.SDK_INT >= 28) tm.signalStrength?.level else null } catch (e: Exception) { null }
                gen + (lvl?.let { " L$it/4" } ?: "")
            }
            else -> "Other"
        }
    } catch (e: Exception) { "Unknown" }
}

/** One log row: battery temp + charging + CPU/mem/brightness/network. Null if the phone gives no temperature. */
fun makeSample(ctx: Context, testId: Long, phase: String, b: Batt): TempSample? {
    val t = b.tempC ?: return null
    return TempSample(
        testId = testId, time = System.currentTimeMillis(), tempC = t, battery = b.pct, phase = phase,
        charging = b.charging, cpuMhz = Sensors.cpuMhz(), memUsedPct = Sensors.memUsedPct(ctx),
        brightPct = Sensors.brightPct(ctx), net = Sensors.net(ctx)
    )
}

object Loc {
    @SuppressLint("MissingPermission")
    suspend fun get(ctx: Context): Pair<Double, Double>? {
        val fine = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (fine != PackageManager.PERMISSION_GRANTED && coarse != PackageManager.PERMISSION_GRANTED) return null
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return null
        val providers = lm.getProviders(true).filter { it != LocationManager.PASSIVE_PROVIDER }
        if (Build.VERSION.SDK_INT >= 30) {
            for (p in providers) {
                val l = withTimeoutOrNull(6000) {
                    suspendCancellableCoroutine<Location?> { c ->
                        val cs = CancellationSignal()
                        c.invokeOnCancellation { cs.cancel() }
                        lm.getCurrentLocation(p, cs, ctx.mainExecutor) { c.resume(it) }
                    }
                }
                if (l != null) return l.latitude to l.longitude
            }
        }
        val last = providers.mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
        return last?.let { it.latitude to it.longitude }
    }
}

/** Open-Meteo weather (needs internet only to fetch; queued while offline). */
object Weather {
    fun describe(code: Int) = when (code) {
        0 -> "Clear"; 1, 2 -> "Partly cloudy"; 3 -> "Overcast"; 45, 48 -> "Fog"
        in 51..57 -> "Drizzle"; in 61..67 -> "Rain"; in 71..77 -> "Snow"
        in 80..82 -> "Rain showers"; in 95..99 -> "Thunderstorm"; else -> "Code $code"
    }

    private suspend fun fetch(t: TestCase): TestCase? = withContext(Dispatchers.IO) {
        try {
            val url = "https://api.open-meteo.com/v1/forecast?latitude=${t.lat}&longitude=${t.lon}" +
                "&hourly=temperature_2m,relative_humidity_2m,wind_speed_10m,weather_code" +
                "&past_days=7&forecast_days=1&timeformat=unixtime&timezone=GMT"
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 8000; c.readTimeout = 8000
            val body = c.inputStream.bufferedReader().use { it.readText() }
            val h = JSONObject(body).getJSONObject("hourly")
            val times = h.getJSONArray("time")
            val target = t.startTime / 1000
            var best = 0; var bestDiff = Long.MAX_VALUE
            for (i in 0 until times.length()) {
                val d = Math.abs(times.getLong(i) - target)
                if (d < bestDiff) { bestDiff = d; best = i }
            }
            fun v(k: String): Double? = h.getJSONArray(k).let { if (it.isNull(best)) null else it.getDouble(best) }
            t.copy(
                weatherPending = false,
                weatherTempC = v("temperature_2m"),
                weatherHumidity = v("relative_humidity_2m"),
                weatherWindKmh = v("wind_speed_10m"),
                weatherDesc = v("weather_code")?.let { describe(it.toInt()) }
            )
        } catch (e: Exception) { null }
    }

    suspend fun syncPending(ctx: Context) {
        val dao = Db.get(ctx).dao()
        for (t in dao.pendingWeather()) {
            if (t.lat == null || t.lon == null) continue
            if (System.currentTimeMillis() - t.startTime > 7 * 24 * 3600_000L) {
                dao.updateTest(t.copy(weatherPending = false)); continue
            }
            fetch(t)?.let { dao.updateTest(it) }
        }
    }
}
