package io.github.f0c.k10bleplus.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import io.github.f0c.k10bleplus.R
import io.github.f0c.k10bleplus.protocol.K10StockSettings
import io.github.f0c.k10bleplus.store.RadioViewModel
import java.util.Locale
import kotlin.math.abs

/** One of many: the list opens at the one chosen. */
@Composable
internal fun Choose(title: String, value: Int, all: IntRange, step: Int = 1, name: @Composable (Int) -> String, set: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable { open = true }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Text(name(value), Modifier.widthIn(max = 200.dp).padding(start = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
    if (!open) return
    val n = (all.last - all.first) / step + 1
    val list = rememberLazyListState(((value - all.first) / step - 2).coerceIn(0, n - 1))
    AlertDialog({ open = false }, title = { Text(title) }, confirmButton = { TextButton({ open = false }) { Text(stringResource(R.string.cancel)) } }, text = {
        LazyColumn(Modifier.heightIn(max = 420.dp), list) {
            items(n) { i ->
                val v = all.first + i * step
                Row(Modifier.fillMaxWidth().clickable { open = false; if (v != value) set(v) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(v == value, null, Modifier.padding(8.dp))
                    Text(name(v))
                }
            }
        }
    })
}

@Composable
private fun Group(title: Int, rows: @Composable () -> Unit) {
    Text(stringResource(title), Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) { rows() }
    }
}

/** Every setting of the radio itself, as in its own menu. Changed here first, written with "Write to the radio". */
@Composable
internal fun RadioSettingsRows(vm: RadioViewModel) {
    val s by vm.stockSettings.collectAsState()
    val channels by vm.channels.collectAsState()
    val is2 by vm.ble.radioIs2.collectAsState()
    val names = remember(channels) { channels.filter { !it.isEmpty && it.name.isNotEmpty() }.associate { it.index to it.name } }
    val off = stringResource(R.string.off)
    fun put(f: (K10StockSettings) -> K10StockSettings) = vm.updateStockSettings(f)

    @Composable fun flag(t: Int, on: Boolean, set: (Boolean) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) { Text(stringResource(t), Modifier.weight(1f)); Switch(on, set) }
    @Composable fun pick(t: Int, at: Int, vararg n: Int, set: (Int) -> Unit) = Pick(stringResource(t), at, n.map { stringResource(it) }, set = set)
    @Composable fun time(sec: Int) = if (sec < 60) stringResource(R.string.rs_seconds, sec) else if (sec % 60 == 0) stringResource(R.string.rs_minutes, sec / 60) else stringResource(R.string.rs_min_sec, sec / 60, sec % 60)
    @Composable fun ms(t: Int, v: Int, set: (Int) -> Unit) = Choose(stringResource(t), v, 0..1000, 10, { stringResource(R.string.rs_ms, it) }, set)
    @Composable fun channel(t: Int, v: Int, set: (Int) -> Unit) = Choose(stringResource(t), if (v >= K10StockSettings.NO_CHANNEL) -1 else v, -1 until K10StockSettings.NO_CHANNEL, 1,
        { if (it < 0) stringResource(R.string.rs_none) else String.format(Locale.US, "CH-%04d", it + 1) + (names[it]?.let { n -> "  $n" } ?: "") }) { set(if (it < 0) K10StockSettings.NO_CHANNEL else it) }
    val keys = listOf(R.string.rs_none, R.string.rs_k_light, R.string.rs_k_power, R.string.rs_k_monitor, R.string.scan, R.string.rs_vox, R.string.rs_k_fm, 0, R.string.rs_k_lock, R.string.rs_k_ab,
        R.string.rs_k_vfomr, R.string.rs_k_mode, R.string.rs_k_rxmode, R.string.rs_k_main, 0, R.string.rs_k_width, R.string.rs_k_mute, 0, R.string.rs_k_rflog, 0,
        R.string.rs_k_high, R.string.rs_k_nooffset, R.string.rs_k_fox, R.string.rs_k_beacon, R.string.rs_k_tone, R.string.rs_k_spectrum, 0, R.string.rs_bluetooth, R.string.rs_k_aprs_tx, R.string.rs_k_aprs_log, R.string.st_apps)
    // the last one, the apps, came with firmware 2.0
    @Composable fun key(t: Int, v: Int, set: (Int) -> Unit) = Choose(stringResource(t), v, 0..(if (is2 || v == keys.lastIndex) keys.lastIndex else keys.lastIndex - 1), 1,
        { i -> keys[i].let { if (it == 0) K10StockSettings.SIDE_KEY_NAMES[i].let { n -> if (n == "GPS") "GNSS" else n } else stringResource(it) } }, set)
    @Composable fun text(t: Int, v: String, code: Boolean = false, set: (String) -> Unit) = OutlinedTextField(v, set, Modifier.fillMaxWidth().padding(vertical = 4.dp), singleLine = true, label = { Text(stringResource(t)) },
        keyboardOptions = if (code) KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false) else KeyboardOptions.Default)
    val alerts = intArrayOf(R.string.off, R.string.rs_sound, R.string.rs_flash, R.string.rs_sound_flash)

    Group(R.string.rs_display) {
        pick(R.string.rs_ch_display, s.channelDisplayMode, R.string.rs_freq, R.string.rs_ch_number, R.string.rs_name, R.string.rs_name_freq) { v -> put { it.copy(channelDisplayMode = v) } }
        pick(R.string.rs_power_on, s.powerOnDisplay, R.string.all, R.string.rs_tone, R.string.rs_boot_text, R.string.rs_voltage, R.string.rs_none) { v -> put { it.copy(powerOnDisplay = v) } }
        text(R.string.settings_boot_line1, s.bootMsgLine1) { v -> put { it.copy(bootMsgLine1 = v.take(15)) } }
        text(R.string.settings_boot_line2, s.bootMsgLine2) { v -> put { it.copy(bootMsgLine2 = v.take(15)) } }
        Choose(stringResource(R.string.rs_backlight), s.backlightSec, 0..61, 1, { if (it == 0) off else if (it == 61) stringResource(R.string.rs_always) else time(it * 5) }) { v -> put { it.copy(backlightSec = v) } }
        pick(R.string.rs_backlight_txrx, s.backlightTxRx, R.string.off, R.string.rs_only_tx, R.string.rs_only_rx, R.string.rs_tx_rx) { v -> put { it.copy(backlightTxRx = v) } }
        Choose(stringResource(R.string.rs_contrast), s.lcdContrast, 1..15, 1, { "$it" }) { v -> put { it.copy(lcdContrast = v) } }
        flag(R.string.settings_lcd_invert, s.lcdInvert) { v -> put { it.copy(lcdInvert = v) } }
        flag(R.string.rs_old_bar, s.sbarClassic) { v -> put { it.copy(sbarClassic = v) } }
        flag(R.string.rs_old_ui, s.guiClassic) { v -> put { it.copy(guiClassic = v) } }
        Pick(stringResource(R.string.rs_save), s.batterySave, (0..5).map { if (it == 0) off else "1:$it" }) { v -> put { it.copy(batterySave = v) } }
        Choose(stringResource(R.string.rs_auto_off), s.sleepMinutes, 0..120, 1, { if (it == 0) off else stringResource(R.string.rs_minutes, it) }) { v -> put { it.copy(sleepMinutes = v) } }
    }
    Group(R.string.rs_keys) {
        key(R.string.rs_k1s, s.sideKey1Short) { v -> put { it.copy(sideKey1Short = v) } }
        key(R.string.rs_k1l, s.sideKey1Long) { v -> put { it.copy(sideKey1Long = v) } }
        key(R.string.rs_k2s, s.sideKey2Short) { v -> put { it.copy(sideKey2Short = v) } }
        key(R.string.rs_k2l, s.sideKey2Long) { v -> put { it.copy(sideKey2Long = v) } }
        key(R.string.rs_k3s, s.sideKey3Short) { v -> put { it.copy(sideKey3Short = v) } }
        key(R.string.rs_k3l, s.sideKey3Long) { v -> put { it.copy(sideKey3Long = v) } }
        key(R.string.rs_kml, s.keyMLong) { v -> put { it.copy(keyMLong = v) } }
        Choose(stringResource(R.string.rs_autolock), s.autoKeyLockSteps, 0..40, 1, { if (it == 0) off else time(it * 15) }) { v -> put { it.copy(autoKeyLockSteps = v) } }
        pick(R.string.rs_lock_scope, s.lockScope, R.string.rs_l_keys, R.string.rs_l_side, R.string.rs_l_ptt, R.string.rs_l_all) { v -> put { it.copy(lockScope = v) } }
        flag(R.string.rs_locked, s.keyLock) { v -> put { it.copy(keyLock = v) } }
        flag(R.string.rs_one_push, s.pttOnePush) { v -> put { it.copy(pttOnePush = v) } }
        channel(R.string.rs_one_call, s.oneCallChannel) { v -> put { it.copy(oneCallChannel = v) } }
    }
    Group(R.string.rs_audio) {
        Pick(stringResource(R.string.settings_squelch), s.squelch, (0..9).map { "$it" }) { v -> put { it.copy(squelch = v) } }
        Pick(stringResource(R.string.rs_main), if (s.mainVfoB) 1 else 0, listOf("A", "B")) { v -> put { it.copy(mainVfoB = v == 1) } }
        flag(R.string.settings_dual_watch, s.dualWatch) { v -> put { it.copy(dualWatch = v) } }
        flag(R.string.settings_cross_band, s.crossBand) { v -> put { it.copy(crossBand = v) } }
        flag(R.string.rs_narrower, s.narrowFm) { v -> put { it.copy(narrowFm = v) } }
        flag(R.string.settings_tail_elim, s.tailEliminate) { v -> put { it.copy(tailEliminate = v) } }
        Pick(stringResource(R.string.rs_rp_tail), s.rpSte, (0..10).map { if (it == 0) off else stringResource(R.string.rs_ms, it * 100) }) { v -> put { it.copy(rpSte = v) } }
        Pick(stringResource(R.string.rs_roger), s.rogerMode, listOf(off, "Roger", "MDC")) { v -> put { it.copy(rogerMode = v) } }
        flag(R.string.settings_key_beep, s.keyBeep) { v -> put { it.copy(keyBeep = v) } }
        Pick(stringResource(R.string.rs_mic), s.micGain, (0..8).map { "$it" }) { v -> put { it.copy(micGain = v) } }
        flag(R.string.rs_mic_bar, s.micBar) { v -> put { it.copy(micBar = v) } }
        flag(R.string.rs_vox, s.voxEnable) { v -> put { it.copy(voxEnable = v) } }
        if (s.voxEnable) Pick(stringResource(R.string.rs_vox_level), s.voxLevel, (0..9).map { "$it" }) { v -> put { it.copy(voxLevel = v) } }
        Choose(stringResource(R.string.rs_tot), s.txTotMinutes, 5..179, 1, { time((it + 1) * 5) }) { v -> put { it.copy(txTotMinutes = v) } }
        pick(R.string.rs_tot_alert, s.totAlert, *alerts) { v -> put { it.copy(totAlert = v) } }
        pick(R.string.rs_eot_alert, s.eotAlert, *alerts) { v -> put { it.copy(eotAlert = v) } }
        flag(R.string.rs_timer, s.rxTimer) { v -> put { it.copy(rxTimer = v) } }
    }
    Group(R.string.scan) {
        Choose(stringResource(R.string.rs_resume), s.scanResumeRaw, 0..104, 1, { if (it == 0) stringResource(R.string.stop) else if (it < 81) stringResource(R.string.rs_after_carrier, String.format(Locale.US, "%.2f", it * .25)) else stringResource(R.string.rs_stay, (it - 80) * 5) }) { v -> put { it.copy(scanResumeRaw = v) } }
        Choose(stringResource(R.string.rs_list), s.scanListDefault, 1..26, 1, { if (it == 25) stringResource(R.string.all) else if (it == 26) stringResource(R.string.rs_mixed) else stringResource(R.string.rs_list_n, it) }) { v -> put { it.copy(scanListDefault = v) } }
        flag(R.string.rs_priority, s.scanListPriorityEnabled) { v -> put { it.copy(scanListPriorityEnabled = v) } }
        channel(R.string.rs_priority1, s.scanPriorityCh1) { v -> put { it.copy(scanPriorityCh1 = v) } }
        channel(R.string.rs_priority2, s.scanPriorityCh2) { v -> put { it.copy(scanPriorityCh2 = v) } }
    }
    Group(R.string.rs_dtmf) {
        fun code(v: String) = v.uppercase(Locale.US).filter { it in "0123456789ABCD*#" }.take(15)
        text(R.string.rs_up_code, s.dtmfUpCode, true) { v -> put { it.copy(dtmfUpCode = code(v)) } }
        text(R.string.rs_down_code, s.dtmfDownCode, true) { v -> put { it.copy(dtmfDownCode = code(v)) } }
        flag(R.string.rs_side_tone, s.sideTone) { v -> put { it.copy(sideTone = v) } }
        flag(R.string.rs_live_dtmf, s.liveDtmf) { v -> put { it.copy(liveDtmf = v) } }
        ms(R.string.rs_preload, s.dtmfPreloadMs) { v -> put { it.copy(dtmfPreloadMs = v) } }
        ms(R.string.rs_first, s.dtmfFirstPersistMs) { v -> put { it.copy(dtmfFirstPersistMs = v) } }
        ms(R.string.rs_hash, s.dtmfHashPersistMs) { v -> put { it.copy(dtmfHashPersistMs = v) } }
        ms(R.string.rs_code, s.dtmfCodePersistMs) { v -> put { it.copy(dtmfCodePersistMs = v) } }
        ms(R.string.rs_gap, s.dtmfCodeIntervalMs) { v -> put { it.copy(dtmfCodeIntervalMs = v) } }
    }
    Group(R.string.rs_hardware) {
        Row(verticalAlignment = Alignment.CenterVertically) { Text("GNSS", Modifier.weight(1f)); Switch(s.gpsEnable, { v -> put { it.copy(gpsEnable = v) } }) }
        flag(R.string.settings_ble_enable, s.bleEnable) { v -> put { it.copy(bleEnable = v) } }
        Choose(stringResource(R.string.rs_zone), s.timeZoneIndex, 0..52, 1, { i -> val h = i - 24; "UTC" + (if (h < 0) "−" else "+") + abs(h) / 2 + if (abs(h) % 2 == 1) ":30" else "" }) { v -> put { it.copy(timeZoneIndex = v) } }
        // Shown only: too easy to change by accident here, and the radio itself keeps it in its hidden menu
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.settings_tx_band), Modifier.weight(1f))
            Text(K10StockSettings.F_LOCK_NAMES.getOrElse(s.fLock) { "–" }, Modifier.widthIn(max = 200.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(stringResource(R.string.settings_tx_band_note), Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
