package com.testlogger.app

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Full JSON backup / restore so data can be moved between phones. Import MERGES (skips duplicates). */
object Backup {
    private fun JSONObject.s(k: String) = if (isNull(k)) null else getString(k)
    private fun JSONObject.d(k: String) = if (isNull(k)) null else getDouble(k)
    private fun JSONObject.f(k: String) = if (isNull(k)) null else getDouble(k).toFloat()
    private fun JSONObject.l(k: String) = if (isNull(k)) null else getLong(k)
    private fun JSONObject.i(k: String) = if (isNull(k)) null else getInt(k)

    private fun TestCase.toJson() = JSONObject()
        .put("id", id).put("name", name).put("startTime", startTime).put("endTime", endTime)
        .put("startBattery", startBattery).put("endBattery", endBattery)
        .put("startTempC", startTempC).put("endTempC", endTempC).put("lat", lat).put("lon", lon)
        .put("trackTemp", trackTemp).put("intervalSec", intervalSec).put("trackAfterMin", trackAfterMin)
        .put("weatherPending", weatherPending).put("weatherTempC", weatherTempC)
        .put("weatherHumidity", weatherHumidity).put("weatherWindKmh", weatherWindKmh).put("weatherDesc", weatherDesc)
        .put("result", result).put("notes", notes).put("tags", tags).put("role", role).put("locationName", locationName)
        .put("startCharging", startCharging).put("endCharging", endCharging)

    private fun JSONObject.toTest() = TestCase(
        id = 0, name = getString("name"), startTime = getLong("startTime"), endTime = l("endTime"),
        startBattery = getInt("startBattery"), endBattery = i("endBattery"),
        startTempC = f("startTempC"), endTempC = f("endTempC"), lat = d("lat"), lon = d("lon"),
        trackTemp = optBoolean("trackTemp", true), intervalSec = optInt("intervalSec", 30),
        trackAfterMin = optInt("trackAfterMin", 0), weatherPending = optBoolean("weatherPending", true),
        weatherTempC = d("weatherTempC"), weatherHumidity = d("weatherHumidity"),
        weatherWindKmh = d("weatherWindKmh"), weatherDesc = s("weatherDesc"),
        result = s("result"), notes = s("notes"), tags = s("tags"),
        role = s("role") ?: "DUT", locationName = s("locationName"),
        startCharging = s("startCharging"), endCharging = s("endCharging")
    )

    private fun TempSample.toJson() = JSONObject()
        .put("testId", testId).put("time", time).put("tempC", tempC.toDouble()).put("battery", battery)
        .put("phase", phase).put("charging", charging).put("cpuMhz", cpuMhz).put("memUsedPct", memUsedPct)
        .put("brightPct", brightPct).put("net", net)

    suspend fun export(ctx: Context): File = withContext(Dispatchers.IO) {
        val dao = Db.get(ctx).dao()
        val batteryRuns = JSONArray(dao.batteryRunsOnce().map { r -> JSONObject()
            .put("id", r.id).put("name", r.name).put("startTime", r.startTime).put("endTime", r.endTime)
            .put("startPct", r.startPct).put("targetPct", r.targetPct).put("intervalMinutes", r.intervalMinutes)
            .put("status", r.status).put("startCharging", r.startCharging).put("endCharging", r.endCharging)
            .put("samplingMode", r.samplingMode).put("samplingValue", r.samplingValue)
            .put("samplingUnit", r.samplingUnit).put("lastLoggedPct", r.lastLoggedPct)
            .put("testType", r.testType) })
        val batterySamples = JSONArray(dao.batteryRunsOnce().flatMap { r -> dao.batterySamplesOnce(r.id).map { sm -> JSONObject()
            .put("runId", r.id).put("time", sm.time).put("batteryPct", sm.batteryPct).put("tempC", sm.tempC).put("charging", sm.charging) } })
        val bugs = JSONArray(dao.bugsSnapshot().map { b -> JSONObject().put("title", b.title).put("module", b.module)
            .put("severity", b.severity).put("priority", b.priority).put("steps", b.steps).put("expected", b.expected)
            .put("actual", b.actual).put("status", b.status).put("createdAt", b.createdAt).put("notes", b.notes) })
        val root = JSONObject().put("app", "TestLogger").put("version", 3)
            .put("tests", JSONArray(dao.testsOnce().map { it.toJson() }))
            .put("samples", JSONArray(dao.samplesOnce().map { it.toJson() }))
            .put("templates", JSONArray(dao.templatesOnce().map { it.name }))
            .put("batteryRuns", batteryRuns).put("batterySamples", batterySamples).put("bugs", bugs)
        File(Export.exportsDir(ctx), "TestLogger_backup_${Export.stamp()}.json").also { it.writeText(root.toString()) }
    }

    /** @return number of test cases added */
    suspend fun import(ctx: Context, uri: Uri): Int = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val text = app.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
        val root = JSONObject(text)
        val dao = Db.get(app).dao()
        val existing = dao.testsOnce().map { it.startTime to it.name }.toSet()
        val idMap = mutableMapOf<Long, Long>()
        var added = 0
        root.optJSONArray("tests")?.let { arr ->
            for (k in 0 until arr.length()) {
                val o = arr.getJSONObject(k)
                if ((o.getLong("startTime") to o.getString("name")) in existing) continue
                idMap[o.getLong("id")] = dao.insertTest(o.toTest()); added++
            }
        }
        root.optJSONArray("samples")?.let { arr ->
            for (k in 0 until arr.length()) {
                val o = arr.getJSONObject(k)
                val newId = idMap[o.getLong("testId")] ?: continue
                dao.insertSample(TempSample(testId = newId, time = o.getLong("time"), tempC = o.getDouble("tempC").toFloat(),
                    battery = o.getInt("battery"), phase = o.getString("phase"), charging = o.s("charging"),
                    cpuMhz = o.f("cpuMhz"), memUsedPct = o.i("memUsedPct"), brightPct = o.i("brightPct"), net = o.s("net")))
            }
        }
        val have = dao.templatesOnce().map { it.name }.toSet()
        root.optJSONArray("templates")?.let { arr ->
            for (k in 0 until arr.length()) if (arr.getString(k) !in have) dao.insertTemplate(Template(name = arr.getString(k)))
        }
        val batteryIdMap = mutableMapOf<Long, Long>()
        root.optJSONArray("batteryRuns")?.let { arr ->
            val existingRuns = dao.batteryRunsOnce().map { it.startTime to it.name }.toSet()
            for (k in 0 until arr.length()) {
                val o = arr.getJSONObject(k)
                if ((o.getLong("startTime") to o.getString("name")) in existingRuns) continue
                val legacyInterval = o.optInt("intervalMinutes", 10)
                val newId = dao.insertBatteryRun(BatteryRun(name = o.getString("name"), startTime = o.getLong("startTime"),
                    endTime = o.l("endTime"), startPct = o.getInt("startPct"), targetPct = o.getInt("targetPct"),
                    intervalMinutes = legacyInterval, status = if (o.optString("status", "STOPPED") == "RUNNING") "INTERRUPTED" else o.optString("status", "STOPPED"),
                    startCharging = o.s("startCharging"), endCharging = o.s("endCharging"),
                    samplingMode = o.optString("samplingMode", BatterySamplingMode.TIME),
                    samplingValue = o.optInt("samplingValue", legacyInterval.coerceAtLeast(1)),
                    samplingUnit = o.optString("samplingUnit", BatteryTimeUnit.MINUTES),
                    lastLoggedPct = o.optInt("lastLoggedPct", o.getInt("startPct")),
                    testType = o.optString("testType", BatteryTestType.DISCHARGING)))
                batteryIdMap[o.optLong("id", -1)] = newId
            }
        }
        root.optJSONArray("batterySamples")?.let { arr ->
            for (k in 0 until arr.length()) {
                val o = arr.getJSONObject(k)
                val newId = batteryIdMap[o.optLong("runId", -1)] ?: continue
                dao.insertBatterySample(BatterySample(runId = newId, time = o.getLong("time"), batteryPct = o.getInt("batteryPct"), tempC = o.f("tempC"), charging = o.s("charging")))
            }
        }
        root.optJSONArray("bugs")?.let { arr ->
            for (k in 0 until arr.length()) {
                val o = arr.getJSONObject(k)
                dao.insertBug(BugReport(title = o.getString("title"), module = o.optString("module", "General"),
                    severity = o.optString("severity", "Medium"), priority = o.optString("priority", "Medium"),
                    steps = o.optString("steps", ""), expected = o.optString("expected", ""), actual = o.optString("actual", ""),
                    status = o.optString("status", "Open"), createdAt = o.optLong("createdAt", System.currentTimeMillis()), notes = o.optString("notes", "")))
            }
        }
        Weather.syncPending(app)
        added
    }
}
