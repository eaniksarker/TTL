package com.testlogger.app.ui.screens

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.filled.*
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
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.testlogger.app.*
import com.testlogger.app.ui.components.*
import com.testlogger.app.ui.theme.LocalGlassColors
import com.testlogger.app.ui.theme.MonoFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

private val dfmt get() = SimpleDateFormat("dd MMM yyyy HH:mm", Locale.getDefault())
internal fun format1(v: Number?) = if (v == null) "–" else String.format(Locale.US, "%.1f", v.toDouble())
internal fun List<Double>.avgOrNull(): Double? = if (isEmpty()) null else average()

@Composable
fun DetailsDialog(
    title: String,
    initResult: String?,
    initNotes: String?,
    confirmText: String,
    onDismiss: () -> Unit,
    onAddAttachment: () -> Unit = {},
    onConfirm: (String?, String?) -> Unit
) {
    var result by remember { mutableStateOf(initResult) }
    var notes by remember { mutableStateOf(initNotes ?: "") }
    val glass = LocalGlassColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = glass.glassElevatedFill,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        iconContentColor = MaterialTheme.colorScheme.primary,
        shape = RoundedCornerShape(26.dp),
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Result:",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    listOf("Pass", "Fail").forEach { r ->
                        LiquidGlassFilterChip(
                            selected = result == r,
                            onClick = { result = if (result == r) null else r },
                            label = r,
                            modifier = Modifier.testTag("result_chip_${r.lowercase()}")
                        )
                    }
                }
                LiquidGlassTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = "Notes",
                    singleLine = false,
                    minLines = 2
                )
                LiquidGlassOutlinedButton(
                    text = "Add attachment (photo / video / screenshot)",
                    icon = Icons.Outlined.AttachFile,
                    onClick = onAddAttachment,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(result, notes.ifBlank { null }) },
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ),
                modifier = Modifier.testTag("dialog_confirm_button")
            ) {
                Text(confirmText)
            }
        },
        dismissButton = {
            LiquidGlassTextButton(
                text = "Cancel",
                onClick = onDismiss,
                contentColor = glass.subtleText
            )
        }
    )
}

/** Sanitized folder name used for public Documents evidence storage. */
private fun safeFolderName(name: String): String = name.trim()
    .replace(Regex("[\\\\/:*?\"<>|]"), "_")
    .replace(Regex("\\s+"), " ")
    .take(80).ifBlank { "Unnamed_Test" }

/** Saves any picked document/photo/video to Documents/TTL/<test case name>/ without broad storage permission. */
private fun saveEvidenceToDocuments(ctx: Context, source: Uri, caseName: String, testId: Long): Boolean {
    val resolver = ctx.contentResolver
    val originalName = runCatching {
        resolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "attachment_${System.currentTimeMillis()}"
    val safeName = originalName.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(120)
    val mime = resolver.getType(source) ?: "application/octet-stream"
    val folder = "TTL/${safeFolderName(caseName)}"
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "${testId}_${System.currentTimeMillis()}_$safeName")
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOCUMENTS}/$folder/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Files.getContentUri("external")
        val dest = resolver.insert(collection, values) ?: return false
        return try {
            val input = resolver.openInputStream(source) ?: throw java.io.IOException("Cannot read selected attachment")
            val output = resolver.openOutputStream(dest, "w") ?: throw java.io.IOException("Cannot write attachment")
            input.use { i -> output.use { o -> i.copyTo(o) } }
            val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(dest, ready, null, null)
            true
        } catch (e: Exception) {
            resolver.delete(dest, null, null)
            false
        }
    }
    val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), folder).apply { mkdirs() }
    return runCatching {
        val dest = File(dir, "${testId}_${System.currentTimeMillis()}_$safeName")
        resolver.openInputStream(source)?.use { input -> dest.outputStream().use { output -> input.copyTo(output) } } ?: return false
        true
    }.getOrDefault(false)
}

@Composable
fun RunScreen(contentPadding: PaddingValues = PaddingValues()) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val glass = LocalGlassColors.current
    val dao = remember { Db.get(ctx).dao() }
    val active by dao.active().collectAsState(null)
    val templates by dao.templates().collectAsState(emptyList())
    var name by remember { mutableStateOf("") }
    var appName by remember { mutableStateOf("") }
    var role by remember { mutableStateOf("DUT") }
    var locationName by remember { mutableStateOf("") }
    var track by remember { mutableStateOf(true) }
    var interval by remember { mutableStateOf("30") }
    var after by remember { mutableStateOf("10") }
    var busy by remember { mutableStateOf(false) }
    var showFinish by remember { mutableStateOf(false) }
    var evidenceMessage by remember { mutableStateOf("") }
    var attachmentTestId by remember { mutableStateOf<Long?>(null) }
    var attachmentTestName by remember { mutableStateOf("") }
    val evidencePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val id = attachmentTestId
        val caseName = attachmentTestName
        if (id != null && uris.isNotEmpty()) {
            var saved = 0
            var failed = 0
            uris.forEach { uri ->
                val ok = runCatching { saveEvidenceToDocuments(ctx, uri, caseName, id) }.getOrDefault(false)
                if (ok) saved++ else failed++
            }
            evidenceMessage = if (failed == 0) "$saved attachment(s) saved to Documents/TTL/${safeFolderName(caseName)}"
            else "$saved saved, $failed failed. Check available storage and try again."
        }
    }
    var batt by remember { mutableStateOf(readBattery(ctx)) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { batt = readBattery(ctx); now = System.currentTimeMillis(); delay(2000) } }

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
        // Brand Header Card
        LiquidGlassCard(contentPadding = PaddingValues(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                TtlLogoBadge(size = 54.dp)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Transsion Test Logger",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        LiquidGlassStatusPill(
                            text = "TTL • FIELD LAB",
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (active != null) {
                            LiquidGlassStatusPill(
                                text = "RECORDING",
                                color = glass.positive,
                                icon = Icons.Filled.FiberManualRecord
                            )
                        }
                    }
                }
            }
        }

        // Live Telemetry Strip
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LiquidGlassMetricTile(
                label = "Battery",
                value = "${batt.pct}%",
                icon = Icons.Outlined.BatteryStd,
                accent = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(0.84f)
            )
            val tempHot = Prefs.alertOn(ctx) && (batt.tempC ?: 0f) >= Prefs.alertLimit(ctx)
            LiquidGlassMetricTile(
                label = "Temp",
                value = "${format1(batt.tempC)} °C",
                icon = Icons.Outlined.Thermostat,
                accent = if (tempHot) glass.danger else MaterialTheme.colorScheme.secondary,
                modifier = Modifier.weight(0.98f)
            )
            LiquidGlassMetricTile(
                label = "Power",
                value = batt.charging,
                icon = Icons.Outlined.Bolt,
                accent = glass.positive,
                useMono = false,
                modifier = Modifier.weight(1.42f)
            )
        }

        if (Prefs.alertOn(ctx) && (batt.tempC ?: 0f) >= Prefs.alertLimit(ctx)) {
            LiquidGlassCard(
                accentTint = glass.danger,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Warning,
                        contentDescription = "High temperature warning",
                        tint = glass.danger
                    )
                    Text(
                        text = "Battery temperature is above your ${format1(Prefs.alertLimit(ctx))} °C limit",
                        style = MaterialTheme.typography.bodyMedium,
                        color = glass.danger,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        val t = active
        if (t == null) {
            if (templates.isNotEmpty()) {
                LiquidGlassCard(contentPadding = PaddingValues(14.dp)) {
                    LiquidGlassSectionHeader(
                        title = "Quick Templates",
                        subtitle = "Tap a preset to populate test case name",
                        icon = Icons.Outlined.Bookmarks
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        templates.forEach { tp ->
                            LiquidGlassAssistChip(
                                onClick = { name = tp.name },
                                label = tp.name,
                                leadingIcon = Icons.Outlined.AutoAwesome
                            )
                        }
                    }
                }
            }

            LiquidGlassCard {
                LiquidGlassSectionHeader(
                    title = "Configure Test Session",
                    subtitle = "Set up parameters before starting capture",
                    icon = Icons.Outlined.Science
                )
                Spacer(Modifier.height(14.dp))
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    LiquidGlassTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = "Test case name",
                        leadingIcon = Icons.Outlined.EditNote,
                        modifier = Modifier.testTag("test_name_input")
                    )
                    LiquidGlassTextField(
                        value = appName,
                        onValueChange = { appName = it },
                        label = "App Name / Feature",
                        leadingIcon = Icons.Outlined.Apps,
                        modifier = Modifier.testTag("app_name_input")
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        LiquidGlassTextButton(
                            text = "Save as template",
                            icon = Icons.Outlined.BookmarkAdd,
                            enabled = name.isNotBlank() && templates.none { it.name == name.trim() },
                            onClick = { scope.launch { dao.insertTemplate(Template(name = name.trim())) } },
                            modifier = Modifier.testTag("save_template_button")
                        )
                        LiquidGlassTextButton(
                            text = "Delete template",
                            icon = Icons.Outlined.BookmarkRemove,
                            enabled = templates.any { it.name == name.trim() },
                            contentColor = glass.danger,
                            onClick = { scope.launch { dao.deleteTemplate(name.trim()) } },
                            modifier = Modifier.testTag("delete_template_button")
                        )
                    }

                    Text("Device role", style = MaterialTheme.typography.labelLarge, color = glass.subtleText)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        listOf("DUT", "REF").forEach { option ->
                            LiquidGlassFilterChip(
                                selected = role == option,
                                onClick = { role = option },
                                label = option,
                                modifier = Modifier.testTag("role_chip_$option")
                            )
                        }
                    }

                    LiquidGlassTextField(
                        value = locationName,
                        onValueChange = { locationName = it },
                        label = "Test Location Name",
                        placeholder = "e.g. Dhaka office, Gazipur outdoor route",
                        leadingIcon = Icons.Outlined.LocationOn,
                        modifier = Modifier.testTag("location_input")
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(glass.inputFill)
                            .border(1.dp, glass.inputBorder, RoundedCornerShape(16.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                Icons.Outlined.Sensors,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "Auto-log battery temperature & sensors",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        LiquidGlassSwitch(
                            checked = track,
                            onCheckedChange = { track = it },
                            modifier = Modifier.testTag("auto_log_switch")
                        )
                    }

                    if (track) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            LiquidGlassTextField(
                                value = interval,
                                onValueChange = { interval = it.filter(Char::isDigit) },
                                label = "Sample (sec, min 5)",
                                leadingIcon = Icons.Outlined.Timer,
                                modifier = Modifier.weight(1f).testTag("sample_interval_input")
                            )
                            LiquidGlassTextField(
                                value = after,
                                onValueChange = { after = it.filter(Char::isDigit) },
                                label = "Post-test (min, 0=off)",
                                leadingIcon = Icons.Outlined.Update,
                                modifier = Modifier.weight(1f).testTag("post_test_input")
                            )
                        }
                    }

                    Spacer(Modifier.height(4.dp))
                    LiquidGlassPrimaryButton(
                        text = "START TEST CASE",
                        icon = Icons.Filled.PlayArrow,
                        enabled = name.isNotBlank() && !busy,
                        modifier = Modifier.testTag("start_test_button"),
                        onClick = {
                            busy = true
                            scope.launch {
                                Logger.start(
                                    ctx,
                                    name.trim(),
                                    appName.trim().ifBlank { null },
                                    role,
                                    locationName.trim().ifBlank { null },
                                    track,
                                    (interval.toIntOrNull() ?: 30).coerceAtLeast(5),
                                    after.toIntOrNull() ?: 0
                                )
                                name = ""
                                appName = ""
                                locationName = ""
                                role = "DUT"
                                busy = false
                            }
                        }
                    )
                }
            }
        } else {
            val sec = (now - t.startTime).coerceAtLeast(0L) / 1000
            LiquidGlassCard(accentTint = MaterialTheme.colorScheme.primary) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LiquidGlassStatusPill(
                        text = "ACTIVE TEST CASE",
                        color = glass.positive,
                        icon = Icons.Filled.FiberManualRecord
                    )
                    LiquidGlassStatusPill(
                        text = t.role,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = t.name,
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Location: ${t.locationName ?: "Not entered"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.subtleText
                )
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    LiquidGlassMetricTile(
                        label = "Elapsed",
                        value = "%02d:%02d:%02d".format(sec / 3600, sec % 3600 / 60, sec % 60),
                        icon = Icons.Outlined.Schedule,
                        accent = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f)
                    )
                    LiquidGlassMetricTile(
                        label = "Battery Flow",
                        value = "${t.startBattery}% → ${batt.pct}%",
                        icon = Icons.Outlined.BatteryChargingFull,
                        accent = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (t.trackTemp) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "Logging every ${t.intervalSec}s" +
                            if (t.trackAfterMin > 0) " (+${t.trackAfterMin} min after finish)" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = glass.subtleText
                    )
                }
            }

            LiquidGlassPrimaryButton(
                text = "FINISH TEST CASE",
                icon = Icons.Filled.Stop,
                enabled = !busy,
                containerColor = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.testTag("finish_test_button"),
                onClick = { showFinish = true }
            )

            if (evidenceMessage.isNotBlank()) {
                LiquidGlassCard(contentPadding = PaddingValues(12.dp)) {
                    Text(
                        text = evidenceMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            if (showFinish) {
                DetailsDialog(
                    title = "Finish: ${t.name}",
                    initResult = t.result,
                    initNotes = t.notes,
                    confirmText = "Finish test",
                    onDismiss = { showFinish = false },
                    onAddAttachment = {
                        attachmentTestId = t.id
                        attachmentTestName = t.name
                        evidencePicker.launch(arrayOf("*/*"))
                    }
                ) { r, n ->
                    showFinish = false
                    busy = true
                    scope.launch {
                        Logger.finish(ctx, t, r, n, null)
                        busy = false
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BatteryDrainScreen(contentPadding: PaddingValues = PaddingValues()) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val glass = LocalGlassColors.current
    val dao = remember { Db.get(ctx).dao() }
    val runs by dao.batteryRuns().collectAsState(emptyList())
    val activeRun by dao.activeBatteryRunFlow().collectAsState(null)
    val diagnostics by BatteryDiagnostics.state.collectAsState()

    var testType by remember { mutableStateOf(BatteryTestType.DISCHARGING) }
    var name by remember { mutableStateOf("Idle battery discharging") }
    var samplingMode by remember { mutableStateOf(BatterySamplingMode.TIME) }
    var timeValueInput by remember { mutableStateOf("10") }
    var timeUnit by remember { mutableStateOf(BatteryTimeUnit.MINUTES) }
    var unitMenuExpanded by remember { mutableStateOf(false) }
    var dropStepInput by remember { mutableStateOf("1") }
    var target by remember { mutableStateOf("20") }
    var selectedId by remember { mutableStateOf<Long?>(null) }
    var beepOnSample by remember { mutableStateOf(Prefs.batteryBeepOn(ctx)) }
    var strictWakeLock by remember { mutableStateOf(Prefs.batteryStrictWakeLock(ctx)) }

    LaunchedEffect(Unit) {
        BatteryDiagnostics.hydrate(ctx)
    }

    // Observe active test's samples independently from any history item the user inspects
    val activeSamplesFlow = remember(activeRun?.id) { activeRun?.let { dao.batterySamples(it.id) } }
    val activeSamples = activeSamplesFlow?.collectAsState(emptyList<BatterySample>())?.value ?: emptyList()

    val selected = runs.firstOrNull { it.id == selectedId } ?: activeRun ?: runs.firstOrNull()
    val samplesFlow = remember(selected?.id) { selected?.let { dao.batterySamples(it.id) } }
    val samples = samplesFlow?.collectAsState(emptyList<BatterySample>())?.value ?: emptyList()

    // Live battery metrics updated immediately via ACTION_BATTERY_CHANGED broadcast
    var current by remember { mutableStateOf(readBattery(ctx)) }
    DisposableEffect(ctx) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                current = parseBatteryIntent(intent, ctx.applicationContext)
            }
        }
        ContextCompat.registerReceiver(
            ctx,
            receiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        onDispose {
            runCatching { ctx.unregisterReceiver(receiver) }
        }
    }

    // Re-check battery optimization exemption, exact alarms, and notification readiness on resume
    var isBatteryOptIgnored by remember { mutableStateOf(BatteryPowerHelper.isIgnoringBatteryOptimizations(ctx)) }
    var canExactAlarms by remember { mutableStateOf(BatteryPowerHelper.canScheduleExactAlarms(ctx)) }
    var notificationsAllowed by remember { mutableStateOf(BatteryPowerHelper.areNotificationsAllowed(ctx)) }
    val notificationPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        notificationsAllowed = granted || BatteryPowerHelper.areNotificationsAllowed(ctx)
        if (!notificationsAllowed) {
            BatteryPowerHelper.openNotificationSettings(ctx)
        }
    }
    DisposableEffect(lifecycleOwner, ctx) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isBatteryOptIgnored = BatteryPowerHelper.isIgnoringBatteryOptimizations(ctx)
                canExactAlarms = BatteryPowerHelper.canScheduleExactAlarms(ctx)
                notificationsAllowed = BatteryPowerHelper.areNotificationsAllowed(ctx)
                current = readBattery(ctx)
                beepOnSample = Prefs.batteryBeepOn(ctx)
                strictWakeLock = Prefs.batteryStrictWakeLock(ctx)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Auto-select the active run so the live chart and table observe it automatically
    LaunchedEffect(activeRun?.id) {
        activeRun?.id?.let { selectedId = it }
    }

    // Live elapsed & countdown clock while a test is actively running
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(activeRun?.id) {
        if (activeRun != null) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1000)
            }
        }
    }

    // Validation & helper summary
    val parsedTimeValue = timeValueInput.toIntOrNull()
    val timeValid = parsedTimeValue != null && parsedTimeValue >= 1
    val totalTimeSeconds = if (timeValid) {
        when (timeUnit) {
            BatteryTimeUnit.SECONDS -> parsedTimeValue!!.toLong()
            BatteryTimeUnit.HOURS -> parsedTimeValue!!.toLong() * 3600L
            else -> parsedTimeValue!!.toLong() * 60L
        }
    } else 0L
    val isSubMinute = samplingMode == BatterySamplingMode.TIME && timeValid && totalTimeSeconds in 1L..59L
    val needsExactAlarm = samplingMode == BatterySamplingMode.TIME && timeValid && totalTimeSeconds >= 60L

    val parsedDropStep = dropStepInput.toIntOrNull()
    val dropValid = parsedDropStep != null && parsedDropStep in 1..50
    val samplingValid = if (samplingMode == BatterySamplingMode.TIME) timeValid else dropValid

    val unitDisplayLabel = when (timeUnit) {
        BatteryTimeUnit.SECONDS -> "Seconds"
        BatteryTimeUnit.HOURS -> "Hours"
        else -> "Minutes"
    }

    val displayedTestType = activeRun?.testType ?: testType
    val isChargingMode = displayedTestType == BatteryTestType.CHARGING

    val ruleSummary = when {
        samplingMode == BatterySamplingMode.TIME && timeValid -> {
            val v = parsedTimeValue!!
            val label = when (timeUnit) {
                BatteryTimeUnit.SECONDS -> if (v == 1) "second" else "seconds"
                BatteryTimeUnit.HOURS -> if (v == 1) "hour" else "hours"
                else -> if (v == 1) "minute" else "minutes"
            }
            "Logs a sample every $v $label"
        }
        samplingMode == BatterySamplingMode.PERCENT_DROP && dropValid -> {
            val verb = if (isChargingMode) "gain" else "drop"
            "Logs a sample on every ${parsedDropStep!!}% battery $verb"
        }
        else -> null
    }

    val targetInt = target.toIntOrNull()
    val targetInRange = if (isChargingMode) {
        targetInt != null && targetInt in 1..100
    } else {
        targetInt != null && targetInt in 0..99
    }
    val targetConditionMet = if (isChargingMode) {
        targetInt != null && current.pct < targetInt
    } else {
        targetInt != null && current.pct > targetInt
    }
    val canStart = targetInRange &&
        targetConditionMet &&
        name.isNotBlank() &&
        samplingValid

    val lowerChargeState = current.charging.lowercase()
    val isChargerPluggedIn = (lowerChargeState.contains("charging") && !lowerChargeState.contains("not charging")) ||
        lowerChargeState.contains("full")

    fun switchTestType(newType: String) {
        if (testType == newType) return
        val wasDefaultDischarging = name.isBlank() || name == "Idle battery discharging"
        val wasDefaultCharging = name.isBlank() || name == "Battery charging test"
        testType = newType
        if (newType == BatteryTestType.CHARGING) {
            if (wasDefaultDischarging) name = "Battery charging test"
            if (target == "20" || target.isBlank()) target = "100"
        } else {
            if (wasDefaultCharging) name = "Idle battery discharging"
            if (target == "100" || target.isBlank()) target = "20"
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
        // Top Card: Battery Test Mode Switcher + Live Status Cards
        LiquidGlassCard {
            LiquidGlassSectionHeader(
                title = if (isChargingMode) "Battery Charging Test" else "Battery Discharging Test",
                subtitle = if (isChargingMode) {
                    "Records battery %, timestamp, temperature & charging state while charging"
                } else {
                    "Records battery %, timestamp, temperature & charging state while discharging"
                },
                icon = if (isChargingMode) Icons.Outlined.BatteryChargingFull else Icons.Outlined.BatterySaver
            )
            Spacer(Modifier.height(12.dp))

            // Clean 2-Option Segmented Toggle: Discharging | Charging
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(glass.inputFill)
                    .border(1.dp, glass.inputBorder, RoundedCornerShape(18.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val dischargeSelected = !isChargingMode
                val dischargeAccent = MaterialTheme.colorScheme.primary
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (dischargeSelected) glass.chipSelectedFill else Color.Transparent)
                        .border(
                            1.dp,
                            if (dischargeSelected) dischargeAccent.copy(alpha = 0.65f) else Color.Transparent,
                            RoundedCornerShape(14.dp)
                        )
                        .clickable(enabled = activeRun == null) { switchTestType(BatteryTestType.DISCHARGING) }
                        .testTag("battery_mode_discharging")
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.BatterySaver,
                        contentDescription = null,
                        tint = if (dischargeSelected) dischargeAccent else glass.subtleText,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "Discharging",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (dischargeSelected) dischargeAccent else MaterialTheme.colorScheme.onSurface
                    )
                }

                val chargeSelected = isChargingMode
                val chargeAccent = glass.positive
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (chargeSelected) chargeAccent.copy(alpha = if (glass.isDark) 0.22f else 0.14f)
                            else Color.Transparent
                        )
                        .border(
                            1.dp,
                            if (chargeSelected) chargeAccent.copy(alpha = 0.65f) else Color.Transparent,
                            RoundedCornerShape(14.dp)
                        )
                        .clickable(enabled = activeRun == null) { switchTestType(BatteryTestType.CHARGING) }
                        .testTag("battery_mode_charging")
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Bolt,
                        contentDescription = null,
                        tint = if (chargeSelected) chargeAccent else glass.subtleText,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "Charging",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (chargeSelected) chargeAccent else MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LiquidGlassMetricTile(
                    label = "Current",
                    value = "${current.pct}%",
                    icon = Icons.Outlined.BatteryStd,
                    accent = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(0.84f)
                )
                LiquidGlassMetricTile(
                    label = "Temp",
                    value = "${format1(current.tempC)} °C",
                    icon = Icons.Outlined.Thermostat,
                    accent = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.weight(0.98f)
                )
                LiquidGlassMetricTile(
                    label = "State",
                    value = current.charging,
                    icon = Icons.Outlined.Power,
                    accent = glass.positive,
                    useMono = false,
                    modifier = Modifier.weight(1.42f)
                )
            }
        }

        if (activeRun == null) {
            if (!isChargingMode && isChargerPluggedIn) {
                LiquidGlassCard(
                    accentTint = glass.danger,
                    contentPadding = PaddingValues(12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Outlined.PowerOff, contentDescription = null, tint = glass.danger)
                        Text(
                            "Device appears to be charging. Disconnect the charger for an accurate discharging test.",
                            color = glass.danger,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            } else if (isChargingMode && !isChargerPluggedIn) {
                LiquidGlassCard(
                    accentTint = glass.warning,
                    contentPadding = PaddingValues(12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Outlined.Power, contentDescription = null, tint = glass.warning)
                        Text(
                            "Connect charger to start charging test",
                            color = glass.warning,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            LiquidGlassCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LiquidGlassTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = "Test name",
                        leadingIcon = Icons.Outlined.Edit,
                        modifier = Modifier.testTag("battery_test_name_input")
                    )

                    Text(
                        text = "Sampling mode",
                        style = MaterialTheme.typography.labelLarge,
                        color = glass.subtleText
                    )

                    // Liquid Glass Dual-Mode Switcher
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(glass.inputFill)
                            .border(1.dp, glass.inputBorder, RoundedCornerShape(18.dp))
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val isTimeMode = samplingMode == BatterySamplingMode.TIME
                        val timeBg = if (isTimeMode) glass.chipSelectedFill else Color.Transparent
                        val timeBorder = if (isTimeMode) MaterialTheme.colorScheme.primary.copy(alpha = 0.65f) else Color.Transparent
                        val timeTint = if (isTimeMode) MaterialTheme.colorScheme.primary else glass.subtleText

                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(14.dp))
                                .background(timeBg)
                                .border(1.dp, timeBorder, RoundedCornerShape(14.dp))
                                .clickable { samplingMode = BatterySamplingMode.TIME }
                                .testTag("sampling_mode_time")
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Schedule,
                                contentDescription = null,
                                tint = timeTint,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Time Interval",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (isTimeMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            )
                        }

                        val isDropMode = samplingMode == BatterySamplingMode.PERCENT_DROP
                        val dropBg = if (isDropMode) glass.chipSelectedFill else Color.Transparent
                        val dropBorder = if (isDropMode) MaterialTheme.colorScheme.primary.copy(alpha = 0.65f) else Color.Transparent
                        val dropTint = if (isDropMode) MaterialTheme.colorScheme.primary else glass.subtleText

                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(14.dp))
                                .background(dropBg)
                                .border(1.dp, dropBorder, RoundedCornerShape(14.dp))
                                .clickable { samplingMode = BatterySamplingMode.PERCENT_DROP }
                                .testTag("sampling_mode_drop")
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (isChargingMode) Icons.Outlined.TrendingUp else Icons.Outlined.TrendingDown,
                                contentDescription = null,
                                tint = dropTint,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (isChargingMode) "% Gain" else "% Drop",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (isDropMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    if (samplingMode == BatterySamplingMode.TIME) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            LiquidGlassTextField(
                                value = timeValueInput,
                                onValueChange = { timeValueInput = it.filter(Char::isDigit).take(5) },
                                label = "Interval",
                                placeholder = "e.g. 10",
                                isError = !timeValid,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("time_interval_input")
                            )

                            ExposedDropdownMenuBox(
                                expanded = unitMenuExpanded,
                                onExpandedChange = { unitMenuExpanded = it },
                                modifier = Modifier.weight(1.1f)
                            ) {
                                OutlinedTextField(
                                    value = unitDisplayLabel,
                                    onValueChange = {},
                                    readOnly = true,
                                    label = { Text("Unit") },
                                    trailingIcon = {
                                        ExposedDropdownMenuDefaults.TrailingIcon(expanded = unitMenuExpanded)
                                    },
                                    singleLine = true,
                                    shape = RoundedCornerShape(16.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedTextColor = MaterialTheme.colorScheme.onSurface,
                                        unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
                                        focusedContainerColor = glass.inputFill,
                                        unfocusedContainerColor = glass.inputFill,
                                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                                        unfocusedBorderColor = glass.inputBorder,
                                        focusedLabelColor = MaterialTheme.colorScheme.primary,
                                        unfocusedLabelColor = glass.subtleText,
                                        focusedTrailingIconColor = MaterialTheme.colorScheme.primary,
                                        unfocusedTrailingIconColor = glass.subtleText
                                    ),
                                    modifier = Modifier
                                        .menuAnchor()
                                        .fillMaxWidth()
                                        .testTag("time_unit_dropdown")
                                )
                                ExposedDropdownMenu(
                                    expanded = unitMenuExpanded,
                                    onDismissRequest = { unitMenuExpanded = false },
                                    modifier = Modifier.background(glass.glassElevatedFill)
                                ) {
                                    listOf(
                                        BatteryTimeUnit.SECONDS to "Seconds",
                                        BatteryTimeUnit.MINUTES to "Minutes",
                                        BatteryTimeUnit.HOURS to "Hours"
                                    ).forEach { (unitKey, unitTitle) ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = unitTitle,
                                                    color = if (timeUnit == unitKey) {
                                                        MaterialTheme.colorScheme.primary
                                                    } else {
                                                        MaterialTheme.colorScheme.onSurface
                                                    },
                                                    fontWeight = if (timeUnit == unitKey) FontWeight.SemiBold else FontWeight.Normal
                                                )
                                            },
                                            onClick = {
                                                timeUnit = unitKey
                                                unitMenuExpanded = false
                                            },
                                            modifier = Modifier.testTag("unit_option_${unitKey.lowercase()}")
                                        )
                                    }
                                }
                            }
                        }

                        if (!timeValid) {
                            Text(
                                text = "Enter a positive integer (minimum 1 second).",
                                style = MaterialTheme.typography.bodySmall,
                                color = glass.danger
                            )
                        } else if (isSubMinute) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Info,
                                    contentDescription = null,
                                    tint = glass.warning,
                                    modifier = Modifier.size(15.dp)
                                )
                                Text(
                                    text = "Sub-minute intervals hold a wake lock and prevent deep CPU sleep.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = glass.warning
                                )
                            }
                        } else if (needsExactAlarm && !canExactAlarms) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(glass.warning.copy(alpha = 0.12f))
                                    .border(1.dp, glass.warning.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "Allow Exact Alarms for accurate Doze wakeups.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                                LiquidGlassTextButton(
                                    text = "Allow",
                                    contentColor = glass.warning,
                                    onClick = { BatteryPowerHelper.openExactAlarmSettings(ctx) },
                                    modifier = Modifier.testTag("allow_exact_alarm_button")
                                )
                            }
                        }
                    } else {
                        LiquidGlassTextField(
                            value = dropStepInput,
                            onValueChange = { dropStepInput = it.filter(Char::isDigit).take(2) },
                            label = if (isChargingMode) "Battery gain step (%)" else "Battery drop step (%)",
                            placeholder = "1–50",
                            leadingIcon = if (isChargingMode) Icons.Outlined.TrendingUp else Icons.Outlined.TrendingDown,
                            isError = !dropValid,
                            supportingText = if (!dropValid) "Enter a whole number between 1 and 50" else null,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.testTag("drop_step_input")
                        )
                    }

                    // Dynamic active-rule helper summary line
                    if (ruleSummary != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = if (glass.isDark) 0.14f else 0.08f))
                                .border(
                                    1.dp,
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.28f),
                                    RoundedCornerShape(14.dp)
                                )
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = ruleSummary,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.testTag("sampling_rule_summary")
                            )
                        }
                    }

                    LiquidGlassTextField(
                        value = target,
                        onValueChange = { target = it.filter(Char::isDigit).take(3) },
                        label = "Stop when battery reaches (%)",
                        supportingText = if (isChargingMode) {
                            "Enter 1–100; test stops automatically at or above this level"
                        } else {
                            "Enter 0–99; test stops automatically at or below this level"
                        },
                        leadingIcon = Icons.Outlined.Flag,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.testTag("battery_target_input")
                    )

                    StrictWakeLockToggleRow(
                        enabled = strictWakeLock,
                        onCheckedChange = { checked ->
                            strictWakeLock = checked
                            Prefs.setBatteryStrictWakeLock(ctx, checked)
                            BatteryLogger.notifySettingsChanged(ctx)
                        }
                    )

                    SampleBeepToggleRow(
                        enabled = beepOnSample,
                        onCheckedChange = { checked ->
                            beepOnSample = checked
                            Prefs.setBatteryBeepOn(ctx, checked)
                        }
                    )

                    PreTestReadinessBanner(
                        batteryOptExempt = isBatteryOptIgnored,
                        exactAlarmsAllowed = canExactAlarms,
                        notificationsAllowed = notificationsAllowed,
                        onFixBatteryOpt = { BatteryPowerHelper.openBatteryOptimizationSettings(ctx) },
                        onFixExactAlarms = { BatteryPowerHelper.openExactAlarmSettings(ctx) },
                        onFixNotifications = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                BatteryPowerHelper.openNotificationSettings(ctx)
                            }
                        }
                    )

                    LiquidGlassPrimaryButton(
                        text = if (isChargingMode) "START SCREEN-OFF CHARGING TEST" else "START SCREEN-OFF DISCHARGING TEST",
                        icon = Icons.Filled.PlayArrow,
                        enabled = canStart,
                        modifier = Modifier.testTag("start_battery_test_button"),
                        onClick = {
                            val t = targetInt ?: return@LiquidGlassPrimaryButton
                            val sVal = if (samplingMode == BatterySamplingMode.TIME) {
                                parsedTimeValue ?: return@LiquidGlassPrimaryButton
                            } else {
                                parsedDropStep ?: return@LiquidGlassPrimaryButton
                            }
                            val sUnit = if (samplingMode == BatterySamplingMode.TIME) timeUnit else BatteryTimeUnit.PERCENT
                            BatteryLogger.start(ctx, name, samplingMode, sVal, sUnit, t, testType)
                        }
                    )

                    if (targetInt != null && !targetConditionMet) {
                        Text(
                            text = if (isChargingMode) {
                                "Current battery is already at or above the selected target."
                            } else {
                                "Current battery is already at or below the selected target."
                            },
                            color = glass.danger,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }

                    diagnostics.errorMessage?.let { errMsg ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(glass.danger.copy(alpha = 0.14f))
                                .border(1.dp, glass.danger.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                                .testTag("battery_start_error_banner"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ErrorOutline,
                                contentDescription = "Error",
                                tint = glass.danger,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = errMsg,
                                style = MaterialTheme.typography.bodySmall,
                                color = glass.danger,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    if (diagnostics.eventLogs.isNotEmpty()) {
                        ExpandableDiagnosticLogPanel(
                            logs = diagnostics.eventLogs,
                            onClear = { BatteryDiagnostics.clearLogs(ctx) }
                        )
                    }
                }
            }
        } else {
            val active = activeRun!!
            val elapsedSec = ((nowMs - active.startTime).coerceAtLeast(0L)) / 1000L
            val elapsedFormatted = "%02d:%02d:%02d".format(elapsedSec / 3600, (elapsedSec % 3600) / 60, elapsedSec % 60)
            val hmsFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
            val lastSampleTime = activeSamples.lastOrNull()?.time ?: diagnostics.lastSampleTimeMs
            val lastSampleTimeText = lastSampleTime?.let { hmsFmt.format(Date(it)) } ?: "Pending…"
            val nextScheduledText = if (active.samplingMode == BatterySamplingMode.TIME) {
                val nextWall = diagnostics.nextScheduledTimeMs
                    ?: lastSampleTime?.plus(active.intervalSeconds() * 1000L)
                if (nextWall != null) {
                    val remSec = ((nextWall - nowMs) / 1000L).coerceAtLeast(0L)
                    val countdown = when {
                        remSec <= 0L -> "due now"
                        remSec < 60L -> "in ${remSec}s"
                        remSec < 3600L -> "in ${remSec / 60}m ${remSec % 60}s"
                        else -> "in ${remSec / 3600}h ${(remSec % 3600) / 60}m"
                    }
                    "${hmsFmt.format(Date(nextWall))} ($countdown)"
                } else {
                    "Scheduling…"
                }
            } else if (active.isChargingTest()) {
                val nextTriggerPct = (active.lastLoggedPct + active.samplingValue.coerceAtLeast(1))
                    .coerceAtMost(active.targetPct)
                "At ≥ $nextTriggerPct% (next ${active.samplingValue}% gain)"
            } else {
                val nextTriggerPct = (active.lastLoggedPct - active.samplingValue.coerceAtLeast(1))
                    .coerceAtLeast(active.targetPct)
                "At ≤ $nextTriggerPct% (next ${active.samplingValue}% drop)"
            }
            val serviceStatusColor = when {
                diagnostics.errorMessage != null -> glass.danger
                diagnostics.serviceRunning -> glass.positive
                else -> glass.warning
            }
            val serviceStatusText = when {
                diagnostics.errorMessage != null -> diagnostics.statusLabel
                diagnostics.serviceRunning -> "Running (Foreground)"
                else -> diagnostics.statusLabel
            }

            LiquidGlassCard(accentTint = if (active.isChargingTest()) glass.positive else MaterialTheme.colorScheme.primary) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LiquidGlassStatusPill(
                        text = if (active.isChargingTest()) "CHARGING" else "DISCHARGING",
                        color = if (active.isChargingTest()) glass.positive else MaterialTheme.colorScheme.primary,
                        icon = Icons.Filled.FiberManualRecord
                    )
                    LiquidGlassStatusPill(
                        text = active.samplingSummary(),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = active.name,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Start ${active.startPct}%  →  Current ${current.pct}%  →  Target ${active.targetPct}%",
                    fontFamily = MonoFontFamily,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Elapsed: $elapsedFormatted • Last logged: ${active.lastLoggedPct}%",
                    fontFamily = MonoFontFamily,
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.subtleText
                )

                // On-Screen Diagnostic Status Bar
                Spacer(Modifier.height(12.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(glass.inputFill)
                        .border(1.dp, glass.inputBorder, RoundedCornerShape(16.dp))
                        .padding(12.dp)
                        .testTag("battery_diagnostic_status_bar"),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.MonitorHeart,
                                contentDescription = "Service diagnostics",
                                tint = serviceStatusColor,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "Live Diagnostics",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        LiquidGlassStatusPill(
                            text = serviceStatusText,
                            color = serviceStatusColor,
                            icon = if (diagnostics.serviceRunning) Icons.Filled.FiberManualRecord else Icons.Outlined.Sync
                        )
                    }

                    HorizontalDivider(color = glass.inputBorder.copy(alpha = 0.6f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Samples Collected",
                                style = MaterialTheme.typography.labelSmall,
                                color = glass.subtleText
                            )
                            Text(
                                text = "${activeSamples.size}",
                                fontFamily = MonoFontFamily,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.testTag("diag_samples_collected")
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Last Sample Time",
                                style = MaterialTheme.typography.labelSmall,
                                color = glass.subtleText
                            )
                            Text(
                                text = lastSampleTimeText,
                                fontFamily = MonoFontFamily,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.testTag("diag_last_sample_time")
                            )
                        }
                    }

                    Column {
                        Text(
                            text = "Next Scheduled Sample",
                            style = MaterialTheme.typography.labelSmall,
                            color = glass.subtleText
                        )
                        Text(
                            text = nextScheduledText,
                            fontFamily = MonoFontFamily,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.testTag("diag_next_sample_time")
                        )
                    }

                    diagnostics.warningMessage?.let { warn ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(glass.warning.copy(alpha = 0.14f))
                                .border(1.dp, glass.warning.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.WarningAmber,
                                contentDescription = "Warning",
                                tint = glass.warning,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = warn,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            if (diagnostics.usingFallbackAlarm) {
                                LiquidGlassTextButton(
                                    text = "Allow",
                                    contentColor = glass.warning,
                                    onClick = { BatteryPowerHelper.openExactAlarmSettings(ctx) }
                                )
                            }
                        }
                    }

                    diagnostics.errorMessage?.let { err ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(glass.danger.copy(alpha = 0.14f))
                                .border(1.dp, glass.danger.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ErrorOutline,
                                contentDescription = "Error",
                                tint = glass.danger,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = glass.danger,
                                modifier = Modifier.weight(1f)
                            )
                            LiquidGlassTextButton(
                                text = "Retry",
                                contentColor = glass.danger,
                                onClick = { BatteryLogger.resume(ctx, active.id) }
                            )
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                StrictWakeLockToggleRow(
                    enabled = strictWakeLock,
                    onCheckedChange = { checked ->
                        strictWakeLock = checked
                        Prefs.setBatteryStrictWakeLock(ctx, checked)
                        BatteryLogger.notifySettingsChanged(ctx)
                    }
                )

                Spacer(Modifier.height(8.dp))
                SampleBeepToggleRow(
                    enabled = beepOnSample,
                    onCheckedChange = { checked ->
                        beepOnSample = checked
                        Prefs.setBatteryBeepOn(ctx, checked)
                    }
                )

                Spacer(Modifier.height(8.dp))
                ExpandableDiagnosticLogPanel(
                    logs = diagnostics.eventLogs,
                    onClear = { BatteryDiagnostics.clearLogs(ctx) }
                )

                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Doze-exempt AlarmClock + 60s Watchdog active. Use the notification or button below to stop early.",
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.subtleText
                )
            }
            LiquidGlassPrimaryButton(
                text = "STOP BATTERY TEST",
                icon = Icons.Filled.Stop,
                containerColor = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("stop_battery_test_button"),
                onClick = { BatteryLogger.stop(ctx) }
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Battery test history",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground
            )
            LiquidGlassTextButton(
                text = "Delete previous data",
                enabled = activeRun == null && runs.isNotEmpty(),
                contentColor = glass.danger,
                onClick = {
                    scope.launch(Dispatchers.IO) {
                        dao.deleteAllBatterySamples()
                        dao.deleteAllBatteryRuns()
                    }
                    selectedId = null
                },
                modifier = Modifier.testTag("clear_battery_history_button")
            )
        }

        if (runs.isEmpty()) {
            LiquidGlassCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        Icons.Outlined.BatteryUnknown,
                        contentDescription = null,
                        tint = glass.subtleText,
                        modifier = Modifier.size(28.dp)
                    )
                    Column {
                        Text(
                            text = "No battery tests saved yet",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            "Start a charging or discharging test above to track battery percentage curves over time.",
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.subtleText
                        )
                    }
                }
            }
        }

        runs.forEach { r ->
            val isSel = selected?.id == r.id
            val runIsCharging = r.isChargingTest()
            LiquidGlassCard(
                accentTint = if (isSel) (if (runIsCharging) glass.positive else MaterialTheme.colorScheme.primary) else null,
                onClick = { selectedId = r.id },
                contentPadding = PaddingValues(14.dp),
                modifier = Modifier.testTag("battery_run_card_${r.id}")
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = r.name,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            LiquidGlassStatusPill(
                                text = if (runIsCharging) "Charging" else "Discharging",
                                color = if (runIsCharging) glass.positive else MaterialTheme.colorScheme.primary
                            )
                        }
                        Text(
                            "${dfmt.format(Date(r.startTime))} • ${r.status}",
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.subtleText
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    LiquidGlassFilterChip(
                        selected = isSel,
                        onClick = { selectedId = r.id },
                        label = "View"
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    LiquidGlassStatusPill(
                        text = r.samplingSummary(),
                        color = if (r.samplingMode == BatterySamplingMode.PERCENT_DROP) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.primary
                        }
                    )
                    val latestPct = if (isSel) samples.lastOrNull()?.batteryPct else r.lastLoggedPct
                    Text(
                        "${r.startPct}% → ${if (r.status == "RUNNING") current.pct else latestPct}% • target ${r.targetPct}%",
                        fontFamily = MonoFontFamily,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        selected?.let { r ->
            val runSamples = if (selected.id == r.id) samples else emptyList()
            val summary = computeBatteryRunSummary(r, runSamples)
            val runIsCharging = r.isChargingTest()
            val timePattern = if (r.samplingUnit == BatteryTimeUnit.SECONDS || r.samplingMode == BatterySamplingMode.PERCENT_DROP) {
                "dd MMM HH:mm:ss"
            } else {
                "dd MMM HH:mm"
            }
            val rowFmt = remember(timePattern) { SimpleDateFormat(timePattern, Locale.getDefault()) }

            val deltaBadgeText = if (runIsCharging) "+${summary.deltaPct}% gained" else "-${summary.deltaPct}% drained"
            val paceText = summary.paceMinPerPct?.let {
                String.format(Locale.US, "%.1f min / 1%%", it)
            } ?: "${summary.sampleCount} samples"

            LiquidGlassCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        LiquidGlassSectionHeader(
                            title = "Report: ${r.name}",
                            subtitle = "${r.samplingSummary()} • Status: ${r.status}",
                            icon = Icons.Outlined.ShowChart
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    LiquidGlassStatusPill(
                        text = if (runIsCharging) "Charging" else "Discharging",
                        color = if (runIsCharging) glass.positive else MaterialTheme.colorScheme.primary
                    )
                }

                // Compact Summary Metrics Strip (Progress, Total Time & Pace, Avg Temp, Peak Temp)
                Spacer(Modifier.height(12.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("battery_report_summary_strip"),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        BatterySummaryTile(
                            label = "Progress",
                            value = "${summary.startPct}% → ${summary.endPct}%",
                            subtext = deltaBadgeText,
                            accent = if (runIsCharging) glass.positive else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f)
                        )
                        BatterySummaryTile(
                            label = "Total Time",
                            value = summary.durationFormatted,
                            subtext = paceText,
                            accent = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        BatterySummaryTile(
                            label = "Avg Temp",
                            value = summary.avgTempC?.let { "${format1(it)} °C" } ?: "–",
                            subtext = "${summary.sampleCount} samples",
                            accent = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.weight(1f)
                        )
                        BatterySummaryTile(
                            label = "Peak Temp",
                            value = summary.peakTempC?.let { "${format1(it)} °C" } ?: "–",
                            subtext = "Max recorded",
                            accent = glass.warning,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))
                BatteryPercentChart(runSamples)
                if (runSamples.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Time                 Batt   Temp     Charging",
                        fontFamily = MonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = glass.subtleText
                    )
                    Spacer(Modifier.height(4.dp))
                    runSamples.takeLast(30).forEach { sm ->
                        val tStr = rowFmt.format(Date(sm.time))
                        Text(
                            "${tStr.padEnd(16)}  ${sm.batteryPct.toString().padStart(3)}%   ${format1(sm.tempC).padStart(4)}°C   ${sm.charging ?: "–"}",
                            fontFamily = MonoFontFamily,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LiquidGlassOutlinedButton(
                        text = "Excel",
                        modifier = Modifier.weight(1f).testTag("battery_export_xlsx"),
                        onClick = { BatteryExport.shareXlsx(ctx, r, runSamples) }
                    )
                    LiquidGlassOutlinedButton(
                        text = "CSV",
                        modifier = Modifier.weight(1f).testTag("battery_export_csv"),
                        onClick = { BatteryExport.shareCsv(ctx, r, runSamples) }
                    )
                    Button(
                        modifier = Modifier.weight(1f).minimumInteractiveComponentSize().testTag("battery_export_pdf"),
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        onClick = { BatteryExport.sharePdf(ctx, r, runSamples) }
                    ) { Text("PDF") }
                }
            }
        }
    }
}

@Composable
private fun BatterySummaryTile(
    label: String,
    value: String,
    subtext: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    val glass = LocalGlassColors.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(glass.inputFill)
            .border(1.dp, accent.copy(alpha = if (glass.isDark) 0.34f else 0.24f), RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = glass.subtleText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            fontFamily = MonoFontFamily,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = subtext,
            style = MaterialTheme.typography.labelSmall,
            color = accent,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun StrictWakeLockToggleRow(
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val glass = LocalGlassColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(glass.inputFill)
            .border(1.dp, glass.inputBorder, RoundedCornerShape(16.dp))
            .clickable { onCheckedChange(!enabled) }
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("strict_wakelock_row"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                imageVector = if (enabled) Icons.Outlined.LockClock else Icons.Outlined.Bedtime,
                contentDescription = if (enabled) "Strict WakeLock enabled" else "Strict WakeLock disabled",
                tint = if (enabled) MaterialTheme.colorScheme.primary else glass.subtleText
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Prevent Deep Sleep (Strict WakeLock)",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Holds CPU wake lock + 60s watchdog so locked-screen samples are never missed",
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.subtleText
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        LiquidGlassSwitch(
            checked = enabled,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag("strict_wakelock_switch")
        )
    }
}

@Composable
private fun PreTestReadinessBanner(
    batteryOptExempt: Boolean,
    exactAlarmsAllowed: Boolean,
    notificationsAllowed: Boolean,
    onFixBatteryOpt: () -> Unit,
    onFixExactAlarms: () -> Unit,
    onFixNotifications: () -> Unit
) {
    val glass = LocalGlassColors.current
    val allReady = batteryOptExempt && exactAlarmsAllowed && notificationsAllowed
    val accent = if (allReady) glass.positive else glass.warning

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(accent.copy(alpha = if (glass.isDark) 0.12f else 0.08f))
            .border(1.dp, accent.copy(alpha = if (glass.isDark) 0.36f else 0.28f), RoundedCornerShape(16.dp))
            .padding(12.dp)
            .testTag("pre_test_readiness_banner"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = if (allReady) Icons.Outlined.VerifiedUser else Icons.Outlined.HealthAndSafety,
                    contentDescription = "Pre-test readiness",
                    tint = accent,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = if (allReady) "Deep-Doze Readiness: All Clear" else "Pre-Test Readiness (Tap to fix)",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ReadinessPillRow(
                label = "Battery Optimization Exempt",
                isReady = batteryOptExempt,
                actionLabel = "Exempt",
                onClick = onFixBatteryOpt,
                tag = "readiness_battery_opt"
            )
            ReadinessPillRow(
                label = "Exact Alarms Allowed",
                isReady = exactAlarmsAllowed,
                actionLabel = "Allow",
                onClick = onFixExactAlarms,
                tag = "readiness_exact_alarms"
            )
            ReadinessPillRow(
                label = "Notifications Allowed",
                isReady = notificationsAllowed,
                actionLabel = "Allow",
                onClick = onFixNotifications,
                tag = "readiness_notifications"
            )
        }
    }
}

@Composable
private fun ReadinessPillRow(
    label: String,
    isReady: Boolean,
    actionLabel: String,
    onClick: () -> Unit,
    tag: String
) {
    val glass = LocalGlassColors.current
    val pillColor = if (isReady) glass.positive else glass.warning
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(12.dp))
            .background(glass.inputFill)
            .border(1.dp, pillColor.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                imageVector = if (isReady) Icons.Filled.CheckCircle else Icons.Outlined.WarningAmber,
                contentDescription = if (isReady) "$label granted" else "$label required",
                tint = pillColor,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(pillColor.copy(alpha = if (glass.isDark) 0.22f else 0.14f))
                .padding(horizontal = 9.dp, vertical = 3.dp)
        ) {
            Text(
                text = if (isReady) "OK" else actionLabel,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = pillColor
            )
        }
    }
}

@Composable
private fun ExpandableDiagnosticLogPanel(
    logs: List<String>,
    onClear: () -> Unit
) {
    val glass = LocalGlassColors.current
    var expanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(glass.inputFill)
            .border(1.dp, glass.inputBorder, RoundedCornerShape(16.dp))
            .testTag("diagnostic_log_panel")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .minimumInteractiveComponentSize()
                .clickable { expanded = !expanded }
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Terminal,
                    contentDescription = "Log status",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Log Status (${logs.size})",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = logs.lastOrNull() ?: "Waiting for service events…",
                        fontFamily = MonoFontFamily,
                        fontSize = 11.sp,
                        color = glass.subtleText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Icon(
                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = if (expanded) "Collapse log" else "Expand log",
                tint = glass.subtleText
            )
        }

        if (expanded) {
            HorizontalDivider(color = glass.inputBorder.copy(alpha = 0.6f))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (logs.isEmpty()) {
                    Text(
                        text = "No internal service events recorded yet.",
                        fontFamily = MonoFontFamily,
                        fontSize = 11.sp,
                        color = glass.subtleText
                    )
                } else {
                    logs.asReversed().take(25).forEach { line ->
                        val isError = line.contains("ERROR:", ignoreCase = true) || line.contains("denied", ignoreCase = true)
                        Text(
                            text = line,
                            fontFamily = MonoFontFamily,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = if (isError) glass.warning else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        LiquidGlassTextButton(
                            text = "Clear log",
                            contentColor = glass.subtleText,
                            onClick = onClear
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SampleBeepToggleRow(
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val glass = LocalGlassColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(glass.inputFill)
            .border(1.dp, glass.inputBorder, RoundedCornerShape(16.dp))
            .clickable { onCheckedChange(!enabled) }
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("beep_on_sample_row"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                imageVector = if (enabled) {
                    Icons.AutoMirrored.Outlined.VolumeUp
                } else {
                    Icons.AutoMirrored.Outlined.VolumeOff
                },
                contentDescription = if (enabled) "Beep on sample enabled" else "Beep on sample disabled",
                tint = if (enabled) MaterialTheme.colorScheme.primary else glass.subtleText
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Beep on sample",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Play a short beep each time a sample is logged",
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.subtleText
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        LiquidGlassSwitch(
            checked = enabled,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag("beep_on_sample_switch")
        )
    }
}

@Composable
fun BatteryPercentChart(samples: List<BatterySample>) {
    val glass = LocalGlassColors.current
    if (samples.size < 2) {
        Text(
            "Chart will appear after at least two samples.",
            style = MaterialTheme.typography.bodySmall,
            color = glass.subtleText
        )
        return
    }
    val minV = (samples.minOf { it.batteryPct } - 3).coerceAtLeast(0)
    val maxV = (samples.maxOf { it.batteryPct } + 3).coerceAtMost(100)
    val range = (maxV - minV).coerceAtLeast(1)
    val t0 = samples.first().time
    val span = (samples.last().time - t0).coerceAtLeast(1L)
    val lineColor = glass.chartBlue
    val dotHaloColor = glass.glassElevatedFill

    Text(
        text = "Battery percentage vs elapsed time",
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface
    )
    Spacer(Modifier.height(8.dp))
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(190.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(glass.inputFill)
            .border(1.dp, glass.inputBorder, RoundedCornerShape(16.dp))
            .padding(vertical = 10.dp)
    ) {
        val gridColor = glass.subtleText.copy(alpha = 0.24f)
        for (i in 0..4) {
            val y = size.height * i / 4f
            drawLine(gridColor, Offset(0f, y), Offset(size.width, y), 1f)
        }
        fun pt(s: BatterySample) = Offset(
            (s.time - t0).toFloat() / span * size.width,
            size.height - (s.batteryPct - minV).toFloat() / range * size.height
        )
        val linePath = Path()
        val fillPath = Path()
        samples.forEachIndexed { idx, s ->
            val p = pt(s)
            if (idx == 0) {
                linePath.moveTo(p.x, p.y)
                fillPath.moveTo(p.x, size.height)
                fillPath.lineTo(p.x, p.y)
            } else {
                linePath.lineTo(p.x, p.y)
                fillPath.lineTo(p.x, p.y)
            }
            if (idx == samples.lastIndex) {
                fillPath.lineTo(p.x, size.height)
                fillPath.close()
            }
        }
        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                listOf(lineColor.copy(alpha = 0.30f), Color.Transparent)
            )
        )
        drawPath(
            path = linePath,
            color = lineColor,
            style = Stroke(width = 5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
        samples.forEach {
            val p = pt(it)
            drawCircle(dotHaloColor, radius = 6.5f, center = p)
            drawCircle(lineColor, radius = 4f, center = p)
        }
    }
    Spacer(Modifier.height(6.dp))
    Text(
        "Start ${samples.first().batteryPct}% • Latest ${samples.last().batteryPct}% • ${samples.size} samples",
        fontFamily = MonoFontFamily,
        style = MaterialTheme.typography.bodySmall,
        color = glass.subtleText
    )
}
