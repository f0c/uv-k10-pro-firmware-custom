package io.github.f0c.k10bleplus.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat
import io.github.f0c.k10bleplus.R
import io.github.f0c.k10bleplus.protocol.K10StockSettings
import io.github.f0c.k10bleplus.store.RadioViewModel
import io.github.f0c.k10bleplus.store.SettingsSource
import io.github.f0c.k10bleplus.ui.theme.K10Blue
import io.github.f0c.k10bleplus.ui.theme.K10Green
import io.github.f0c.k10bleplus.ui.theme.K10Orange
import io.github.f0c.k10bleplus.ui.theme.K10Red

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: RadioViewModel) {
    var showFirmwareGuide by remember { mutableStateOf(false) }

    if (showFirmwareGuide) {
        FirmwareGuideScreen(onBack = { showFirmwareGuide = false })
        return
    }

    var page by remember { mutableStateOf("") }
    when (page) {
        "apps" -> { RadioAppsScreen(vm) { page = "" }; return }
        "tracks" -> { RadioTracksScreen(vm) { page = "" }; return }
        "station" -> { RadioStationScreen(vm) { page = "" }; return }
        "pictures" -> { RadioPicturesScreen(vm) { page = "" }; return }
        "slots" -> { FirmwareSlotsScreen(vm) { page = "" }; return }
        "log" -> { RadioLogScreen(vm) { page = "" }; return }
    }

    val context = LocalContext.current
    val radioIs2 by vm.ble.radioIs2.collectAsState()
    val bleState by vm.ble.state.collectAsState()
    val isBusy by vm.isBusy.collectAsState()
    val progress by vm.progress.collectAsState()
    val settings by vm.stockSettings.collectAsState()
    val settingsSource by vm.settingsSource.collectAsState()
    val settingsDirty by vm.settingsDirty.collectAsState()
    val logs by vm.logs.collectAsState()
    val calBackup by vm.calibrationBackup.collectAsState()
    val calSha by vm.calibrationSha256.collectAsState()

    var showLogs by remember { mutableStateOf(false) }
    var langMenu by remember { mutableStateOf(false) }
    var askRestore by remember { mutableStateOf<ByteArray?>(null) }
    val banner by vm.statusBanner.collectAsState()
    val settingsExporter = rememberSave("application/json", vm) { vm.settingsFile() }
    val logExporter = rememberSave("text/plain", vm) { logs.joinToString("\n").toByteArray() }
    val settingsImporter = rememberOpen(vm) { _, d -> vm.importSettings(d) }
    val calImporter = rememberOpen(vm) { _, d -> askRestore = d }
    askRestore?.let { d ->
        AlertDialog({ askRestore = null }, title = { Text(stringResource(R.string.cal_ask)) }, text = { Text(stringResource(R.string.cal_ask_note)) },
            confirmButton = { TextButton({ askRestore = null; vm.restoreCalibration(d) }) { Text(stringResource(R.string.restore), color = K10Red) } },
            dismissButton = { TextButton({ askRestore = null }) { Text(stringResource(R.string.cancel)) } })
    }

    val calExporter = rememberSave("application/octet-stream", vm) { calBackup ?: ByteArray(0) }

    val languages = listOf(
        "" to "System",
        "en" to "English",
        "zh-CN" to "简体中文",
        "zh-TW" to "繁體中文",
        "ja" to "日本語",
        "es" to "Español",
        "fr" to "Français",
        "de" to "Deutsch"
    )

    Scaffold(
        topBar = {
            TopAppBar(title = { Text(stringResource(R.string.tab_settings), fontWeight = FontWeight.SemiBold) })
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Connection & Language
            SectionLabel(stringResource(R.string.settings_app_section))
            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier.fillMaxWidth().clickable { vm.setShowBleSheet(true) }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.settings_ble_row), modifier = Modifier.weight(1f))
                        Text(
                            if (bleState.isConnected) stringResource(R.string.ble_short_on) else stringResource(R.string.ble_idle),
                            color = if (bleState.isConnected) K10Green else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    HorizontalDivider()
                    Row(
                        Modifier.fillMaxWidth().clickable { langMenu = true }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.settings_language), modifier = Modifier.weight(1f))
                        val currentTag = AppCompatDelegate.getApplicationLocales().toLanguageTags()
                        val label = languages.firstOrNull { it.first == currentTag }?.second ?: "System"
                        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        DropdownMenu(expanded = langMenu, onDismissRequest = { langMenu = false }) {
                            languages.forEach { (tag, name) ->
                                DropdownMenuItem(text = { Text(name) }, onClick = {
                                    langMenu = false
                                    val list = if (tag.isEmpty()) LocaleListCompat.getEmptyLocaleList()
                                    else LocaleListCompat.forLanguageTags(tag)
                                    AppCompatDelegate.setApplicationLocales(list)
                                })
                            }
                        }
                    }
                }
            }

            // Firmware 2.0: storage and its own switches
            SectionLabel(stringResource(R.string.st_section))
            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    for ((k, t) in listOf("apps" to R.string.st_apps, "pictures" to R.string.pic_title, "log" to R.string.log_title, "tracks" to R.string.tr_title, "station" to R.string.sta_title, "slots" to R.string.slot_title)) {
                        Row(Modifier.fillMaxWidth().clickable { page = k }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(t), modifier = Modifier.weight(1f))
                            Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        HorizontalDivider()
                    }
                    if (bleState.isConnected && radioIs2) RadioOptionsRows(vm)
                }
            }

            // 2. Radio Settings Read / Write
            SectionLabel(stringResource(R.string.settings_radio_section))
            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(stringResource(R.string.status))
                        Text(
                            when (settingsSource) {
                                SettingsSource.DEFAULTS -> stringResource(R.string.settings_not_read)
                                SettingsSource.RADIO -> if (settingsDirty) stringResource(R.string.settings_dirty) else stringResource(R.string.settings_synced)
                                SettingsSource.SAVED -> if (settingsDirty) stringResource(R.string.settings_dirty) else stringResource(R.string.set_saved)
                                SettingsSource.FILE -> stringResource(R.string.set_from_file)
                            },
                            color = if (settingsSource == SettingsSource.RADIO && !settingsDirty) K10Green else K10Orange,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = { vm.readRadioSettings() },
                            enabled = bleState.isConnected && !isBusy,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Filled.Download, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.ch_read_radio), maxLines = 1)
                        }
                        Button(
                            onClick = { vm.writeRadioSettings() },
                            enabled = bleState.isConnected && !isBusy && settingsSource != SettingsSource.DEFAULTS,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Filled.Upload, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.ch_write_radio), maxLines = 1)
                        }
                    }
                    if (isBusy) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())

                    banner?.let { Text(it.get(context), style = MaterialTheme.typography.bodySmall, color = if (it.failed) K10Red else MaterialTheme.colorScheme.onSurfaceVariant) }
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton({ settingsImporter.launch(arrayOf("*/*")) }, Modifier.weight(1f), enabled = !isBusy) { Text(stringResource(R.string.set_import), maxLines = 1) }
                        OutlinedButton({ settingsExporter.launch("k10_settings_${stamp()}.json") }, Modifier.weight(1f), enabled = settingsSource != SettingsSource.DEFAULTS) { Text(stringResource(R.string.set_export), maxLines = 1) }
                    }
                }
            }
            if (settingsSource != SettingsSource.DEFAULTS) RadioSettingsRows(vm)

            // 3. Firmware Guide
            SectionLabel(stringResource(R.string.settings_firmware_section))
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth().clickable { showFirmwareGuide = true }
            ) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.settings_firmware_guide), modifier = Modifier.weight(1f))
                    Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            // 4. Factory Calibration Backup
            SectionLabel(stringResource(R.string.settings_calibration_section))
            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = { vm.backupCalibrationSector() },
                            enabled = bleState.isConnected && !isBusy,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Filled.Shield, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.backup))
                        }
                        OutlinedButton(
                            onClick = { calExporter.launch("k10_calibration_0x020000.bin") },
                            enabled = calBackup != null,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(stringResource(R.string.export), maxLines = 1)
                        }
                        OutlinedButton({ calImporter.launch(arrayOf("*/*")) }, Modifier.weight(1f), enabled = bleState.isConnected && !isBusy) { Text(stringResource(R.string.restore), color = K10Orange, maxLines = 1) }
                    }
                    if (calSha.isNotEmpty()) {
                        Text("SHA-256: ${calSha.take(16)}...", style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, color = K10Green)
                    }
                    Text(
                        stringResource(R.string.settings_calibration_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // 5. Diagnostics Logs
            SectionLabel(stringResource(R.string.settings_diagnostics))
            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("K10 Logs", logs.joinToString("\n")))
                            },
                            enabled = logs.isNotEmpty(),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.copy))
                        }
                        OutlinedButton({ logExporter.launch("k10_log_${stamp()}.txt") }, Modifier.weight(1f), enabled = logs.isNotEmpty()) { Text(stringResource(R.string.export), maxLines = 1) }
                        OutlinedButton(
                            onClick = { vm.clearLogs() },
                            enabled = logs.isNotEmpty(),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Filled.Delete, contentDescription = null, tint = K10Red)
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.clear), color = K10Red)
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().clickable { showLogs = !showLogs }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.settings_logs_count, logs.size), modifier = Modifier.weight(1f))
                        Text(if (showLogs) "▲" else "▼", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (showLogs) {
                        logs.takeLast(40).reversed().forEach { line ->
                            Text(line, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            Text(stringResource(R.string.symbol_credits), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
        }
    }
}

private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())

/** "Save as": [data] into the file the user names. */
@Composable
internal fun rememberSave(type: String, vm: RadioViewModel, data: () -> ByteArray): ManagedActivityResultLauncher<String, Uri?> {
    val c = LocalContext.current
    return rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(type)) { u ->
        if (u != null) vm.wrote(try { c.contentResolver.openOutputStream(u, "wt")!!.use { it.write(data()) }; true } catch (_: Exception) { false })
    }
}

/** A file the user picks, with its name; none of ours is larger than 1 MB. */
@Composable
internal fun rememberOpen(vm: RadioViewModel, take: (String, ByteArray) -> Unit): ManagedActivityResultLauncher<Array<String>, Uri?> {
    val c = LocalContext.current
    return rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u == null) return@rememberLauncherForActivityResult
        val d = try { c.contentResolver.openInputStream(u)!!.use { s -> val b = ByteArrayOutputStream(); val p = ByteArray(8192); while (b.size() <= 1_000_000) { val n = s.read(p); if (n < 0) break; b.write(p, 0, n) }; b.toByteArray() }.takeIf { it.size <= 1_000_000 } } catch (_: Exception) { null }
        if (d == null) { vm.unreadable(); return@rememberLauncherForActivityResult }
        val name = try { c.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } } catch (_: Exception) { null }
        take(name ?: "", d)
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp)
    )
}

@Composable
private fun ToggleRow(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FirmwareGuideScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val flasherUrl = "https://f0c.github.io/uv-k10-pro-flasher-v2/"
    val steps = listOf(
        stringResource(R.string.fw_step_1),
        stringResource(R.string.fw_step_2),
        stringResource(R.string.fw_step_3),
        stringResource(R.string.fw_step_backup),
        stringResource(R.string.fw_step_4),
        stringResource(R.string.fw_step_5),
        stringResource(R.string.fw_step_6),
        stringResource(R.string.fw_step_7)
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_firmware_guide)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.fw_notice_title), fontWeight = FontWeight.Bold, color = K10Orange)
                    Text(stringResource(R.string.fw_notice_body), style = MaterialTheme.typography.bodySmall)
                }
            }

            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    steps.forEachIndexed { idx, text ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("${idx + 1}.", fontWeight = FontWeight.Bold, color = K10Blue)
                            Text(text, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }

            Button(
                onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(flasherUrl))) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Filled.OpenInBrowser, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(flasherUrl)
            }
        }
    }
}
