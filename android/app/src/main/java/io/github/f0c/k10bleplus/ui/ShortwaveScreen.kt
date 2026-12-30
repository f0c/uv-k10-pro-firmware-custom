package io.github.f0c.k10bleplus.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.f0c.k10bleplus.R
import io.github.f0c.k10bleplus.protocol.Eibi
import io.github.f0c.k10bleplus.protocol.SiMode
import io.github.f0c.k10bleplus.protocol.SiProtocol
import io.github.f0c.k10bleplus.store.RadioViewModel
import io.github.f0c.k10bleplus.store.ShortwaveModel
import io.github.f0c.k10bleplus.ui.theme.K10Blue
import io.github.f0c.k10bleplus.ui.theme.K10Orange
import io.github.f0c.k10bleplus.ui.theme.K10Red
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs

@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

/** A minute clock: the schedule changes with it. */
@Composable
internal fun rememberMinute(): Long {
    var t by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(60_000); t = System.currentTimeMillis() } }
    return t
}

/** The cards of the shortwave page, inside the radio tab's scrolling column. */
@Composable
fun ShortwaveCards(vm: RadioViewModel) {
    val m = vm.shortwave
    val s by m.state.collectAsState()
    val link by vm.ble.state.collectAsState()
    val is2 by vm.ble.radioIs2.collectAsState()
    val on = link.isConnected && !s.scanning
    DisposableEffect(Unit) { m.open(); onDispose { m.close() } }

    Card {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            SiMode.entries.forEachIndexed { i, x ->
                SegmentedButton(selected = s.mode == x, onClick = { m.mode(x) }, enabled = on, shape = SegmentedButtonDefaults.itemShape(i, SiMode.entries.size)) { Text(x.label) }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(s.mode.format(s.hz), Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                color = if (s.active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            if (s.busy) CircularProgressIndicator(Modifier.height(20.dp), strokeWidth = 2.dp)
        }
        NowLine(vm, s)
        Text(if (s.active) "RSSI ${s.rssi} dBµV · SNR ${s.snr} dB" else stringResource(R.string.sw_standby), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        LinearProgressIndicator(progress = { if (s.active) (s.rssi / 80f).coerceIn(0f, 1f) else 0f }, modifier = Modifier.fillMaxWidth())
        s.error?.let { Text(it.get(LocalContext.current), color = K10Red, style = MaterialTheme.typography.bodySmall) }
        FrequencyField(s, on) { m.set(hz = it) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton({ m.step(-1) }, Modifier.weight(1f), enabled = on) { Text("−") }
            Choice(step(s.step), s.mode.steps.map { it to step(it) }) { m.stepSize(it) }
            OutlinedButton({ m.step(1) }, Modifier.weight(1f), enabled = on) { Text("+") }
        }
        if (s.mode.isSsb) {
            var bfo by remember(s.bfo) { mutableFloatStateOf(s.bfo.toFloat()) }
            Text(stringResource(R.string.sw_bfo, bfo.toInt()), style = MaterialTheme.typography.bodySmall)
            Slider(bfo, { bfo = (it / 10).toInt() * 10f }, valueRange = -1000f..1000f, onValueChangeFinished = { m.set(bfo = bfo.toInt()) }, enabled = on)
            if (is2) {
                val v = s.offsets?.get(SiProtocol.calBand(s.hz))        // null: not read, it is when saving
                if (v != null) Text(stringResource(R.string.sw_offset, v), style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({ m.saveOffset(s.bfo) }, enabled = on && !s.busy && s.bfo != 0) { Text(stringResource(R.string.sw_offset_save)) }
                    TextButton({ m.saveOffset(null) }, enabled = on && !s.busy && v != 0) { Text(stringResource(R.string.clear)) }
                }
                Text(stringResource(R.string.sw_offset_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    ScanCard(vm, s, on)
    ScheduleCard(vm, s, on)
    if (s.history.size > 3) HistoryCard(s.history)
    Card {
        if (s.mode.bandwidths.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.sw_bandwidth), Modifier.weight(1f))
            Choice(s.mode.bandwidths.firstOrNull { it.first == s.bw }?.second ?: "", s.mode.bandwidths) { m.bandwidth(it) }
        }
        if (s.mode != SiMode.FM) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.sw_agc), Modifier.weight(1f))
            Switch(s.attenuation == 0, { m.attenuation(if (it) 0 else 1) })
        }
        if (s.attenuation > 0 && s.mode != SiMode.FM) {
            var a by remember(s.attenuation) { mutableFloatStateOf(s.attenuation - 1f) }
            Text(stringResource(R.string.sw_attenuation, a.toInt()), style = MaterialTheme.typography.bodySmall)
            Slider(a, { a = it }, valueRange = 0f..36f, onValueChangeFinished = { m.attenuation(a.toInt() + 1) })
        }
        var v by remember(s.volume) { mutableFloatStateOf(s.volume.toFloat()) }
        Text(stringResource(R.string.sw_volume, v.toInt()), style = MaterialTheme.typography.bodySmall)
        Slider(v, { v = it }, valueRange = 0f..63f, onValueChangeFinished = { m.volume(v.toInt()) })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.sw_mute), Modifier.weight(1f))
            Switch(s.muted, { m.muted(it) })
        }
    }
}

private fun step(hz: Int) = if (hz >= 1000) "${hz / 1000} kHz" else "$hz Hz"

@Composable
private fun <T> Choice(now: String, all: List<Pair<T, String>>, pick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    TextButton({ open = true }) {
        Text(now)
        DropdownMenu(open, { open = false }) { all.forEach { (v, t) -> DropdownMenuItem({ Text(t) }, { open = false; pick(v) }) } }
    }
}

/** kHz, or MHz up to 30 and for FM. */
@Composable
private fun FrequencyField(s: ShortwaveModel.State, on: Boolean, set: (Long) -> Unit) {
    var text by remember(s.hz, s.mode) { mutableStateOf("") }
    val hz = text.replace(',', '.').toDoubleOrNull()?.let { if (s.mode == SiMode.FM || it <= 30) it * 1e6 else it * 1e3 }?.toLong()
    val ok = hz != null && hz in s.mode.minHz..s.mode.maxHz
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(text, { text = it }, Modifier.weight(1f), singleLine = true, isError = text.isNotEmpty() && !ok,
            label = { Text(stringResource(if (s.mode == SiMode.FM) R.string.sw_freq_mhz else R.string.sw_freq_khz)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { if (ok && on) set(hz!!) }))
        Button({ set(hz!!) }, enabled = on && ok) { Text(stringResource(R.string.sw_tune)) }
    }
}

@Composable
private fun NowLine(vm: RadioViewModel, s: ShortwaveModel.State) {
    val t by vm.shortwave.table.collectAsState()
    val now = rememberMinute()
    if (s.mode == SiMode.FM) return
    val r = remember(t, s.hz / 1000, now) { t?.on(s.hz / 1000.0, now)?.firstOrNull() } ?: return
    Text(listOf(r.station, Eibi.language(r.language, locale()), r.target, r.hours + " UTC", r.note).filter { it.isNotEmpty() }.joinToString(" · "),
        style = MaterialTheme.typography.bodySmall, color = K10Blue)
}
@Composable
private fun locale(): Locale = LocalConfiguration.current.locales[0]

@Composable
private fun ScanCard(vm: RadioViewModel, s: ShortwaveModel.State, on: Boolean) {
    val m = vm.shortwave
    val table by m.table.collectAsState()
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.sw_scan), Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
            Choice(s.band.name, SiProtocol.BANDS.map { it to it.name }) { m.band(it) }
            OutlinedButton({ m.scan() }, enabled = s.scanning || on && s.active && !s.busy) { Text(stringResource(if (s.scanning) R.string.sw_stop else R.string.sw_scan_go)) }
        }
        val b = s.scanned
        if (b == null || s.points.isEmpty()) {
            Text(stringResource(R.string.sw_scan_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Card
        }
        val peaks = remember(s.points) { SiProtocol.peaks(s.points) }
        val at = remember(peaks) { peaks.mapTo(HashSet()) { it.hz } }
        val top = maxOf(60, s.points.maxOf { it.level })
        val plain = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        val strong = MaterialTheme.colorScheme.primary
        Canvas(Modifier.fillMaxWidth().height(90.dp).pointerInput(s.points, on) {
            detectTapGestures { p ->
                val w = size.width.toFloat() / b.count
                val i = (p.x / w).toInt()
                // fingers are broad: the strongest near the tap
                s.points.indices.filter { abs(it - i) <= maxOf(1, (24 / w).toInt()) }.maxByOrNull { s.points[it].level }?.let { if (on) m.set(b.mode, s.points[it].hz) }
            }
        }) {
            val w = size.width / b.count
            s.points.forEachIndexed { i, p ->
                val h = size.height * p.level / top
                drawRect(if (abs(p.hz - s.hz) * 2 < b.step * 1000) K10Orange else if (p.hz in at) strong else plain, Offset(i * w, size.height - h), Size(maxOf(1f, if (w > 4) w - 1 else w), h))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(b.mode.format(b.from * 1000L), style = MaterialTheme.typography.labelSmall); Text(b.mode.format(b.to * 1000L), style = MaterialTheme.typography.labelSmall)
        }
        if (s.scanning) return@Card
        if (peaks.isEmpty()) Text(stringResource(R.string.sw_scan_none), style = MaterialTheme.typography.bodySmall)
        val now = rememberMinute()
        for (p in peaks.sortedByDescending { it.level }.take(8)) Row(Modifier.fillMaxWidth().clickable(enabled = on) { m.set(b.mode, p.hz) }.padding(vertical = 6.dp)) {
            Text(b.mode.format(p.hz), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
            Text("  " + (if (b.mode == SiMode.AM) table?.on(p.hz / 1000.0, now)?.firstOrNull()?.station ?: "" else ""), Modifier.weight(1f), maxLines = 1, style = MaterialTheme.typography.bodySmall)
            Text("${p.rssi} dBµV · ${p.snr} dB", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ScheduleRow(r: Eibi.Row, on: Boolean, tune: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = on, onClick = tune).padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (r.khz % 1.0 == 0.0) "%.0f".format(Locale.US, r.khz) else "%.1f".format(Locale.US, r.khz), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
        Column(Modifier.weight(1f)) {
            Text(r.station)
            Text(listOf(Eibi.language(r.language, locale()), r.country + (if (r.target.isEmpty()) "" else " → " + r.target), r.hours, r.note).filter { it.isNotEmpty() }.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ScheduleCard(vm: RadioViewModel, s: ShortwaveModel.State, on: Boolean) {
    val m = vm.shortwave
    val table by m.table.collectAsState()
    val info by m.tableInfo.collectAsState()
    val busy by m.tableBusy.collectAsState()
    val stale by m.tableStale.collectAsState()
    var list by remember { mutableStateOf(false) }
    if (s.mode == SiMode.FM) return
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.sw_schedule), Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
            if (busy) CircularProgressIndicator(Modifier.height(20.dp), strokeWidth = 2.dp)
            else if (table == null || stale) TextButton({ m.downloadTable() }) { Text(stringResource(if (table == null) R.string.sw_schedule_get else R.string.st_update)) }
            if (table != null) TextButton({ list = true }) { Text(stringResource(R.string.sw_on_air)) }
        }
        val t = table
        if (t == null) { Text(stringResource(R.string.sw_schedule_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant); return@Card }
        val now = rememberMinute()
        val rows = remember(t, s.hz / 1000, now) { t.on(s.hz / 1000.0, now) }
        if (rows.isEmpty()) Text(stringResource(R.string.sw_schedule_none), style = MaterialTheme.typography.bodySmall)
        rows.take(4).forEach { ScheduleRow(it, on) { m.set(SiMode.AM, (it.khz * 1000).toLong()) } }
        Text(info, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (list) table?.let { t -> OnAirDialog(t, on, { list = false }) { list = false; m.set(SiMode.AM, (it.khz * 1000).toLong()) } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OnAirDialog(t: Eibi.Table, on: Boolean, close: () -> Unit, pick: (Eibi.Row) -> Unit) {
    val now = rememberMinute()
    var band by remember { mutableStateOf<SiProtocol.Band?>(null) }
    var lang by remember { mutableStateOf("") }
    var find by remember { mutableStateOf("") }
    val l = locale()
    val any = stringResource(R.string.all)
    val all = remember(t, now, band) { t.on((band?.from ?: 150).toDouble(), (band?.to ?: 30_000).toDouble(), now) }
    val langs = remember(all) { all.map { Eibi.language(it.language, l) }.distinct().sorted() }
    val rows = remember(all, lang, find) {
        all.filter { (lang.isEmpty() || Eibi.language(it.language, l) == lang) && (find.isBlank() || it.station.contains(find.trim(), true) || it.khz.toString().startsWith(find.trim())) }
    }
    Dialog(close, DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(topBar = {
            TopAppBar(title = { Text(stringResource(R.string.sw_on_air_n, rows.size)) }, navigationIcon = { IconButton(close) { Icon(Icons.Filled.Close, stringResource(R.string.close)) } })
        }) { p ->
            Column(Modifier.fillMaxSize().padding(p).padding(horizontal = 14.dp)) {
                OutlinedTextField(find, { find = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.sw_find)) })
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(band == null, { band = null; lang = "" }, { Text(any) })
                    SiProtocol.BANDS.filter { it.mode == SiMode.AM }.forEach { b -> FilterChip(band == b, { band = b; lang = "" }, { Text(b.name) }) }
                }
                Choice(stringResource(R.string.sw_language, lang.ifEmpty { any }), listOf("" to any) + langs.map { it to it }) { lang = it }
                LazyColumn(Modifier.fillMaxSize()) { items(rows) { ScheduleRow(it, on) { pick(it) }; HorizontalDivider() } }
            }
        }
    }
}

@Composable
private fun HistoryCard(h: List<ShortwaveModel.Sample>) {
    val rssi = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.2f)
    Card {
        Row { Text(stringResource(R.string.sw_history), Modifier.weight(1f), fontWeight = FontWeight.SemiBold); Text("${h.minOf { it.rssi }}–${h.maxOf { it.rssi }} dBµV", style = MaterialTheme.typography.bodySmall) }
        Canvas(Modifier.fillMaxWidth().height(80.dp)) {
            for (v in 0..80 step 20) drawLine(grid, Offset(0f, size.height * (1 - v / 80f)), Offset(size.width, size.height * (1 - v / 80f)))
            val end = h.last().ms
            fun line(v: (ShortwaveModel.Sample) -> Int) = Path().apply {
                var last = 0L
                for (x in h) {
                    val px = size.width * (1 - (end - x.ms) / 300_000f)
                    val py = size.height * (1 - v(x).coerceIn(0, 80) / 80f)
                    if (x.ms - last < 10_000) lineTo(px, py) else moveTo(px, py)
                    last = x.ms
                }
            }
            drawPath(line { it.snr }, K10Orange, style = Stroke(3f))
            drawPath(line { it.rssi }, rssi, style = Stroke(4f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { Text("RSSI", color = rssi, style = MaterialTheme.typography.labelSmall); Text("SNR", color = K10Orange, style = MaterialTheme.typography.labelSmall) }
    }
}
