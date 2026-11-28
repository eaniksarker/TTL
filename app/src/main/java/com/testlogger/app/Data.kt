package com.testlogger.app

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity
data class TestCase(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val startTime: Long,
    val appName: String? = null,
    val role: String = "DUT",             // DUT or REF
    val locationName: String? = null,     // manually entered test location
    val endTime: Long? = null,
    val startBattery: Int,
    val endBattery: Int? = null,
    val startTempC: Float? = null,
    val endTempC: Float? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val trackTemp: Boolean = true,
    val intervalSec: Int = 30,
    val trackAfterMin: Int = 0,
    val weatherPending: Boolean = true,
    val weatherTempC: Double? = null,
    val weatherHumidity: Double? = null,
    val weatherWindKmh: Double? = null,
    val weatherDesc: String? = null,
    // v1.1
    val result: String? = null,          // "Pass" / "Fail" / null
    val notes: String? = null,
    val tags: String? = null,            // comma separated
    val startCharging: String? = null,
    val endCharging: String? = null
)

/** phase = "DURING" (test running) or "AFTER" (cool-down tracking after finish) */
@Entity
data class TempSample(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val testId: Long,
    val time: Long,
    val tempC: Float,
    val battery: Int,
    val phase: String,
    // v1.1
    val charging: String? = null,
    val cpuMhz: Float? = null,
    val memUsedPct: Int? = null,
    val brightPct: Int? = null,
    val net: String? = null
)

object BatteryTestType {
    const val DISCHARGING = "DISCHARGING"
    const val CHARGING = "CHARGING"
}

object BatterySamplingMode {
    const val TIME = "TIME"
    const val PERCENT_DROP = "PERCENT_DROP" // Represents % Drop in DISCHARGING mode and % Gain in CHARGING mode
}

object BatteryTimeUnit {
    const val SECONDS = "SECONDS"
    const val MINUTES = "MINUTES"
    const val HOURS = "HOURS"
    const val PERCENT = "PERCENT"
}

@Entity
data class BatteryRun(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val startTime: Long,
    val endTime: Long? = null,
    val startPct: Int,
    val targetPct: Int,
    val intervalMinutes: Int,
    val status: String = "RUNNING", // RUNNING, TARGET_REACHED, STOPPED, INTERRUPTED
    val startCharging: String? = null,
    val endCharging: String? = null,
    val samplingMode: String = BatterySamplingMode.TIME,
    val samplingValue: Int = intervalMinutes,
    val samplingUnit: String = BatteryTimeUnit.MINUTES,
    val lastLoggedPct: Int = startPct,
    val testType: String = BatteryTestType.DISCHARGING
)

fun BatteryRun.isChargingTest(): Boolean = testType == BatteryTestType.CHARGING

fun BatteryRun.intervalSeconds(): Long {
    val v = samplingValue.coerceAtLeast(1).toLong()
    return when (samplingUnit) {
        BatteryTimeUnit.SECONDS -> v
        BatteryTimeUnit.HOURS -> v * 3600L
        else -> v * 60L
    }
}

fun BatteryRun.samplingSummary(): String = when (samplingMode) {
    BatterySamplingMode.PERCENT_DROP -> {
        val verb = if (isChargingTest()) "gain" else "drop"
        "Every ${samplingValue.coerceAtLeast(1)}% $verb"
    }
    else -> {
        val v = samplingValue.coerceAtLeast(1)
        val unitLabel = when (samplingUnit) {
            BatteryTimeUnit.SECONDS -> if (v == 1) "second" else "seconds"
            BatteryTimeUnit.HOURS -> if (v == 1) "hour" else "hours"
            else -> if (v == 1) "minute" else "minutes"
        }
        "Every $v $unitLabel"
    }
}

data class BatteryRunSummary(
    val startPct: Int,
    val endPct: Int,
    val deltaPct: Int,
    val durationMs: Long,
    val durationFormatted: String,
    val avgTempC: Float?,
    val peakTempC: Float?,
    val paceMinPerPct: Double?,
    val sampleCount: Int
)

fun formatDurationHms(durationMs: Long): String {
    val totalSec = durationMs.coerceAtLeast(0L) / 1000L
    return "%02d:%02d:%02d".format(totalSec / 3600L, (totalSec % 3600L) / 60L, totalSec % 60L)
}

fun computeBatteryRunSummary(run: BatteryRun, samples: List<BatterySample>): BatteryRunSummary {
    val endPct = samples.lastOrNull()?.batteryPct ?: run.lastLoggedPct
    val endTime = run.endTime ?: samples.lastOrNull()?.time ?: run.startTime
    val durationMs = (endTime - run.startTime).coerceAtLeast(0L)
    val deltaPct = if (run.isChargingTest()) {
        (endPct - run.startPct).coerceAtLeast(0)
    } else {
        (run.startPct - endPct).coerceAtLeast(0)
    }
    val temps = samples.mapNotNull { it.tempC }
    val avgTempC = if (temps.isNotEmpty()) temps.average().toFloat() else null
    val peakTempC = temps.maxOrNull()
    val paceMinPerPct = if (deltaPct > 0 && durationMs > 0L) {
        (durationMs / 60_000.0) / deltaPct.toDouble()
    } else {
        null
    }
    return BatteryRunSummary(
        startPct = run.startPct,
        endPct = endPct,
        deltaPct = deltaPct,
        durationMs = durationMs,
        durationFormatted = formatDurationHms(durationMs),
        avgTempC = avgTempC,
        peakTempC = peakTempC,
        paceMinPerPct = paceMinPerPct,
        sampleCount = samples.size
    )
}

@Entity(indices = [Index(value = ["runId"])])
data class BatterySample(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val runId: Long,
    val time: Long,
    val batteryPct: Int,
    val tempC: Float? = null,
    val charging: String? = null
)

@Entity
data class BugReport(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val module: String = "General",
    val severity: String = "Medium",
    val priority: String = "Medium",
    val steps: String = "",
    val expected: String = "",
    val actual: String = "",
    val status: String = "Open",
    val createdAt: Long = System.currentTimeMillis(),
    val notes: String = ""
)

@Entity
data class Template(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String
)

@Dao
interface LogDao {
    @Insert suspend fun insertTest(t: TestCase): Long
    @Update suspend fun updateTest(t: TestCase)
    @Insert suspend fun insertSample(s: TempSample)
    @Insert suspend fun insertTemplate(t: Template): Long
    @Insert suspend fun insertBatteryRun(r: BatteryRun): Long
    @Update suspend fun updateBatteryRun(r: BatteryRun)
    @Insert suspend fun insertBatterySample(s: BatterySample)
    @Insert suspend fun insertBug(b: BugReport): Long
    @Update suspend fun updateBug(b: BugReport)
    @Query("SELECT * FROM BatteryRun ORDER BY startTime DESC") fun batteryRuns(): Flow<List<BatteryRun>>
    @Query("SELECT * FROM BatteryRun ORDER BY startTime DESC") suspend fun batteryRunsOnce(): List<BatteryRun>
    @Query("SELECT * FROM BatteryRun WHERE id=:id") suspend fun batteryRun(id: Long): BatteryRun?
    @Query("SELECT * FROM BatteryRun WHERE status='RUNNING' ORDER BY startTime DESC LIMIT 1") suspend fun activeBatteryRun(): BatteryRun?
    @Query("SELECT * FROM BatteryRun WHERE status='RUNNING' ORDER BY startTime DESC LIMIT 1") fun activeBatteryRunFlow(): Flow<BatteryRun?>
    @Query("SELECT * FROM BatterySample WHERE runId=:runId ORDER BY time") fun batterySamples(runId: Long): Flow<List<BatterySample>>
    @Query("SELECT * FROM BatterySample WHERE runId=:runId ORDER BY time") suspend fun batterySamplesOnce(runId: Long): List<BatterySample>
    @Query("SELECT * FROM BugReport ORDER BY createdAt DESC") fun bugs(): Flow<List<BugReport>>
    @Query("SELECT * FROM BugReport ORDER BY createdAt DESC") suspend fun bugsSnapshot(): List<BugReport>
    @Query("DELETE FROM BugReport WHERE id=:id") suspend fun deleteBug(id: Long)
    @Query("DELETE FROM BatterySample WHERE runId=:id") suspend fun deleteBatterySamples(id: Long)
    @Query("DELETE FROM BatterySample") suspend fun deleteAllBatterySamples()
    @Query("DELETE FROM BatteryRun") suspend fun deleteAllBatteryRuns()
    @Query("DELETE FROM BatteryRun WHERE id=:id") suspend fun deleteBatteryRun(id: Long)
    @Query("SELECT * FROM TestCase ORDER BY startTime DESC") fun tests(): Flow<List<TestCase>>
    @Query("SELECT * FROM TestCase ORDER BY startTime") suspend fun testsOnce(): List<TestCase>
    @Query("SELECT * FROM TestCase WHERE id=:id") suspend fun test(id: Long): TestCase?
    @Query("SELECT * FROM TestCase WHERE endTime IS NULL LIMIT 1") fun active(): Flow<TestCase?>
    @Query("SELECT * FROM TempSample ORDER BY testId, time") fun samplesAll(): Flow<List<TempSample>>
    @Query("SELECT * FROM TempSample ORDER BY testId, time") suspend fun samplesOnce(): List<TempSample>
    @Query("SELECT * FROM TestCase WHERE weatherPending=1") suspend fun pendingWeather(): List<TestCase>
    @Query("SELECT * FROM Template ORDER BY name") fun templates(): Flow<List<Template>>
    @Query("SELECT * FROM Template") suspend fun templatesOnce(): List<Template>
    @Query("DELETE FROM Template WHERE name=:name") suspend fun deleteTemplate(name: String)
    @Query("DELETE FROM TestCase WHERE id=:id") suspend fun deleteTest(id: Long)
    @Query("DELETE FROM TempSample WHERE testId=:id") suspend fun deleteSamples(id: Long)
}

@Database(entities = [TestCase::class, TempSample::class, Template::class, BatteryRun::class, BatterySample::class, BugReport::class], version = 7, exportSchema = false)
abstract class AppDb : RoomDatabase() {
    abstract fun dao(): LogDao
}

private val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        listOf("result TEXT", "notes TEXT", "tags TEXT", "startCharging TEXT", "endCharging TEXT")
            .forEach { db.execSQL("ALTER TABLE TestCase ADD COLUMN $it") }
        listOf("charging TEXT", "cpuMhz REAL", "memUsedPct INTEGER", "brightPct INTEGER", "net TEXT")
            .forEach { db.execSQL("ALTER TABLE TempSample ADD COLUMN $it") }
        db.execSQL("CREATE TABLE IF NOT EXISTS Template (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, name TEXT NOT NULL)")
    }
}

private val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS BatteryRun (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, name TEXT NOT NULL, startTime INTEGER NOT NULL, endTime INTEGER, startPct INTEGER NOT NULL, targetPct INTEGER NOT NULL, intervalMinutes INTEGER NOT NULL, status TEXT NOT NULL, startCharging TEXT, endCharging TEXT)")
        db.execSQL("CREATE TABLE IF NOT EXISTS BatterySample (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, runId INTEGER NOT NULL, time INTEGER NOT NULL, batteryPct INTEGER NOT NULL, tempC REAL, charging TEXT)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_BatterySample_runId ON BatterySample(runId)")
        db.execSQL("CREATE TABLE IF NOT EXISTS BugReport (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, title TEXT NOT NULL, module TEXT NOT NULL, severity TEXT NOT NULL, priority TEXT NOT NULL, steps TEXT NOT NULL, expected TEXT NOT NULL, actual TEXT NOT NULL, status TEXT NOT NULL, createdAt INTEGER NOT NULL, notes TEXT NOT NULL)")
    }
}

private val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE TestCase ADD COLUMN appName TEXT")
    }
}

private val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE TestCase ADD COLUMN role TEXT NOT NULL DEFAULT 'DUT'")
        db.execSQL("ALTER TABLE TestCase ADD COLUMN locationName TEXT")
    }
}

private val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE BatteryRun ADD COLUMN samplingMode TEXT NOT NULL DEFAULT 'TIME'")
        db.execSQL("ALTER TABLE BatteryRun ADD COLUMN samplingValue INTEGER NOT NULL DEFAULT 10")
        db.execSQL("ALTER TABLE BatteryRun ADD COLUMN samplingUnit TEXT NOT NULL DEFAULT 'MINUTES'")
        db.execSQL("ALTER TABLE BatteryRun ADD COLUMN lastLoggedPct INTEGER NOT NULL DEFAULT 100")
        db.execSQL("UPDATE BatteryRun SET samplingValue = intervalMinutes, lastLoggedPct = startPct")
    }
}

private val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE BatteryRun ADD COLUMN testType TEXT NOT NULL DEFAULT 'DISCHARGING'")
    }
}

object Db {
    @Volatile private var inst: AppDb? = null
    fun get(ctx: Context): AppDb = inst ?: synchronized(this) {
        inst ?: Room.databaseBuilder(ctx.applicationContext, AppDb::class.java, "testlogger.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
            .build().also { inst = it }
    }
}
