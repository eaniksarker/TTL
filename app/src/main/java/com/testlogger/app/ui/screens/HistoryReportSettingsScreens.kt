package com.testlogger.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.testlogger.app.*
import com.testlogger.app.ui.components.*
import com.testlogger.app.ui.theme.LocalGlassColors
import com.testlogger.app.ui.theme.MonoFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*

private val dfmt get() = SimpleDateFormat("dd MMM yyyy HH:mm", Locale.getDefault())

/** Shared date-range + tag filter used by History, Report and exports. */
object UiFilter {
    var range by mutableIntStateOf(0)      // 0 all, 1 = 7 days, 2 = 30 days
    var tag by mutableStateOf("")
    var query by mutableStateOf("")
}

fun List<TestCase>.filtered(): List<TestCase> {
    val days = when (UiFilter.range) { 1 -> 7; 2 -> 30; else -> 0 }
    val cutoff = if (days == 0) 0L else System.currentTimeMillis() - days * 86_400_000L
    val tg = UiFilter.tag.trim().lowercase()
    val q = UiFilter.query.trim().lowercase()
    return filter {
        it.startTime >= cutoff &&
            (tg.isEmpty() || (it.tags ?: "").lowercase().contains(tg)) &&
            (q.isEmpty() || it.name.lowercase().contains(q) || (it.notes ?: "").lowercase().contains(q))
    }
}

@Composable
fun FilterBar() {
    LiquidGlassCard(contentPadding = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("All", "7 days", "30 days").forEachIndexed { i, l ->
                    LiquidGlassFilterChip(
                        selected = UiFilter.range == i,
                        onClick = { UiFilter.range = i },
                        label = l,
                        modifier = Modifier.testTag("filter_range_$i")
                    )
                }
            }
            LiquidGlassTextField(
                value = UiFilter.query,
                onValueChange = { UiFilter.query = it },
                label = "Search test name / notes",
                leadingIcon = Icons.Outlined.Search,
                modifier = Modifier.testTag("filter_query_input")
            )
            LiquidGlassTextField(
                value = UiFilter.tag,
                onValueChange = { UiFilter.tag = it },
                label = "Filter by tag",
                leadingIcon = Icons.Outlined.Label,
                modifier = Modifier.testTag("filter_tag_input")
            )
        }
    }
}

private fun weatherText(t: TestCase) = when {
    t.weatherPending -> "Weather: pending – will sync when online" + if (t.lat == null) " (no location yet)" else ""
    t.weatherDesc == null && t.weatherTempC == null -> "Weather: unavailable"
    else -> "Weather: ${t.weatherDesc ?: ""} ${format1(t.weatherTempC)}°C, RH ${format1(t.weatherHumidity)}%, wind ${format1(t.weatherWindKmh)} km/h"
}

@Composable
fun HistoryScreen(contentPadding: PaddingValues = PaddingValues()) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val glass = LocalGlassColors.current
    val dao = remember { Db.get(ctx).dao() }
    val tests by dao.tests().collectAsState(emptyList())
    val samples by dao.samplesAll().collectAsState(emptyList())
    var editing by remember { mutableStateOf<TestCase?>(null) }
    val list = tests.filtered()
    val limit = Prefs.alertLimit(ctx)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding() + 14.dp,
            bottom = contentPadding.calculateBottomPadding() + 18.dp,
            start = 16.dp,
            end = 16.dp
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            LiquidGlassSectionHeader(
                title = "Test History",
                subtitle = "${list.size} recorded session(s)",
                icon = Icons.Outlined.History
            )
        }
        item { FilterBar() }
        if (list.isEmpty()) {
            item {
                LiquidGlassCard {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            Icons.Outlined.PlaylistRemove,
                            contentDescription = null,
                            tint = glass.subtleText,
                            modifier = Modifier.size(28.dp)
                        )
                        Column {
                            Text(
                                text = "No test cases match",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                "Adjust your date or tag filters, or start a new test on the Run tab.",
                                style = MaterialTheme.typography.bodySmall,
                                color = glass.subtleText
                            )
                        }
                    }
                }
            }
        }
        items(list, key = { it.id }) { t ->
            val s = samples.filter { it.testId == t.id }
            val peak = s.maxOfOrNull { it.tempC }
            val statusColor = when (t.result) {
                "Pass" -> glass.positive
                "Fail" -> glass.danger
                else -> MaterialTheme.colorScheme.primary
            }
            LiquidGlassCard(
                accentTint = if (t.result == "Fail") glass.danger else null,
                contentPadding = PaddingValues(14.dp),
                modifier = Modifier.testTag("history_card_${t.id}")
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = t.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = if (t.result == "Fail") glass.danger else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.width(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        LiquidGlassStatusPill(text = t.role, color = MaterialTheme.colorScheme.secondary)
                        t.result?.let {
                            LiquidGlassStatusPill(text = it, color = statusColor)
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "${dfmt.format(Date(t.startTime))} → ${t.endTime?.let { dfmt.format(Date(it)) } ?: "running…"}",
                    fontFamily = MonoFontFamily,
                    fontSize = 11.sp,
                    color = glass.subtleText
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val dropText = t.endBattery?.let { " (-${t.startBattery - it}%)" } ?: ""
                    LiquidGlassMetricTile(
                        label = "Battery",
                        value = "${t.startBattery}%→${t.endBattery?.toString() ?: "–"}%$dropText",
                        icon = Icons.Outlined.BatteryStd,
                        accent = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f)
                    )
                    val overLimit = peak != null && peak >= limit
                    LiquidGlassMetricTile(
                        label = if (overLimit) "Peak ⚠" else "Peak Temp",
                        value = "${format1(peak)} °C",
                        icon = Icons.Outlined.Thermostat,
                        accent = if (overLimit) glass.danger else MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "Batt temp: start ${format1(t.startTempC)}°C • end ${format1(t.endTempC)}°C • Charging: ${t.startCharging ?: "–"} → ${t.endCharging ?: "–"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.subtleText
                )
                val cpu = s.mapNotNull { it.cpuMhz?.toDouble() }.avgOrNull()
                val mem = s.mapNotNull { it.memUsedPct?.toDouble() }.avgOrNull()
                val br = s.mapNotNull { it.brightPct?.toDouble() }.avgOrNull()
                if (s.isNotEmpty()) {
                    Text(
                        "Avg CPU ${format1(cpu)} MHz • Mem ${format1(mem)}% • Bright ${format1(br)}% • Net: " +
                            s.mapNotNull { it.net }.distinct().take(3).joinToString(", ").ifBlank { "–" },
                        style = MaterialTheme.typography.bodySmall,
                        color = glass.subtleText
                    )
                }
                Text(
                    "Location: " + if (t.lat != null) "${format1(t.lat)}, ${format1(t.lon)}" else "not available",
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.subtleText
                )
                Text(weatherText(t), style = MaterialTheme.typography.bodySmall, color = glass.subtleText)
                if (!t.locationName.isNullOrBlank()) {
                    Text(
                        "Test location: ${t.locationName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                if (!t.tags.isNullOrBlank()) {
                    Text(
                        "Legacy tags: ${t.tags}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                if (!t.notes.isNullOrBlank()) {
                    Text(
                        "Notes: ${t.notes}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    LiquidGlassTextButton(
                        text = "Edit",
                        icon = Icons.Outlined.Edit,
                        onClick = { editing = t },
                        modifier = Modifier.testTag("edit_test_${t.id}")
                    )
                    LiquidGlassTextButton(
                        text = "Duplicate",
                        icon = Icons.Outlined.ContentCopy,
                        onClick = {
                            scope.launch {
                                dao.insertTest(
                                    t.copy(
                                        id = 0,
                                        name = "${t.name} (copy)",
                                        startTime = System.currentTimeMillis(),
                                        endTime = null,
                                        endBattery = null,
                                        endTempC = null,
                                        result = null,
                                        notes = "",
                                        startBattery = readBattery(ctx).pct,
                                        startTempC = readBattery(ctx).tempC
                                    )
                                )
                            }
                        },
                        modifier = Modifier.testTag("duplicate_test_${t.id}")
                    )
                    LiquidGlassTextButton(
                        text = "Delete",
                        icon = Icons.Outlined.DeleteOutline,
                        contentColor = glass.danger,
                        onClick = { scope.launch { dao.deleteSamples(t.id); dao.deleteTest(t.id) } },
                        modifier = Modifier.testTag("delete_test_${t.id}")
                    )
                }
            }
        }
    }

    editing?.let { e ->
        DetailsDialog(
            title = "Edit: ${e.name}",
            initResult = e.result,
            initNotes = e.notes,
            confirmText = "Save",
            onDismiss = { editing = null }
        ) { r, n ->
            editing = null
            scope.launch { dao.test(e.id)?.let { dao.updateTest(it.copy(result = r, notes = n)) } }
        }
    }
}

@Composable
fun ReportScreen(contentPadding: PaddingValues = PaddingValues()) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val glass = LocalGlassColors.current
    val dao = remember { Db.get(ctx).dao() }
    val tests by dao.tests().collectAsState(emptyList())
    val samples by dao.samplesAll().collectAsState(emptyList())
    val ft = tests.filtered()
    val done = ft.filter { it.endTime != null && it.endBattery != null }.sortedBy { it.startTime }
    val drops = done.map { (it.startBattery - it.endBattery!!).toFloat() }
    val peaks = done.map { t -> samples.filter { it.testId == t.id }.maxOfOrNull { it.tempC } ?: 0f }
    var sel by remember { mutableStateOf<Long?>(null) }
    val selId = sel ?: done.lastOrNull()?.id

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(
                top = contentPadding.calculateTopPadding() + 14.dp,
                bottom = contentPadding.calculateBottomPadding() + 18.dp,
                start = 16.dp,
                end = 16.dp
            ),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        LiquidGlassSectionHeader(
            title = "Overall Report",
            subtitle = "Telemetry analytics & multi-format exports",
            icon = Icons.Outlined.Assessment
        )
        FilterBar()

        // Summary Metric Grid
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            LiquidGlassMetricTile(
                label = "Finished",
                value = "${done.size}",
                icon = Icons.Outlined.DoneAll,
                accent = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f)
            )
            LiquidGlassMetricTile(
                label = "Pass / Fail",
                value = "${done.count { it.result == "Pass" }} / ${done.count { it.result == "Fail" }}",
                icon = Icons.Outlined.CheckCircle,
                accent = glass.positive,
                modifier = Modifier.weight(1f)
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            LiquidGlassMetricTile(
                label = "Avg Drop",
                value = "${format1(drops.map { it.toDouble() }.avgOrNull())}%",
                icon = Icons.Outlined.BatteryAlert,
                accent = glass.chartGreen,
                modifier = Modifier.weight(1f)
            )
            LiquidGlassMetricTile(
                label = "Max Temp",
                value = "${format1(peaks.maxOrNull())} °C",
                icon = Icons.Outlined.Thermostat,
                accent = glass.chartOrange,
                modifier = Modifier.weight(1f)
            )
        }

        LiquidGlassCard {
            Text(
                text = "Battery drop per test (%)",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(10.dp))
            BarChart(drops, glass.chartGreen)
            Spacer(Modifier.height(16.dp))
            Text(
                text = "Peak battery temperature per test (°C)",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(10.dp))
            BarChart(peaks, glass.chartOrange)
            if (done.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "Bar numbers follow start-time order: " + done.mapIndexed { i, t -> "${i + 1}=${t.name}" }.joinToString(", "),
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.subtleText
                )
            }
        }

        LiquidGlassCard {
            Text(
                text = "Temperature timeline",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(8.dp))
            if (done.isNotEmpty()) {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    done.forEach { t ->
                        LiquidGlassFilterChip(
                            selected = selId == t.id,
                            onClick = { sel = t.id },
                            label = t.name
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            LineChart(samples.filter { it.testId == selId })
        }

        LiquidGlassCard {
            LiquidGlassSectionHeader(
                title = "Export Reports",
                subtitle = "Exports include test cases matching the filter above",
                icon = Icons.Outlined.IosShare
            )
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                LiquidGlassPrimaryButton(
                    text = "EXPORT TO EXCEL (.xlsx)",
                    icon = Icons.Outlined.TableChart,
                    enabled = ft.isNotEmpty(),
                    modifier = Modifier.testTag("export_xlsx_button"),
                    onClick = {
                        scope.launch {
                            val s = withContext(Dispatchers.IO) { dao.samplesOnce() }
                            withContext(Dispatchers.IO) { Export.shareXlsx(ctx, ft, s) }
                        }
                    }
                )
                LiquidGlassOutlinedButton(
                    text = "EXPORT TO CSV (.csv)",
                    icon = Icons.Outlined.Description,
                    enabled = ft.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().testTag("export_csv_button"),
                    onClick = {
                        scope.launch {
                            val s = withContext(Dispatchers.IO) { dao.samplesOnce() }
                            withContext(Dispatchers.IO) { Export.shareCsv(ctx, ft, s) }
                        }
                    }
                )
                LiquidGlassOutlinedButton(
                    text = "EXPORT PDF REPORT",
                    icon = Icons.Outlined.PictureAsPdf,
                    enabled = ft.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().testTag("export_pdf_button"),
                    onClick = {
                        scope.launch {
                            val f = withContext(Dispatchers.IO) { PdfReport.build(ctx, ft, dao.samplesOnce()) }
                            Export.shareFile(ctx, f, "application/pdf", "Share PDF report")
                        }
                    }
                )
            }
        }
    }
}

@Composable
fun SettingsScreen(
    darkTheme: Boolean,
    onThemeChange: (Boolean) -> Unit,
    contentPadding: PaddingValues = PaddingValues()
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val glass = LocalGlassColors.current
    var on by remember { mutableStateOf(Prefs.alertOn(ctx)) }
    var lim by remember { mutableStateOf(format1(Prefs.alertLimit(ctx))) }
    var msg by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            msg = try {
                "Imported ${Backup.import(ctx, uri)} new test case(s)"
            } catch (e: Exception) {
                "Import failed: ${e.message}"
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(
                top = contentPadding.calculateTopPadding() + 14.dp,
                bottom = contentPadding.calculateBottomPadding() + 18.dp,
                start = 16.dp,
                end = 16.dp
            ),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        LiquidGlassSectionHeader(
            title = "Settings",
            subtitle = "Appearance, thermal alerts & data backup",
            icon = Icons.Outlined.Tune,
            trailing = { TtlLogoBadge(size = 38.dp) }
        )

        LiquidGlassCard {
            LiquidGlassSectionHeader(
                title = "Appearance",
                icon = if (darkTheme) Icons.Outlined.DarkMode else Icons.Outlined.LightMode
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = if (darkTheme) "Dark liquid glass enabled" else "Light liquid glass enabled",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Adaptive frosted panels with high-contrast typography",
                        style = MaterialTheme.typography.bodySmall,
                        color = glass.subtleText
                    )
                }
                Spacer(Modifier.width(12.dp))
                LiquidGlassSwitch(
                    checked = darkTheme,
                    onCheckedChange = onThemeChange,
                    modifier = Modifier.testTag("dark_theme_switch")
                )
            }
        }

        LiquidGlassCard {
            LiquidGlassSectionHeader(
                title = "High temperature alert",
                icon = Icons.Outlined.Thermostat
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Notify when battery temp is too high",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(12.dp))
                LiquidGlassSwitch(
                    checked = on,
                    onCheckedChange = { on = it; Prefs.setAlertOn(ctx, it) },
                    modifier = Modifier.testTag("temp_alert_switch")
                )
            }
            Spacer(Modifier.height(10.dp))
            LiquidGlassTextField(
                value = lim,
                onValueChange = { v ->
                    lim = v.filter { it.isDigit() || it == '.' }
                    lim.toFloatOrNull()?.let { Prefs.setAlertLimit(ctx, it) }
                },
                label = "Limit (°C)",
                leadingIcon = Icons.Outlined.DeviceThermostat,
                modifier = Modifier.testTag("temp_limit_input")
            )
        }

        LiquidGlassCard {
            LiquidGlassSectionHeader(
                title = "Backup & restore",
                subtitle = "Export everything to one JSON file. Import merges and skips duplicates.",
                icon = Icons.Outlined.CloudSync
            )
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                LiquidGlassPrimaryButton(
                    text = "EXPORT BACKUP (.json)",
                    icon = Icons.Outlined.UploadFile,
                    modifier = Modifier.testTag("export_backup_button"),
                    onClick = {
                        scope.launch {
                            val f = Backup.export(ctx)
                            Export.shareFile(ctx, f, "application/json", "Save backup")
                        }
                    }
                )
                LiquidGlassOutlinedButton(
                    text = "IMPORT BACKUP",
                    icon = Icons.Outlined.Download,
                    modifier = Modifier.fillMaxWidth().testTag("import_backup_button"),
                    onClick = { picker.launch(arrayOf("*/*")) }
                )
                if (msg.isNotEmpty()) {
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        LiquidGlassCard(accentTint = MaterialTheme.colorScheme.primary) {
            LiquidGlassSectionHeader(
                title = "About Developer",
                icon = Icons.Outlined.Badge
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                TtlLogoBadge(size = 64.dp)
                Column(verticalArrangement = Arrangement.spacedBy(3.dp), modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Transsion Test Logger - TTL",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Built by Anik Sarker",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Test use case for Field Test",
                        style = MaterialTheme.typography.bodySmall,
                        color = glass.subtleText
                    )
                    Text(
                        text = "Email: anik.sarker2@transsion.com",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        LiquidGlassCard {
            LiquidGlassSectionHeader(
                title = "Technical Notes",
                icon = Icons.Outlined.Info
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "• CPU is logged as average CPU frequency (MHz); Android 8+ blocks real CPU % for apps, and some phones also block the frequency file.\n" +
                    "• Network type / signal needs the Phone permission; WiFi signal is in dBm, cellular signal is a 0–4 level.\n" +
                    "• Weather needs internet only to fetch; offline tests sync automatically later.",
                style = MaterialTheme.typography.bodySmall,
                color = glass.subtleText
            )
        }
    }
}

@Composable
fun BarChart(values: List<Float>, color: Color) {
    val glass = LocalGlassColors.current
    if (values.isEmpty()) {
        Text("No finished tests yet.", style = MaterialTheme.typography.bodySmall, color = glass.subtleText)
        return
    }
    val mx = values.max().coerceAtLeast(0.1f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(glass.inputFill)
            .border(1.dp, glass.inputBorder, RoundedCornerShape(16.dp))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .height(170.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Bottom
    ) {
        values.forEachIndexed { i, v ->
            Column(
                modifier = Modifier.width(36.dp).fillMaxHeight(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Bottom
            ) {
                Text(format1(v), fontFamily = MonoFontFamily, fontSize = 9.sp, color = glass.subtleText)
                Spacer(Modifier.height(3.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight((v / mx * 0.78f).coerceIn(0.04f, 0.78f))
                        .clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp, bottomStart = 4.dp, bottomEnd = 4.dp))
                        .background(
                            Brush.verticalGradient(
                                listOf(color, color.copy(alpha = 0.55f))
                            )
                        )
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = "${i + 1}",
                    fontFamily = MonoFontFamily,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
fun LineChart(s: List<TempSample>) {
    val glass = LocalGlassColors.current
    if (s.size < 2) {
        Text("Not enough temperature samples yet.", style = MaterialTheme.typography.bodySmall, color = glass.subtleText)
        return
    }
    val minT = s.minOf { it.tempC }
    val maxT = s.maxOf { it.tempC }
    val t0 = s.first().time
    val span = (s.last().time - t0).coerceAtLeast(1)
    val rng = (maxT - minT).coerceAtLeast(0.5f)
    val duringColor = glass.chartBlue
    val afterColor = glass.chartOrange

    Text(
        "Range ${format1(minT)}–${format1(maxT)} °C   (blue = during test, orange = after test)",
        fontFamily = MonoFontFamily,
        fontSize = 11.sp,
        color = glass.subtleText
    )
    Spacer(Modifier.height(8.dp))
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(180.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(glass.inputFill)
            .border(1.dp, glass.inputBorder, RoundedCornerShape(16.dp))
            .padding(vertical = 8.dp)
    ) {
        fun p(x: TempSample) = Offset(
            (x.time - t0).toFloat() / span * size.width,
            size.height - (x.tempC - minT) / rng * size.height * 0.88f - size.height * 0.06f
        )
        val grid = glass.subtleText.copy(alpha = 0.24f)
        for (i in 0..3) {
            val y = size.height * i / 3f
            drawLine(grid, Offset(0f, y), Offset(size.width, y), 1f)
        }
        val fillPath = Path()
        s.forEachIndexed { idx, sample ->
            val pt = p(sample)
            if (idx == 0) {
                fillPath.moveTo(pt.x, size.height)
                fillPath.lineTo(pt.x, pt.y)
            } else {
                fillPath.lineTo(pt.x, pt.y)
            }
            if (idx == s.lastIndex) {
                fillPath.lineTo(pt.x, size.height)
                fillPath.close()
            }
        }
        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(listOf(duringColor.copy(alpha = 0.24f), Color.Transparent))
        )
        for (i in 1 until s.size) {
            val segColor = if (s[i].phase == "AFTER") afterColor else duringColor
            drawLine(segColor, p(s[i - 1]), p(s[i]), strokeWidth = 5f, cap = StrokeCap.Round)
        }
    }
}

@Composable
fun CompareChart(a: List<TempSample>, b: List<TempSample>) {
    val glass = LocalGlassColors.current
    if (a.size < 2 || b.size < 2) {
        Text(
            "Not enough temperature samples to compare.",
            style = MaterialTheme.typography.bodySmall,
            color = glass.subtleText
        )
        return
    }
    val all = a + b
    val minT = all.minOf { it.tempC }
    val maxT = all.maxOf { it.tempC }
    val rng = (maxT - minT).coerceAtLeast(0.5f)
    val span = maxOf(a.last().time - a.first().time, b.last().time - b.first().time).coerceAtLeast(1)
    Text(
        "Temperature vs elapsed time (${format1(minT)}–${format1(maxT)} °C)",
        fontFamily = MonoFontFamily,
        fontSize = 11.sp,
        color = glass.subtleText
    )
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(180.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(glass.inputFill)
            .border(1.dp, glass.inputBorder, RoundedCornerShape(16.dp))
    ) {
        fun drawSeries(s: List<TempSample>, col: Color) {
            val t0 = s.first().time
            fun p(x: TempSample) = Offset(
                (x.time - t0).toFloat() / span * size.width,
                size.height - (x.tempC - minT) / rng * size.height * 0.9f - size.height * 0.05f
            )
            for (i in 1 until s.size) drawLine(col, p(s[i - 1]), p(s[i]), strokeWidth = 4f, cap = StrokeCap.Round)
        }
        drawSeries(a, glass.chartBlue)
        drawSeries(b, glass.chartRed)
    }
}
