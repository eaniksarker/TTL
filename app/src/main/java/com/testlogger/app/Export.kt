package com.testlogger.app

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Dependency-free .xlsx writer (works offline). */
object Xlsx {
    private fun col(i: Int): String { var n = i; var s = ""; do { s = "${'A' + n % 26}$s"; n = n / 26 - 1 } while (n >= 0); return s }
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun sheet(rows: List<List<Any?>>): String {
        val sb = StringBuilder("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
        rows.forEachIndexed { r, row ->
            sb.append("<row r=\"${r + 1}\">")
            row.forEachIndexed { c, v ->
                val ref = "${col(c)}${r + 1}"
                when (v) {
                    null -> {}
                    is Number -> sb.append("<c r=\"$ref\"><v>$v</v></c>")
                    else -> sb.append("<c r=\"$ref\" t=\"inlineStr\"><is><t>${esc(v.toString())}</t></is></c>")
                }
            }
            sb.append("</row>")
        }
        return sb.append("</sheetData></worksheet>").toString()
    }

    fun write(file: File, sheets: List<Pair<String, List<List<Any?>>>>) {
        ZipOutputStream(file.outputStream()).use { z ->
            fun put(name: String, text: String) { z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry() }
            val ct = sheets.indices.joinToString("") { """<Override PartName="/xl/worksheets/sheet${it + 1}.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""" }
            put("[Content_Types].xml", """<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>$ct</Types>""")
            put("_rels/.rels", """<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""")
            val sh = sheets.mapIndexed { i, s -> """<sheet name="${esc(s.first)}" sheetId="${i + 1}" r:id="rId${i + 1}"/>""" }.joinToString("")
            put("xl/workbook.xml", """<?xml version="1.0" encoding="UTF-8"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets>$sh</sheets></workbook>""")
            val rel = sheets.indices.joinToString("") { """<Relationship Id="rId${it + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${it + 1}.xml"/>""" }
            put("xl/_rels/workbook.xml.rels", """<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">$rel</Relationships>""")
            sheets.forEachIndexed { i, s -> put("xl/worksheets/sheet${i + 1}.xml", sheet(s.second)) }
        }
    }
}

object Export {
    private val fmt get() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())

    fun exportsDir(ctx: Context) = File(ctx.cacheDir, "exports").apply { mkdirs() }

    fun shareFile(ctx: Context, file: File, mime: String, title: String = "Share") {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(send, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }


    fun shareCsv(ctx: Context, tests: List<TestCase>, allSamples: List<TempSample>) {
        val ids = tests.map { it.id }.toSet()
        val samples = allSamples.filter { it.testId in ids }
        val names = tests.associate { it.id to it.name }
        fun c(v: Any?) = "\"${(v?.toString() ?: "").replace("\"", "\"\"")}\""
        val file = File(exportsDir(ctx), "TestLog_${stamp()}.csv")
        file.writeText(buildString {
            appendLine("Test ID,Test case,Device role,Test location,Result,Legacy tags,Start,End,Start battery %,End battery %,Battery drop %,Notes")
            tests.sortedBy { it.startTime }.forEach { t -> appendLine(listOf(t.id, c(t.name), c(t.role), c(t.locationName), c(t.result), c(t.tags), c(fmt.format(Date(t.startTime))), c(t.endTime?.let { fmt.format(Date(it)) }), t.startBattery, t.endBattery ?: "", t.endBattery?.let { t.startBattery-it } ?: "", c(t.notes)).joinToString(",")) }
            appendLine()
            appendLine("Test ID,Test case,Timestamp,Phase,Battery %,Temperature C,Charging,CPU MHz,Memory %,Brightness %,Network")
            samples.forEach { sm -> appendLine(listOf(sm.testId, c(names[sm.testId]), c(fmt.format(Date(sm.time))), c(sm.phase), sm.battery, sm.tempC, c(sm.charging), sm.cpuMhz, sm.memUsedPct, sm.brightPct, c(sm.net)).joinToString(",")) }
        })
        shareFile(ctx, file, "text/csv", "Export test log CSV")
    }

    fun shareXlsx(ctx: Context, tests: List<TestCase>, allSamples: List<TempSample>) {
        val ids = tests.map { it.id }.toSet()
        val samples = allSamples.filter { it.testId in ids }
        val file = File(exportsDir(ctx), "TestLog_${stamp()}.xlsx")
        val names = tests.associate { it.id to it.name }

        val head1 = listOf("ID", "Test case", "App Name/Feature", "Device role", "Test location", "Result", "Legacy tags", "Notes", "Start", "End", "Duration (min)",
            "Start battery %", "End battery %", "Battery drop %", "Start charging", "End charging",
            "Start batt temp °C", "End batt temp °C", "Peak batt temp °C", "Avg CPU MHz", "Avg memory used %",
            "Avg brightness %", "Latitude", "Longitude", "Weather", "Weather temp °C", "Humidity %", "Wind km/h", "Weather status")
        val rows1 = mutableListOf<List<Any?>>(head1)
        tests.sortedBy { it.startTime }.forEach { t ->
            val s = samples.filter { it.testId == t.id }
            fun avg(v: List<Double>) = v.takeIf { it.isNotEmpty() }?.average()?.let { Math.round(it * 10) / 10.0 }
            rows1.add(listOf(t.id, t.name, t.appName, t.role, t.locationName, t.result, t.tags, t.notes, fmt.format(Date(t.startTime)),
                t.endTime?.let { fmt.format(Date(it)) },
                t.endTime?.let { Math.round((it - t.startTime) / 600.0) / 100.0 },
                t.startBattery, t.endBattery, t.endBattery?.let { t.startBattery - it },
                t.startCharging, t.endCharging, t.startTempC, t.endTempC, s.maxOfOrNull { it.tempC },
                avg(s.mapNotNull { it.cpuMhz?.toDouble() }), avg(s.mapNotNull { it.memUsedPct?.toDouble() }),
                avg(s.mapNotNull { it.brightPct?.toDouble() }), t.lat, t.lon,
                t.weatherDesc, t.weatherTempC, t.weatherHumidity, t.weatherWindKmh,
                if (t.weatherPending) "Pending (offline / no location)" else "OK"))
        }
        val rows2 = mutableListOf<List<Any?>>(listOf("Test ID", "Test case", "Time", "Phase", "Battery temp °C",
            "Battery %", "Charging", "CPU MHz", "Memory used %", "Brightness %", "Network"))
        samples.forEach { rows2.add(listOf(it.testId, names[it.testId], fmt.format(Date(it.time)), it.phase, it.tempC,
            it.battery, it.charging, it.cpuMhz, it.memUsedPct, it.brightPct, it.net)) }

        // Attachments are saved separately in Documents/TTL/<test case name>/ and are intentionally not embedded in Excel.
        Xlsx.write(file, listOf("Test cases" to rows1, "Samples" to rows2))
        shareFile(ctx, file, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "Export test log")
    }
}
