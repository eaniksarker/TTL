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
    private fun runRows(r: BatteryRun, samples: List<BatterySample>): List<List<Any?>> = buildList {
        add(listOf("Battery Discharging Test", r.name))
        add(listOf("Run ID", r.id)); add(listOf("Status", r.status))
        add(listOf("Start time", fmt.format(Date(r.startTime))))
        add(listOf("End time", r.endTime?.let { fmt.format(Date(it)) } ?: "Running"))
        add(listOf("Start battery %", r.startPct)); add(listOf("Target battery %", r.targetPct))
        add(listOf("Sampling mode", r.samplingSummary()))
        add(listOf("Total drain %", (r.startPct - (samples.lastOrNull()?.batteryPct ?: r.startPct))))
        add(listOf("Elapsed minutes", ((samples.lastOrNull()?.time ?: r.startTime) - r.startTime).coerceAtLeast(0) / 60000))
        add(emptyList())
        add(listOf("Timestamp", "Elapsed minutes", "Battery %", "Battery temperature °C", "Charging"))
        samples.forEach { add(listOf(fmt.format(Date(it.time)), (it.time - r.startTime) / 60000, it.batteryPct, it.tempC, it.charging)) }
    }

    fun shareXlsx(ctx: Context, run: BatteryRun, samples: List<BatterySample>) {
        val file = File(Export.exportsDir(ctx), "BatteryDischarging_${Export.stamp()}_run${run.id}.xlsx")
        Xlsx.write(file, listOf("Battery discharging" to runRows(run, samples)))
        Export.shareFile(ctx, file, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "Export battery test Excel")
    }

    fun shareCsv(ctx: Context, run: BatteryRun, samples: List<BatterySample>) {
        val file = File(Export.exportsDir(ctx), "BatteryDischarging_${Export.stamp()}_run${run.id}.csv")
        fun cell(v: Any?) = "\"${(v?.toString() ?: "").replace("\"", "\"\"")}\""
        file.writeText(buildString {
            appendLine("Run,${cell(run.name)}")
            appendLine("Status,${cell(run.status)}")
            appendLine("Start,${cell(fmt.format(Date(run.startTime)))}")
            appendLine("Start battery %,${run.startPct}")
            appendLine("Target battery %,${run.targetPct}")
            appendLine("Sampling mode,${cell(run.samplingSummary())}")
            appendLine("Timestamp,Elapsed minutes,Battery %,Battery temperature C,Charging")
            samples.forEach { appendLine(listOf(cell(fmt.format(Date(it.time))), (it.time-run.startTime)/60000, it.batteryPct, it.tempC ?: "", cell(it.charging)).joinToString(",")) }
        })
        Export.shareFile(ctx, file, "text/csv", "Export battery test CSV")
    }

    fun sharePdf(ctx: Context, run: BatteryRun, samples: List<BatterySample>) {
        val doc = PdfDocument()
        val page = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, 1).create())
        val c: Canvas = page.canvas
        val title = Paint().apply { textSize = 21f; isFakeBoldText = true }
        val head = Paint().apply { textSize = 13f; isFakeBoldText = true }
        val body = Paint().apply { textSize = 10f }
        c.drawText("Battery Discharging Test Report", 40f, 48f, title)
        var y = 78f
        listOf("Test: ${run.name}", "Status: ${run.status}", "Start: ${fmt.format(Date(run.startTime))}",
            "End: ${run.endTime?.let { fmt.format(Date(it)) } ?: "Still running"}",
            "Start battery: ${run.startPct}%", "Latest battery: ${samples.lastOrNull()?.batteryPct ?: run.startPct}%",
            "Target: ${run.targetPct}%", "Sampling: ${run.samplingSummary()}",
            "Total drain: ${run.startPct - (samples.lastOrNull()?.batteryPct ?: run.startPct)}%",
            "Elapsed: ${((samples.lastOrNull()?.time ?: run.startTime)-run.startTime).coerceAtLeast(0)/60000} minutes",
            "Samples: ${samples.size}").forEach { c.drawText(it, 40f, y, body); y += 17f }
        y += 10f; c.drawText("Battery percentage trend", 40f, y, head); y += 18f
        val left = 48f; val right = 550f; val top = y; val bottom = y + 160f
        val grid = Paint().apply { color = android.graphics.Color.LTGRAY; strokeWidth = 1f }
        val line = Paint().apply { color = android.graphics.Color.rgb(25, 118, 210); strokeWidth = 3f; style = Paint.Style.STROKE }
        c.drawLine(left, top, left, bottom, grid); c.drawLine(left, bottom, right, bottom, grid)
        if (samples.isNotEmpty()) {
            val span = (samples.last().time - samples.first().time).coerceAtLeast(1L).toFloat()
            val path = android.graphics.Path()
            samples.forEachIndexed { i, s ->
                val x = left + (s.time - samples.first().time) / span * (right-left)
                val yy = bottom - (s.batteryPct.coerceIn(0,100) / 100f) * (bottom-top)
                if (i == 0) path.moveTo(x, yy) else path.lineTo(x, yy)
            }
            c.drawPath(path, line)
        }
        y = bottom + 28f; c.drawText("Sample details (first 28 rows)", 40f, y, head); y += 18f
        samples.take(28).forEach { s ->
            if (y > 805) return@forEach
            c.drawText("${fmt.format(Date(s.time))}   ${s.batteryPct}%   ${s.tempC?.let { "%.1f°C".format(Locale.US, it) } ?: "–"}   ${s.charging ?: "–"}", 40f, y, body); y += 14f
        }
        doc.finishPage(page)
        val file = File(Export.exportsDir(ctx), "BatteryDrain_${Export.stamp()}_run${run.id}.pdf")
        file.outputStream().use { doc.writeTo(it) }; doc.close()
        Export.shareFile(ctx, file, "application/pdf", "Export battery test PDF")
    }
}
