package io.github.f0c.k10bleplus.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import io.github.f0c.k10bleplus.R
import io.github.f0c.k10bleplus.protocol.GeoExport
import io.github.f0c.k10bleplus.protocol.K10Pool
import io.github.f0c.k10bleplus.protocol.K10Release
import io.github.f0c.k10bleplus.protocol.Trip
import io.github.f0c.k10bleplus.protocol.Waypoint
import io.github.f0c.k10bleplus.store.RadioViewModel
import io.github.f0c.k10bleplus.store.StorageModel
import io.github.f0c.k10bleplus.ui.theme.K10Green
import io.github.f0c.k10bleplus.ui.theme.K10Red
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Hands a GPX or KML file to another program. */
fun shareGeo(c: Context, g: GeoExport, name: String, kml: Boolean) {
    shareText(c, name + if (kml) ".kml" else ".gpx", if (kml) "application/vnd.google-earth.kml+xml" else "application/gpx+xml", if (kml) g.kml() else g.gpx())
}
internal fun shareText(c: Context, name: String, type: String, text: String) {
    val d = File(c.cacheDir, "exports").apply { mkdirs() }
    val f = File(d, name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
    f.writeText(text)
    val u = FileProvider.getUriForFile(c, c.packageName + ".fileprovider", f)
    c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(type)
        .putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
}

@Composable
private fun ShareMenu(enabled: Boolean = true, go: (Boolean) -> Unit) {
    var open by remember { mutableStateOf(false) }
    IconButton({ open = true }, enabled = enabled) {
        Icon(Icons.Filled.Share, stringResource(R.string.share))
        DropdownMenu(open, { open = false }) { DropdownMenuItem({ Text("GPX") }, { open = false; go(false) }); DropdownMenuItem({ Text("KML") }, { open = false; go(true) }) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Page(title: String, back: () -> Unit, actions: @Composable () -> Unit = {}, content: @Composable (PaddingValues) -> Unit) {
    BackHandler(onBack = back)
    Scaffold(topBar = {
        TopAppBar(title = { Text(title) }, navigationIcon = { IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } }, actions = { actions() })
    }, content = content)
}

/** What goes on, and how the last thing ended. */
@Composable
internal fun JobLine(m: StorageModel, connected: Boolean, is2: Boolean) {
    val job by m.job.collectAsState()
    val progress by m.progress.collectAsState()
    val message by m.message.collectAsState()
    val c = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        job?.let {
            Row { Text(it.get(c), Modifier.weight(1f)); Text("${(progress * 100).toInt()}%", fontFamily = FontFamily.Monospace) }
            LinearProgressIndicator({ progress.coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) { Text(stringResource(R.string.st_keep_near), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall); TextButton({ m.cancel() }) { Text(stringResource(R.string.cancel)) } }
        } ?: message?.let { Text(it.get(c), color = if (it.failed) K10Red else K10Green) }
        if (!connected) Text(stringResource(R.string.st_connect), color = MaterialTheme.colorScheme.onSurfaceVariant)
        else if (!is2) Text(stringResource(R.string.st_not2), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun Head(t: String) = Text(t, Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
fun RadioAppsScreen(vm: RadioViewModel, back: () -> Unit) {
    val m = vm.storage
    val items by m.items.collectAsState()
    val release by m.release.collectAsState()
    val failed by m.releaseFailed.collectAsState()
    val job by m.job.collectAsState()
    val busy by vm.isBusy.collectAsState()
    val link by vm.ble.state.collectAsState()
    val is2 by vm.ble.radioIs2.collectAsState()
    val idle = link.isConnected && is2 && job == null && !busy
    var removing by remember { mutableStateOf<K10Pool.Item?>(null) }
    var find by remember { mutableStateOf("") }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) m.installFiles(it) }
    val chinese = LocalConfiguration.current.locales[0].language == "zh"
    LaunchedEffect(Unit) { m.loadRelease() }

    Page(stringResource(R.string.st_apps), back, {
        IconButton({ m.refreshApps() }, enabled = idle) { Icon(Icons.Filled.Refresh, stringResource(R.string.refresh)) }
        IconButton({ files.launch(arrayOf("*/*")) }, enabled = idle) { Icon(Icons.Filled.FolderOpen, stringResource(R.string.st_from_file)) }
    }) { p ->
        val apps = remember(items) { m.apps }
        val updates = apps.mapNotNull { m.update(it) }
        val names = apps.mapTo(HashSet()) { it.header.name }
        fun match(n: String) = find.isBlank() || n.contains(find.trim(), true)
        LazyColumn(Modifier.fillMaxSize().padding(p)) {
            item { JobLine(m, link.isConnected, is2) }
            item { OutlinedTextField(find, { find = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), singleLine = true, label = { Text(stringResource(R.string.st_find_app)) }) }
            item { Head(stringResource(R.string.st_on_radio)) }
            if (items == null) item { Button({ m.refreshApps() }, Modifier.padding(horizontal = 16.dp), enabled = idle) { Text(stringResource(R.string.st_read_apps)) } }
            else {
                if (updates.size > 1) item { Button({ m.install(updates) }, Modifier.padding(horizontal = 16.dp), enabled = idle) { Text(stringResource(R.string.st_update_all, updates.size)) } }
                items(apps.filter { match(it.header.name) }, key = { it.slot }) { i ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) { Text(i.header.name); Text("${i.header.version} · ${i.kilobytes} KB", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        m.update(i)?.let { u -> OutlinedButton({ m.install(listOf(u)) }, enabled = idle) { Text(stringResource(R.string.st_update_to, u.version)) } }
                        IconButton({ removing = i }, enabled = idle) { Icon(Icons.Filled.Delete, stringResource(R.string.delete)) }
                    }
                }
                item {
                    val used = K10Pool.taken(items!!).size * 4
                    Text(stringResource(R.string.st_space, used, K10Pool.PAGES * 4 - used), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item { Head(release?.let { stringResource(R.string.st_available_v, it.version) } ?: stringResource(R.string.st_available)) }
            if (release == null) item { if (failed) TextButton({ m.loadRelease() }) { Text(stringResource(R.string.st_no_release)) } else LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) }
            else items((release as K10Release).apps.filter { it.name !in names && match(it.name) }, key = { it.name }) { a ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text(a.name); Text(a.desc[if (chinese) "zh" else "en"] ?: "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    OutlinedButton({ m.install(listOf(a)) }, enabled = idle) { Text(stringResource(R.string.st_install)) }
                }
            }
        }
    }
    removing?.let { i ->
        AlertDialog({ removing = null }, title = { Text(stringResource(R.string.st_remove_ask, i.header.name)) }, text = { Text(stringResource(R.string.st_remove_note)) },
            confirmButton = { TextButton({ removing = null; m.remove(i) }) { Text(stringResource(R.string.delete), color = K10Red) } }, dismissButton = { TextButton({ removing = null }) { Text(stringResource(R.string.cancel)) } })
    }
}

/** The switches firmware 2.0 has besides the settings block. */
@Composable
fun RadioOptionsRows(vm: RadioViewModel) {
    val m = vm.storage
    val o by m.options.collectAsState()
    val job by m.job.collectAsState()
    val busy by vm.isBusy.collectAsState()
    val idle = job == null && !busy
    LaunchedEffect(o == null, idle) { if (o == null && idle) m.loadOptions() }
    val x = o ?: return
    @Composable fun row(t: Int, on: Boolean, set: (Boolean) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) { Text(stringResource(t), Modifier.weight(1f)); Switch(on, set, enabled = idle) }
    row(R.string.opt_ack, x.autoAck) { m.setOptions(x.autoAck(it)) }
    row(R.string.opt_beacon, x.beacon) { m.setOptions(x.beacon(it)) }
    row(R.string.opt_rflog, x.rfLog) { m.setOptions(x.rfLog(it)) }
    row(R.string.opt_track, x.track) { m.setOptions(x.track(it)) }
    Text(stringResource(R.string.opt_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun date(utc: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(utc * 1000))
@Composable
private fun summary(t: Trip) = "%.1f km · %s · %s".format(Locale.US, t.metres / 1000, DateUtils.formatElapsedTime(t.end - t.start), stringResource(R.string.tr_points, t.points.size)) + if (t.top > 0) " · ≤ ${t.top} km/h" else ""
private fun marks(w: List<Waypoint>) = w.map { GeoExport.Mark(it.name, GeoExport.Point(it.lat, it.lon, it.utc)) }

@Composable
fun RadioTracksScreen(vm: RadioViewModel, back: () -> Unit) {
    val m = vm.storage
    val trips by m.trips.collectAsState()
    val points by m.waypoints.collectAsState()
    val job by m.job.collectAsState()
    val busy by vm.isBusy.collectAsState()
    val link by vm.ble.state.collectAsState()
    val is2 by vm.ble.radioIs2.collectAsState()
    val idle = link.isConnected && is2 && job == null && !busy
    var shown by remember { mutableStateOf<Trip?>(null) }
    var editing by remember { mutableStateOf<Pair<Int, Waypoint>?>(null) }
    val c = LocalContext.current
    LaunchedEffect(Unit) { m.openTrack() }
    shown?.let { TripScreen(it, points ?: emptyList()) { shown = null }; return }

    Page(stringResource(R.string.tr_title), back) { p ->
        LazyColumn(Modifier.fillMaxSize().padding(p)) {
            item { JobLine(m, link.isConnected, is2) }
            item {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    Button({ m.syncTrack() }, enabled = idle) { Text(stringResource(R.string.tr_fetch)) }
                    Text(stringResource(R.string.tr_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item { Head(stringResource(R.string.tr_tracks)) }
            if (trips.isEmpty()) item { Text(stringResource(R.string.tr_none), Modifier.padding(horizontal = 16.dp)) }
            items(trips, key = { it.start }) { t ->
                Row(Modifier.fillMaxWidth().clickable { shown = t }.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text(date(t.start)); Text(summary(t), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    IconButton({ m.removeTrip(t) }) { Icon(Icons.Filled.Delete, stringResource(R.string.delete)) }
                }
            }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Head(stringResource(R.string.tr_waypoints)) }
                    if (!points.isNullOrEmpty()) ShareMenu { shareGeo(c, GeoExport("K10", marks = marks(points!!)), "K10_waypoints", it) }
                }
            }
            val w = points
            if (w == null) item { Text(stringResource(R.string.tr_after_fetch), Modifier.padding(horizontal = 16.dp)) }
            else {
                items(w.size) { i ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = idle) { editing = i to w[i] }.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) { Text(w[i].name.ifEmpty { "–" }); Text("%.5f, %.5f".format(Locale.US, w[i].lat, w[i].lon) + if (w[i].utc > 0) " · " + date(w[i].utc) else "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        IconButton({ m.writeWaypoints(w.filterIndexed { k, _ -> k != i }) }, enabled = idle) { Icon(Icons.Filled.Delete, stringResource(R.string.delete)) }
                    }
                }
                item { TextButton({ editing = -1 to Waypoint("", if (vm.hasPhoneFix) vm.phoneLat.value else 0.0, if (vm.hasPhoneFix) vm.phoneLon.value else 0.0, System.currentTimeMillis() / 1000) }, enabled = idle && w.size < Waypoint.MOST) { Text(stringResource(R.string.tr_add)) } }
            }
        }
    }
    editing?.let { (i, x) ->
        var name by remember(x) { mutableStateOf(x.name) }
        var lat by remember(x) { mutableStateOf(if (x.lat == 0.0 && x.lon == 0.0) "" else "%.6f".format(Locale.US, x.lat)) }
        var lon by remember(x) { mutableStateOf(if (x.lat == 0.0 && x.lon == 0.0) "" else "%.6f".format(Locale.US, x.lon)) }
        val a = lat.toDoubleOrNull()?.takeIf { abs(it) <= 90 }
        val o = lon.toDoubleOrNull()?.takeIf { abs(it) <= 180 }
        val n = name.filter { it.code in 32..126 }.take(15).trim()
        AlertDialog({ editing = null }, title = { Text(stringResource(if (i < 0) R.string.tr_add else R.string.tr_edit)) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(stringResource(R.string.tr_name)) })
                OutlinedTextField(lat, { lat = it }, singleLine = true, isError = a == null, label = { Text(stringResource(R.string.tr_lat)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text))
                OutlinedTextField(lon, { lon = it }, singleLine = true, isError = o == null, label = { Text(stringResource(R.string.tr_lon)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text))
            }
        }, confirmButton = {
            TextButton({
                val q = x.copy(name = n, lat = a!!, lon = o!!)
                editing = null
                points?.let { w -> m.writeWaypoints(if (i < 0) w + q else w.mapIndexed { k, v -> if (k == i) q else v }) }
            }, enabled = idle && a != null && o != null && (a != 0.0 || o != 0.0) && n.isNotEmpty()) { Text(stringResource(R.string.ch_write_radio)) }
        }, dismissButton = { TextButton({ editing = null }) { Text(stringResource(R.string.cancel)) } })
    }
}

@Composable
private fun TripScreen(t: Trip, w: List<Waypoint>, back: () -> Unit) {
    val c = LocalContext.current
    Page(date(t.start), back, {
        ShareMenu { kml ->
            shareGeo(c, GeoExport("K10 " + date(t.start), listOf(GeoExport.Track(date(t.start), t.pieces.map { p -> p.map { GeoExport.Point(it.lat, it.lon, it.utc, it.alt) } })), marks(w)), "K10_" + date(t.start), kml)
        }
    }) { p ->
        Column(Modifier.fillMaxSize().padding(p)) {
            Text(summary(t), Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
            HorizontalDivider()
            var map by remember { mutableStateOf<MapView?>(null) }
            MapLife(map)
            MapBox(Modifier.fillMaxSize()) { AndroidView(modifier = Modifier.fillMaxSize(), factory = { x ->
                MapTiles.view(x).apply {
                    map = this
                    for (q in t.pieces) overlays.add(Polyline(this).apply { setPoints(q.map { GeoPoint(it.lat, it.lon) }); outlinePaint.color = AndroidColor.rgb(255, 120, 0); outlinePaint.strokeWidth = 9f })
                    for (q in w) overlays.add(Marker(this).apply { position = GeoPoint(q.lat, q.lon); title = q.name })
                    val all = t.points
                    val box = BoundingBox(all.maxOf { it.lat } + .001, all.maxOf { it.lon } + .001, all.minOf { it.lat } - .001, all.minOf { it.lon } - .001)
                    addOnFirstLayoutListener { _, _, _, _, _ -> zoomToBoundingBox(box, false, 80) }
                }
            }) }
        }
    }
}
