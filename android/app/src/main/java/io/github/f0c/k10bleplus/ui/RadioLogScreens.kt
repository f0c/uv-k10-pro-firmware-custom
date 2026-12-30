package io.github.f0c.k10bleplus.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import io.github.f0c.k10bleplus.R
import io.github.f0c.k10bleplus.protocol.K10Channel
import io.github.f0c.k10bleplus.protocol.K10CwMessages
import io.github.f0c.k10bleplus.protocol.K10MemoryMap
import io.github.f0c.k10bleplus.protocol.K10RfLog
import io.github.f0c.k10bleplus.protocol.K10Station
import io.github.f0c.k10bleplus.protocol.RfActivity
import io.github.f0c.k10bleplus.store.RadioViewModel
import io.github.f0c.k10bleplus.store.StorageModel
import io.github.f0c.k10bleplus.ui.theme.K10Green
import io.github.f0c.k10bleplus.ui.theme.K10Red
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** A row that opens a list of choices. */
@Composable
internal fun Pick(title: String, at: Int, names: List<String>, enabled: Boolean = true, set: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { open = true }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Box {
            Text(names.getOrElse(at) { "–" }, color = MaterialTheme.colorScheme.onSurfaceVariant)
            DropdownMenu(open, { open = false }) { names.forEachIndexed { i, n -> DropdownMenuItem({ Text(n) }, { open = false; if (i != at) set(i) }) } }
        }
    }
}
@Composable
private fun Chips(at: Int, names: List<String>, set: (Int) -> Unit) = Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    names.forEachIndexed { i, n -> FilterChip(i == at, { set(i) }, { Text(n) }) }
}
@Composable
internal fun Note(t: String) = Text(t, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
internal fun rememberIdle(vm: RadioViewModel): Boolean {
    val job by vm.storage.job.collectAsState()
    val busy by vm.isBusy.collectAsState()
    val link by vm.ble.state.collectAsState()
    val is2 by vm.ble.radioIs2.collectAsState()
    return link.isConnected && is2 && job == null && !busy
}
@Composable
internal fun Status(vm: RadioViewModel) {
    val link by vm.ble.state.collectAsState()
    val is2 by vm.ble.radioIs2.collectAsState()
    JobLine(vm.storage, link.isConnected, is2)
}

// ---- the station

@Composable
fun RadioStationScreen(vm: RadioViewModel, back: () -> Unit) {
    val m = vm.storage
    val radio by m.station.collectAsState()
    val phoneLat by vm.phoneLat.collectAsState()            // with it comes hasPhoneFix
    val fix = remember(phoneLat) { vm.hasPhoneFix }
    val idle = rememberIdle(vm)
    // the fields are this page's own: a lost link does not take away what was typed
    var read by remember { mutableStateOf(false) }
    var call by remember { mutableStateOf("") }
    var aprs by remember { mutableStateOf<K10Station?>(null) }
    var cw by remember { mutableStateOf<K10CwMessages?>(null) }
    var lat by remember { mutableStateOf("") }
    var lon by remember { mutableStateOf("") }
    LaunchedEffect(radio) {
        val s = radio ?: return@LaunchedEffect
        call = s.call; aprs = s.aprs; cw = s.cw; read = true
        lat = s.aprs?.let { "%.4f".format(Locale.US, it.lat) } ?: ""
        lon = s.aprs?.let { "%.4f".format(Locale.US, it.lon) } ?: ""
    }
    val a = lat.replace(',', '.').toDoubleOrNull()?.takeIf { abs(it) <= 90 }
    val o = lon.replace(',', '.').toDoubleOrNull()?.takeIf { abs(it) <= 180 }
    val callOk = call.isEmpty() || K10Station.isCall(call)
    val good = callOk && (aprs == null || a != null && o != null)

    Page(stringResource(R.string.sta_title), back) { p ->
        Column(Modifier.fillMaxSize().padding(p).imePadding().verticalScroll(rememberScrollState())) {
            Status(vm)
            if (!read) {
                Button({ m.loadStation() }, Modifier.padding(horizontal = 16.dp), enabled = idle) { Text(stringResource(R.string.sta_read)) }
                return@Column
            }
            Head(stringResource(R.string.sta_call))
            Column(Modifier.padding(horizontal = 16.dp)) {
                OutlinedTextField(call, { call = it.trim().uppercase(Locale.US).take(6) }, Modifier.fillMaxWidth(), singleLine = true, isError = !callOk, keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false))
            }
            Note(stringResource(R.string.sta_call_note))
            Head(stringResource(R.string.sta_aprs))
            aprs?.let { s ->
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pick("SSID", s.ssid, (0..15).map { if (it == 0) stringResource(R.string.sta_none) else "-$it" }) { aprs = s.with(ssid = it) }
                    Pick(stringResource(R.string.sta_path), s.path, K10Station.PATHS.map { it.ifEmpty { stringResource(R.string.sta_direct) } }) { aprs = s.with(path = it) }
                    Pick(stringResource(R.string.sta_symbol), s.symbol, K10Station.SYMBOLS) { aprs = s.with(symbol = it) }
                    OutlinedTextField(lat, { lat = it }, Modifier.fillMaxWidth(), singleLine = true, isError = a == null, label = { Text(stringResource(R.string.tr_lat)) })
                    OutlinedTextField(lon, { lon = it }, Modifier.fillMaxWidth(), singleLine = true, isError = o == null, label = { Text(stringResource(R.string.tr_lon)) })
                    if (fix) TextButton({ lat = "%.4f".format(Locale.US, phoneLat); lon = "%.4f".format(Locale.US, vm.phoneLon.value) }) { Text(stringResource(R.string.sta_here)) }
                    OutlinedTextField(s.comment, { t -> aprs = s.with(comment = t.filter { it.code in 32..126 }.take(K10Station.COMMENT)) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.sta_comment)) })
                }
                Note(stringResource(R.string.sta_position_note))
            } ?: Note(stringResource(R.string.sta_no_app, K10Station.APP))
            Head(stringResource(R.string.sta_cw))
            cw?.let { x ->
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (k in 0 until 3) OutlinedTextField(x.text[k], { t -> cw = x.with(x.text.mapIndexed { i, v -> if (i == k) t.uppercase(Locale.US).filter { it.code in 32..126 }.take(K10CwMessages.MOST) else v }) },
                        Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.sta_key, 7 + k)) }, keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false))
                }
            } ?: Note(stringResource(R.string.sta_no_app, K10CwMessages.APP))
            Button({ m.saveStation(StorageModel.Station(call, if (a != null && o != null) aprs?.with(lat = a, lon = o) else null, cw)) }, Modifier.fillMaxWidth().padding(16.dp), enabled = idle && good) { Text(stringResource(R.string.ch_write_radio)) }
        }
    }
}

// ---- the RX/TX log

private fun stamp(utc: Long, f: String = "MM-dd HH:mm:ss") = SimpleDateFormat(f, Locale.US).format(Date(utc * 1000))
/** The phone knows the channel names of the bank in use only. */
private fun nameOf(e: K10RfLog, names: Map<Int, String>): String {
    val c = e.channel ?: return ""
    val n = if (K10MemoryMap.BANK_BASES.getOrNull(e.bank ?: 0) == K10MemoryMap.bank) names[c] ?: "" else ""
    return n.ifEmpty { "CH-%04d".format(Locale.US, c + 1) }
}
private fun namesOf(l: List<K10Channel>) = l.associate { it.index to it.name.trim() }

@Composable
private fun Direction(e: K10RfLog) = Text(if (e.tx) "TX" else if (e.monitor) "MONI" else "RX", Modifier.width(48.dp), color = if (e.tx) K10Red else K10Green, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)

@Composable
fun RadioLogScreen(vm: RadioViewModel, back: () -> Unit) {
    val m = vm.storage
    val log by m.log.collectAsState()
    val older by m.logOlder.collectAsState()
    val channels by vm.channels.collectAsState()
    val names = remember(channels) { namesOf(channels) }
    val idle = rememberIdle(vm)
    val c = LocalContext.current
    var show by remember { mutableStateOf(0) }
    var activity by remember { mutableStateOf(false) }
    if (activity) { RfActivityScreen(vm) { activity = false }; return }

    Page(stringResource(R.string.log_title), back, {
        if (log != null) {
            IconButton({ shareText(c, "rf-log.csv", "text/csv", K10RfLog.csv(log ?: emptyList()) { nameOf(it, names) }) }) { Icon(Icons.Filled.Share, stringResource(R.string.share)) }
            IconButton({ m.refreshLog() }, enabled = idle) { Icon(Icons.Filled.Refresh, stringResource(R.string.refresh)) }
        }
    }) { p ->
        val l = log
        val rows = remember(l, show) { (l ?: emptyList()).filter { show == 0 || !it.session && it.tx == (show == 2) } }
        LazyColumn(Modifier.fillMaxSize().padding(p)) {
            item { Status(vm) }
            if (l == null) {
                item { Button({ m.refreshLog() }, Modifier.padding(horizontal = 16.dp), enabled = idle) { Text(stringResource(R.string.log_read)) } }
                item { Note(stringResource(R.string.log_note)) }
                return@LazyColumn
            }
            item {
                Row(Modifier.fillMaxWidth().clickable { activity = true }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.act_title), Modifier.weight(1f)); Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item { Chips(show, listOf(stringResource(R.string.all), stringResource(R.string.log_rx), stringResource(R.string.log_tx))) { show = it } }
            if (rows.isEmpty()) item { Note(stringResource(R.string.log_none)) }
            items(rows, key = { it.sequence }) { e ->
                if (e.session) Note(stringResource(R.string.log_session))
                else Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Direction(e)
                    Column {
                        Text(if (e.channel == null) e.mhz + " MHz" else nameOf(e, names))
                        Text(listOfNotNull(e.utc?.let { stamp(it) }, if (e.channel == null) null else e.mhz + " MHz", e.detail).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (older.isNotEmpty()) item { TextButton({ m.olderLog() }, Modifier.padding(horizontal = 8.dp), enabled = idle) { Text(stringResource(R.string.log_older)) } }
            item { Note(stringResource(R.string.log_clear_note)) }
        }
    }
}

@Composable
private fun RfActivityScreen(vm: RadioViewModel, back: () -> Unit) {
    val m = vm.storage
    val log by m.log.collectAsState()
    val older by m.logOlder.collectAsState()
    val idle = rememberIdle(vm)
    var what by remember { mutableStateOf(0) }             // 0 received, 1 sent, 2 both
    var byTime by remember { mutableStateOf(0) }
    var shown by remember { mutableStateOf<RfActivity.Frequency?>(null) }
    val l = log ?: emptyList()
    shown?.let { f -> FrequencyScreen(f, l.filter { !it.session && it.freq10Hz == f.freq10Hz }) { shown = null }; return }
    val a = remember(log, what) { RfActivity(l, when (what) { 0 -> false; 1 -> true; else -> null }) }
    val top = remember(a, byTime) { a.top(12, byTime == 1) }
    val bar = MaterialTheme.colorScheme.primary

    Page(stringResource(R.string.act_title), back) { p ->
        LazyColumn(Modifier.fillMaxSize().padding(p)) {
            item { Status(vm) }
            if (older.isNotEmpty()) item {
                TextButton({ m.olderLog(all = true) }, Modifier.padding(horizontal = 8.dp), enabled = idle) { Text(stringResource(R.string.act_read_all)) }
                Note(stringResource(R.string.act_partial, l.size))
            }
            item { Chips(what, listOf(stringResource(R.string.log_rx), stringResource(R.string.log_tx), stringResource(R.string.all))) { what = it } }
            item { Chips(byTime, listOf(stringResource(R.string.act_count), stringResource(R.string.act_time))) { byTime = it } }
            item { Head(stringResource(R.string.act_top)) }
            if (top.isEmpty()) item { Note(stringResource(R.string.log_none)) }
            val most = top.maxOfOrNull { if (byTime == 1) it.seconds else it.count }?.coerceAtLeast(1) ?: 1
            items(top, key = { it.freq10Hz }) { f ->
                Column(Modifier.fillMaxWidth().clickable { shown = f }.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row {
                        Text(f.mhz + " MHz", Modifier.weight(1f), fontFamily = FontFamily.Monospace)
                        Text(if (byTime == 1) K10RfLog.duration(f.seconds) else "${f.count}", fontFamily = FontFamily.Monospace)
                    }
                    Box(Modifier.fillMaxWidth(((if (byTime == 1) f.seconds else f.count).toFloat() / most).coerceIn(0.005f, 1f)).height(8.dp).background(bar, RoundedCornerShape(topEnd = 4.dp, bottomEnd = 4.dp)))
                    Text(listOfNotNull(stringResource(R.string.act_times, f.count), K10RfLog.duration(f.seconds), f.dbm?.let { "≤ $it dBm" }, f.last?.let { stamp(it, "yyyy-MM-dd HH:mm") }).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (a.from != null && a.to != null) item {
                Head(stringResource(R.string.act_hours))
                val high = a.hours.max().coerceAtLeast(1)
                Column(Modifier.padding(horizontal = 16.dp)) {
                    Text(stringResource(R.string.act_most, a.hours.indexOf(a.hours.max()), K10RfLog.duration(a.hours.max())), style = MaterialTheme.typography.bodySmall)
                    Canvas(Modifier.fillMaxWidth().height(110.dp)) {
                        val w = size.width / 24
                        a.hours.forEachIndexed { h, s -> val y = size.height * s / high; drawRect(bar, Offset(h * w + w * .1f, size.height - y), Size(w * .8f, y)) }
                    }
                    Row(Modifier.fillMaxWidth()) { for (h in listOf(0, 6, 12, 18)) Text("$h:00", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall) }
                    Text(stamp(a.from, "yyyy-MM-dd HH:mm") + " – " + stamp(a.to, "yyyy-MM-dd HH:mm"), Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun FrequencyScreen(f: RfActivity.Frequency, log: List<K10RfLog>, back: () -> Unit) {
    val dot = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    Page(f.mhz + " MHz", back) { p ->
        LazyColumn(Modifier.fillMaxSize().padding(p)) {
            val s = log.filter { it.dbm != null && it.utc != null }
            if (s.size > 1) item {
                Head(stringResource(R.string.act_signal))
                val low = s.minOf { it.dbm!! } - 3; val high = s.maxOf { it.dbm!! } + 3
                val from = s.minOf { it.utc!! }; val span = (s.maxOf { it.utc!! } - from).coerceAtLeast(1)
                Column(Modifier.padding(horizontal = 16.dp)) {
                    Text("$high dBm", style = MaterialTheme.typography.labelSmall)
                    Canvas(Modifier.fillMaxWidth().height(120.dp)) {
                        for (y in listOf(0f, size.height / 2, size.height)) drawLine(grid, Offset(0f, y), Offset(size.width, y))
                        for (e in s) drawCircle(dot, 4.dp.toPx(), Offset(size.width * (e.utc!! - from) / span, size.height * (high - e.dbm!!) / (high - low)))
                    }
                    Text("$low dBm", style = MaterialTheme.typography.labelSmall)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(stamp(from, "MM-dd HH:mm"), style = MaterialTheme.typography.labelSmall); Text(stamp(from + span, "MM-dd HH:mm"), style = MaterialTheme.typography.labelSmall) }
                }
            }
            items(log, key = { it.sequence }) { e ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Direction(e); Text(e.utc?.let { stamp(it) } ?: "–", Modifier.weight(1f)); Text(e.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
