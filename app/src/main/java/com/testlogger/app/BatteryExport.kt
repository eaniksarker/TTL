package com.testlogger.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object BatteryExport {
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

    private fun testTypeLabel(run: BatteryRun): String =
        if (run.isChargingTest()) "Charging Test" else "Discharging Test"

    private fun filePrefix(run: BatteryRun): String =
        if (run.isChargingTest()) "BatteryCharging" else "BatteryDischarging"

    private fun progressText(run: BatteryRun, summary: BatteryRunSummary): String {
        val changeStr = if (run.isChargingTest()) {
            "+${summary.deltaPct}% gained"
        } else {
            "-${summary.deltaPct}% drained"
        }
        return "${summary.startPct}% -> ${summary.endPct}% ($changeStr)"
    }

    private fun paceText(summary: BatteryRunSummary): String =
        summary.paceMinPerPct?.let { String.format(Locale.US, "%.2f min / 1%%", it) } ?: "–"

    private fun tempText(tempC: Float?): String =
        tempC?.let { String.format(Locale.US, "%.1f °C", it) } ?: "–"

    private fun runRows(r: BatteryRun, samples: List<BatterySample>): List<List<Any?>> = buildList {
        val summary = computeBatteryRunSummary(r, samples)
        val isCharging = r.isChargingTest()
        add(listOf("Battery ${testTypeLabel(r)}", r.name))
        add(listOf("Test type", testTypeLabel(r)))
        add(listOf("Run ID", r.id))
        add(listOf("Status", r.status))
        add(listOf("Start time", fmt.format(Date(r.startTime))))
        add(listOf("End time", r.endTime?.let { fmt.format(Date(it)) } ?: "Running"))
        add(listOf("Progress", progressText(r, summary)))
        add(listOf("Start battery %", summary.startPct))
        add(listOf("End battery %", summary.endPct))
        add(listOf("Target battery %", r.targetPct))
        add(listOf(if (isCharging) "Total gained %" else "Total drained %", summary.deltaPct))
        add(listOf("Total time taken", summary.durationFormatted))
        add(listOf("Average pace (min / 1%)", paceText(summary)))
        add(listOf("Average battery temp °C", summary.avgTempC?.let { String.format(Locale.US, "%.1f", it) } ?: ""))
        add(listOf("Peak battery temp °C", summary.peakTempC?.let { String.format(Locale.US, "%.1f", it) } ?: ""))
        add(listOf("Sampling mode", r.samplingSummary()))
        add(listOf("Samples collected", summary.sampleCount))
        add(emptyList())
        add(listOf("Timestamp", "Elapsed", "Battery %", "Battery temperature °C", "Charging"))
        samples.forEach {
            add(
                listOf(
                    fmt.format(Date(it.time)),
                    formatDurationHms((it.time - r.startTime).coerceAtLeast(0L)),
                    it.batteryPct,
                    it.tempC,
                    it.charging
                )
            )
        }
    }

    fun shareXlsx(ctx: Context, run: BatteryRun, samples: List<BatterySample>) {
        val file = File(Export.exportsDir(ctx), "${filePrefix(run)}_${Export.stamp()}_run${run.id}.xlsx")
        val sheetName = if (run.isChargingTest()) "Battery charging" else "Battery discharging"
        Xlsx.write(file, listOf(sheetName to runRows(run, samples)))
        Export.shareFile(ctx, file, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "Export battery test Excel")
    }

    fun shareCsv(ctx: Context, run: BatteryRun, samples: List<BatterySample>) {
        val summary = computeBatteryRunSummary(run, samples)
        val file = File(Export.exportsDir(ctx), "${filePrefix(run)}_${Export.stamp()}_run${run.id}.csv")
        fun cell(v: Any?) = "\"${(v?.toString() ?: "").replace("\"", "\"\"")}\""
        file.writeText(buildString {
            appendLine("Test Type,${cell(testTypeLabel(run))}")
            appendLine("Run,${cell(run.name)}")
            appendLine("Status,${cell(run.status)}")
            appendLine("Start,${cell(fmt.format(Date(run.startTime)))}")
            appendLine("End,${cell(run.endTime?.let { fmt.format(Date(it)) } ?: "Running")}")
            appendLine("Progress,${cell(progressText(run, summary))}")
            appendLine("Start battery %,${summary.startPct}")
            appendLine("End battery %,${summary.endPct}")
            appendLine("Target battery %,${run.targetPct}")
            appendLine("Total time taken,${cell(summary.durationFormatted)}")
            appendLine("Average pace,${cell(paceText(summary))}")
            appendLine("Average battery temp C,${summary.avgTempC?.let { String.format(Locale.US, "%.1f", it) } ?: ""}")
            appendLine("Peak battery temp C,${summary.peakTempC?.let { String.format(Locale.US, "%.1f", it) } ?: ""}")
            appendLine("Sampling mode,${cell(run.samplingSummary())}")
            appendLine("Samples,${summary.sampleCount}")
            appendLine("Timestamp,Elapsed,Battery %,Battery temperature C,Charging")
            samples.forEach {
                appendLine(
                    listOf(
                        cell(fmt.format(Date(it.time))),
                        cell(formatDurationHms((it.time - run.startTime).coerceAtLeast(0L))),
                        it.batteryPct,
                        it.tempC ?: "",
                        cell(it.charging)
                    ).joinToString(",")
                )
            }
        })
        Export.shareFile(ctx, file, "text/csv", "Export battery test CSV")
    }

    fun sharePdf(ctx: Context, run: BatteryRun, samples: List<BatterySample>) {
        val summary = computeBatteryRunSummary(run, samples)
        val doc = PdfDocument()
        val page = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, 1).create())
        val c: Canvas = page.canvas
        val title = Paint().apply { textSize = 20f; isFakeBoldText = true }
        val head = Paint().apply { textSize = 13f; isFakeBoldText = true }
        val body = Paint().apply { textSize = 10f }
        c.drawText("Battery ${testTypeLabel(run)} Report", 40f, 46f, title)
        var y = 72f
        val leftLines = listOf(
            "Test: ${run.name}",
            "Type: ${testTypeLabel(run)}  |  Status: ${run.status}",
            "Start: ${fmt.format(Date(run.startTime))}",
            "End: ${run.endTime?.let { fmt.format(Date(it)) } ?: "Still running"}",
            "Sampling: ${run.samplingSummary()}  |  Target: ${run.targetPct}%",
            "Progress: ${progressText(run, summary)}",
            "Total Time Taken: ${summary.durationFormatted}  (Pace: ${paceText(summary)})",
            "Avg Battery Temp: ${tempText(summary.avgTempC)}  |  Peak Battery Temp: ${tempText(summary.peakTempC)}  |  Samples: ${summary.sampleCount}"
        )
        leftLines.forEach {
            c.drawText(it, 40f, y, body)
            y += 16f
        }
        y += 8f
        c.drawText("Battery percentage trend", 40f, y, head)
        y += 16f
        val left = 48f; val right = 550f; val top = y; val bottom = y + 150f
        val grid = Paint().apply { color = android.graphics.Color.LTGRAY; strokeWidth = 1f }
        val lineColor = if (run.isChargingTest()) {
            android.graphics.Color.rgb(46, 125, 50)
        } else {
            android.graphics.Color.rgb(25, 118, 210)
        }
        val line = Paint().apply { color = lineColor; strokeWidth = 3f; style = Paint.Style.STROKE }
        c.drawLine(left, top, left, bottom, grid)
        c.drawLine(left, bottom, right, bottom, grid)
        if (samples.isNotEmpty()) {
            val span = (samples.last().time - samples.first().time).coerceAtLeast(1L).toFloat()
            val path = android.graphics.Path()
            samples.forEachIndexed { i, s ->
                val x = left + (s.time - samples.first().time) / span * (right - left)
                val yy = bottom - (s.batteryPct.coerceIn(0, 100) / 100f) * (bottom - top)
                if (i == 0) path.moveTo(x, yy) else path.lineTo(x, yy)
            }
            c.drawPath(path, line)
        }
        y = bottom + 24f
        c.drawText("Sample details (first 26 rows)", 40f, y, head)
        y += 16f
        samples.take(26).forEach { s ->
            if (y > 808) return@forEach
            c.drawText(
                "${fmt.format(Date(s.time))}   ${s.batteryPct}%   ${s.tempC?.let { "%.1f°C".format(Locale.US, it) } ?: "–"}   ${s.charging ?: "–"}",
                40f,
                y,
                body
            )
            y += 14f
        }
        doc.finishPage(page)
        val file = File(Export.exportsDir(ctx), "${filePrefix(run)}_${Export.stamp()}_run${run.id}.pdf")
        file.outputStream().use { doc.writeTo(it) }
        doc.close()
        Export.shareFile(ctx, file, "application/pdf", "Export battery test PDF")
    }
}
