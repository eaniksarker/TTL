package com.testlogger.app

import android.content.Context
import android.location.Geocoder
import android.os.Build
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

/** Builds a multi-page PDF (summary, charts, per-test details) fully offline using the platform PdfDocument. */
object PdfReport {
    private const val W = 595
    private const val H = 842
    private const val M = 40f

    private fun f1(v: Number?) = if (v == null) "-" else String.format(Locale.US, "%.1f", v.toDouble())

    fun build(ctx: Context, testsIn: List<TestCase>, allSamples: List<TempSample>): File {
        val tests = testsIn.sortedBy { it.startTime }
        val samples = allSamples.filter { s -> tests.any { it.id == s.testId } }
        val fmt = SimpleDateFormat("dd MMM yyyy HH:mm", Locale.getDefault())
        fun locationName(t: TestCase): String {
            if (!t.locationName.isNullOrBlank()) return t.locationName.trim()
            val lat = t.lat ?: return "Location unavailable"
            val lon = t.lon ?: return "Location unavailable"
            return try {
                val geocoder = Geocoder(ctx, Locale.getDefault())
                @Suppress("DEPRECATION")
                geocoder.getFromLocation(lat, lon, 1)?.firstOrNull()?.let { a ->
                    listOfNotNull(a.featureName, a.subLocality, a.locality, a.adminArea, a.countryName).distinct().joinToString(", ")
                }?.ifBlank { null } ?: "Address lookup unavailable"
            } catch (_: Exception) { "Address lookup unavailable" }
        }
        val doc = PdfDocument()
        var pageNo = 0
        lateinit var page: PdfDocument.Page
        lateinit var c: Canvas
        var y = 0f

        fun paint(size: Float, bold: Boolean = false, color: Int = Color.BLACK) =
            Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; isFakeBoldText = bold; this.color = color }
        val title = paint(22f, true); val head = paint(13f, true); val body = paint(10f); val small = paint(9f, false, Color.DKGRAY)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.LTGRAY }
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 2f }

        fun newPage() {
            if (pageNo > 0) doc.finishPage(page)
            pageNo++
            page = doc.startPage(PdfDocument.PageInfo.Builder(W, H, pageNo).create())
            c = page.canvas; y = M
        }
        fun text(s: String, p: Paint = body, gap: Float = 14f) {
            if (y + gap > H - M) newPage()
            c.drawText(s, M, y + gap - 3f, p); y += gap
        }
        fun para(s: String, p: Paint = body) {
            var cur = ""
            for (w in s.split(" ")) {
                val t = if (cur.isEmpty()) w else "$cur $w"
                if (p.measureText(t) > W - 2 * M) { if (cur.isNotEmpty()) text(cur, p); cur = w } else cur = t
            }
            if (cur.isNotEmpty()) text(cur, p)
        }
        fun bars(label: String, vals: List<Float>, color: Int) {
            text(label, head, 18f)
            val h = 90f
            if (y + h + 24 > H - M) newPage()
            if (vals.isEmpty()) { text("No data", small); return }
            val mx = vals.max().coerceAtLeast(0.1f)
            val slot = minOf(34f, (W - 2 * M) / vals.size)
            fill.color = color
            vals.forEachIndexed { i, v ->
                val x = M + i * slot; val bh = v / mx * h
                c.drawRect(x + 2, y + h - bh, x + slot - 2, y + h, fill)
                c.drawText(f1(v), x + 2, y + h - bh - 2, paint(6f))
                c.drawText("${i + 1}", x + 2, y + h + 10, paint(7f))
            }
            y += h + 20
        }
        fun lineChart(s: List<TempSample>) {
            val h = 80f; val w = W - 2 * M
            if (y + h + 10 > H - M) newPage()
            c.drawRect(M, y, M + w, y + h, stroke)
            val minT = s.minOf { it.tempC }; val rng = (s.maxOf { it.tempC } - minT).coerceAtLeast(0.5f)
            val t0 = s.first().time; val span = (s.last().time - t0).coerceAtLeast(1)
            fun px(x: TempSample) = M + (x.time - t0).toFloat() / span * w
            fun py(x: TempSample) = y + h - ((x.tempC - minT) / rng * h * 0.9f) - h * 0.05f
            for (i in 1 until s.size) {
                line.color = if (s[i].phase == "AFTER") Color.rgb(255, 152, 0) else Color.rgb(25, 118, 210)
                c.drawLine(px(s[i - 1]), py(s[i - 1]), px(s[i]), py(s[i]), line)
            }
            c.drawText("${f1(minT)} - ${f1(minT + rng)} C   (blue = during, orange = after)", M + 4, y + 10, paint(7f, false, Color.DKGRAY))
            y += h + 8
        }

        newPage()
        text("Test Logger Report", title, 28f)
        text("Generated ${fmt.format(Date())}", small)
        y += 6
        val finished = tests.filter { it.endBattery != null }
        val drops = tests.map { t -> t.endBattery?.let { (t.startBattery - it).toFloat() } ?: 0f }
        val peaks = tests.map { t -> samples.filter { it.testId == t.id }.maxOfOrNull { it.tempC } ?: 0f }
        text("Test cases: ${tests.size}   Finished: ${finished.size}   Pass: ${tests.count { it.result == "Pass" }}   Fail: ${tests.count { it.result == "Fail" }}", body)
        text("Average battery drop: ${f1(finished.map { (it.startBattery - it.endBattery!!).toDouble() }.average().takeIf { !it.isNaN() })} %   Max battery temp: ${f1(peaks.maxOrNull())} C", body)
        y += 8
        bars("Battery drop per test (%)", drops, Color.rgb(56, 142, 60))
        bars("Peak battery temperature per test (C)", peaks, Color.rgb(230, 74, 25))
        y += 6
        text("Test details", head, 20f)

        tests.forEachIndexed { i, t ->
            val s = samples.filter { it.testId == t.id }
            if (y + 120 > H - M) newPage()
            text("${i + 1}. ${t.name}" + (t.result?.let { "   [$it]" } ?: ""), head, 18f)
            text("Device role: ${t.role}", small)
            if (!t.appName.isNullOrBlank()) text("App Name/Feature: ${t.appName}", small)
            text("Location: ${locationName(t)}", small)
            text("Latitude: ${t.lat?.let { f1(it) } ?: "-"}   Longitude: ${t.lon?.let { f1(it) } ?: "-"}", small)
            text("${fmt.format(Date(t.startTime))}  ->  ${t.endTime?.let { fmt.format(Date(it)) } ?: "running"}", small)
            text("Battery ${t.startBattery}% -> ${t.endBattery ?: "-"}%" + (t.endBattery?.let { "  (drop ${t.startBattery - it}%)" } ?: "") +
                "   Charging: ${t.startCharging ?: "-"} / ${t.endCharging ?: "-"}")
            text("Battery temp: start ${f1(t.startTempC)}  end ${f1(t.endTempC)}  peak ${f1(s.maxOfOrNull { it.tempC })} C")
            val cpu = s.mapNotNull { it.cpuMhz?.toDouble() }.average().takeIf { !it.isNaN() }
            val mem = s.mapNotNull { it.memUsedPct?.toDouble() }.average().takeIf { !it.isNaN() }
            val br = s.mapNotNull { it.brightPct?.toDouble() }.average().takeIf { !it.isNaN() }
            text("Avg CPU ${f1(cpu)} MHz   Memory ${f1(mem)}%   Brightness ${f1(br)}%   Network: ${s.mapNotNull { it.net }.distinct().take(3).joinToString(", ").ifBlank { "-" }}", small)
            text(if (t.weatherPending) "Weather: pending" else "Weather: ${t.weatherDesc ?: "-"} ${f1(t.weatherTempC)} C, RH ${f1(t.weatherHumidity)}%, wind ${f1(t.weatherWindKmh)} km/h", small)
            if (!t.tags.isNullOrBlank()) text("Legacy tags: ${t.tags}", small)
            if (!t.notes.isNullOrBlank()) para("Notes: ${t.notes}", small)
            if (s.size >= 2) lineChart(s)
            y += 8
        }
        doc.finishPage(page)
        val file = File(Export.exportsDir(ctx), "TestReport_${Export.stamp()}.pdf")
        file.outputStream().use { doc.writeTo(it) }
        doc.close()
        return file
    }
}
