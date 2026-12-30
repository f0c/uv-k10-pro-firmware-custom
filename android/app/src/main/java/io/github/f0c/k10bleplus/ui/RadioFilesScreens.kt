package io.github.f0c.k10bleplus.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.f0c.k10bleplus.R
import io.github.f0c.k10bleplus.protocol.K10PassEntry
import io.github.f0c.k10bleplus.protocol.K10Picture
import io.github.f0c.k10bleplus.protocol.K10Pool
import io.github.f0c.k10bleplus.protocol.K10Slot
import io.github.f0c.k10bleplus.sat.AmateurSatellite
import io.github.f0c.k10bleplus.sat.SatellitePass
import io.github.f0c.k10bleplus.store.RadioViewModel
import io.github.f0c.k10bleplus.ui.theme.K10Green
import io.github.f0c.k10bleplus.ui.theme.K10Orange
import io.github.f0c.k10bleplus.ui.theme.K10Red
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

private fun at(ms: Long, f: String = "MM-dd HH:mm") = SimpleDateFormat(f, Locale.US).format(Date(ms))

@Composable
private fun Ask(title: String, text: String, yes: String, danger: Boolean, no: () -> Unit, go: () -> Unit) =
    AlertDialog(no, title = { Text(title) }, text = { Text(text) }, confirmButton = { TextButton({ no(); go() }) { Text(yes, color = if (danger) K10Red else MaterialTheme.colorScheme.primary) } }, dismissButton = { TextButton(no) { Text(stringResource(R.string.cancel)) } })

// ---- SSTV pictures

/** Upright, cut to 4:3 around the middle, 320 x 240. */
private fun small(b: Bitmap, degrees: Int): Bitmap {
    val r = if (degrees == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)
    val out = Bitmap.createBitmap(K10Picture.WIDTH, K10Picture.HEIGHT, Bitmap.Config.ARGB_8888)
    val k = max(out.width.toFloat() / r.width, out.height.toFloat() / r.height)
    Canvas(out).apply {
        drawColor(android.graphics.Color.BLACK)
        drawBitmap(r, Matrix().apply { postScale(k, k); postTranslate((out.width - r.width * k) / 2, (out.height - r.height * k) / 2) }, Paint(Paint.FILTER_BITMAP_FLAG))
    }
    return out
}
private suspend fun load(c: Context, u: Uri): Bitmap? = withContext(Dispatchers.IO) {
    try {
        fun open() = c.contentResolver.openInputStream(u)!!
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, o) }
        o.inSampleSize = 1
        while (minOf(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= 480) o.inSampleSize *= 2
        o.inJustDecodeBounds = false
        val turn = try {
            when (open().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }) { 3 -> 180; 6 -> 90; 8 -> 270; else -> 0 }
        } catch (_: Exception) { 0 }
        open().use { BitmapFactory.decodeStream(it, null, o) }?.let { small(it, turn) }
    } catch (_: Exception) { null }
}

@Composable
fun RadioPicturesScreen(vm: RadioViewModel, back: () -> Unit) {
    val m = vm.storage
    val items by m.items.collectAsState()
    val pictures by m.pictures.collectAsState()
    val mine by vm.audio.pictures.collectAsState()
    val idle = rememberIdle(vm)
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var image by remember { mutableStateOf<Bitmap?>(null) }
    var title by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf<K10Pool.Item?>(null) }
    var clearing by remember { mutableStateOf<K10Pool.Item?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { u -> if (u != null) scope.launch { load(c, u)?.let { image = it } } }
    val have = remember(mine) { mine.mapTo(HashSet()) { it.nameWithoutExtension } }
    fun kept(p: K10Picture) = p.utc > 0 && p.fileName in have
    val got = pictures
    val places = if (got == null) emptyList() else (items ?: emptyList()).filter { it.header.isPicture }.sortedBy { it.header.name.take(2) + it.header.name.drop(2).padStart(4) }
    val fresh = places.filter { i -> i.header.receive && got?.get(i.slot)?.let { !kept(it) } == true }

    Page(stringResource(R.string.pic_title), back, { IconButton({ m.loadPictures(true) }, enabled = idle) { Icon(Icons.Filled.Refresh, stringResource(R.string.refresh)) } }) { p ->
        LazyColumn(Modifier.fillMaxSize().padding(p)) {
            item { Status(vm) }
            item { Head(stringResource(R.string.pic_on_radio)) }
            if (got == null) item { Button({ m.loadPictures(false) }, Modifier.padding(horizontal = 16.dp), enabled = idle) { Text(stringResource(R.string.pic_read)) } }
            else {
                if (fresh.size > 1) item { Button({ m.savePictures(fresh) }, Modifier.padding(horizontal = 16.dp), enabled = idle) { Text(stringResource(R.string.pic_fetch_all, fresh.size)) } }
                items(places, key = { it.slot }) { i ->
                    val x = got[i.slot]
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(i.header.name + " · " + stringResource(if (i.header.receive) R.string.log_rx else R.string.log_tx))
                            Text(if (x == null) stringResource(R.string.pic_empty) else listOfNotNull(
                                x.mode.ifEmpty { null }, x.title.ifEmpty { null }, if (x.freq10Hz > 0) "%.3f MHz".format(Locale.US, x.freq10Hz / 1e5) else null, if (x.utc > 0) at(x.utc * 1000, "yyyy-MM-dd HH:mm") else null,
                                if (x.got < x.lines) stringResource(R.string.pic_lines, x.got, x.lines) else null, if (kept(x)) stringResource(R.string.pic_kept) else null
                            ).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (i.header.receive || image == null && x != null) OutlinedButton({ m.savePictures(listOf(i)) }, enabled = idle && x != null) { Text(stringResource(R.string.pic_fetch)) }
                        else OutlinedButton({ image?.let { b -> m.sendPicture(IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }, title, i) } }, enabled = idle && image != null) { Text(stringResource(R.string.pic_write)) }
                        IconButton({ if (x != null) clearing = i else removing = i }, enabled = idle) { Icon(Icons.Filled.Delete, stringResource(R.string.delete)) }
                    }
                }
                item {
                    Row(Modifier.padding(horizontal = 8.dp)) {
                        TextButton({ m.addPlace(false) }, enabled = idle) { Text(stringResource(R.string.pic_add_tx)) }
                        TextButton({ m.addPlace(true) }, enabled = idle) { Text(stringResource(R.string.pic_add_rx)) }
                    }
                }
            }
            item { Note(stringResource(R.string.pic_note) + (if (got != null) " " + stringResource(R.string.pic_free, (K10Pool.PAGES - K10Pool.taken(items ?: emptyList()).size) * 4) else "")) }
            item { Head(stringResource(R.string.pic_to_send)) }
            item {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({ pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text(stringResource(R.string.pic_choose)) }
                    mine.firstOrNull()?.let { f -> TextButton({ scope.launch { load(c, Uri.fromFile(f))?.let { image = it } } }) { Text(stringResource(R.string.pic_last)) } }
                    image?.let { b ->
                        Image(b.asImageBitmap(), null, Modifier.fillMaxWidth().aspectRatio(4f / 3), contentScale = ContentScale.Fit)
                        OutlinedTextField(title, { t -> title = t.filter { it.code in 32..126 }.take(31) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.pic_caption)) })
                    }
                }
            }
            item { Note(stringResource(R.string.pic_send_note)) }
        }
    }
    clearing?.let { i ->        // with a picture in it: throw away that, or the place too
        AlertDialog({ clearing = null }, title = { Text(stringResource(R.string.st_remove_ask, i.header.name)) }, text = { Text(stringResource(R.string.pic_clear_or_remove)) },
            confirmButton = { TextButton({ clearing = null; m.clearPicture(i) }) { Text(stringResource(R.string.pic_clear)) } },
            dismissButton = { Row { TextButton({ clearing = null }) { Text(stringResource(R.string.cancel)) }; TextButton({ clearing = null; m.remove(i) }) { Text(stringResource(R.string.pic_remove), color = K10Red) } } })
    }
    removing?.let { i -> Ask(stringResource(R.string.st_remove_ask, i.header.name), stringResource(R.string.pic_remove_note), stringResource(R.string.delete), true, { removing = null }) { m.remove(i) } }
}

// ---- firmware slots

@Composable
private fun nameOf(s: K10Slot) = when { s.valid -> "${s.name} ${s.version}".trim(); s.status == 1 -> stringResource(R.string.pic_empty); else -> stringResource(R.string.slot_broken) }

@Composable
fun FirmwareSlotsScreen(vm: RadioViewModel, back: () -> Unit) {
    val m = vm.storage
    val slots by m.slots.collectAsState()
    val running by m.running.collectAsState()
    val release by m.release.collectAsState()
    val idle = rememberIdle(vm)
    var writing by remember { mutableStateOf<Int?>(null) }
    var target by remember { mutableStateOf(1) }
    var starting by remember { mutableStateOf<K10Slot?>(null) }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) m.writeFirmware(it, target) }
    LaunchedEffect(Unit) { m.loadRelease() }

    Page(stringResource(R.string.slot_title), back, { IconButton({ m.loadSlots() }, enabled = idle) { Icon(Icons.Filled.Refresh, stringResource(R.string.refresh)) } }) { p ->
        LazyColumn(Modifier.fillMaxSize().padding(p)) {
            item { Status(vm) }
            if (slots.isEmpty()) item { Button({ m.loadSlots() }, Modifier.padding(horizontal = 16.dp), enabled = idle) { Text(stringResource(R.string.slot_read)) } }
            items(slots, key = { it.slot }) { s ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Row {
                        Text(if (s.slot == 0) stringResource(R.string.slot_main) else stringResource(R.string.slot_n, s.slot), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (running == s.slot) Text(stringResource(R.string.slot_running), style = MaterialTheme.typography.bodySmall, color = K10Green)
                    }
                    Text(nameOf(s), fontWeight = FontWeight.Medium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton({ target = s.slot; writing = s.slot }, enabled = idle && (s.slot != 0 || running == 0)) { Text(stringResource(R.string.slot_write)) }
                        OutlinedButton({ starting = s }, enabled = idle && s.valid) { Text(stringResource(R.string.slot_run)) }
                    }
                }
            }
            if ((running ?: 0) != 0) item { Text(stringResource(R.string.slot_not_main), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = K10Orange) }
            item { Note(stringResource(R.string.slot_note_write)) }
            item { Note(stringResource(R.string.slot_note_settings)) }
            item { Note(stringResource(R.string.slot_note_power)) }
        }
    }
    writing?.let { s ->
        AlertDialog({ writing = null }, title = { Text(stringResource(R.string.slot_which, s)) }, text = {
            Column {
                release?.takeIf { it.firmware != null }?.let { r -> TextButton({ writing = null; m.writeRelease(s) }) { Text(stringResource(R.string.slot_release, r.version)) } }
                TextButton({ writing = null; file.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.slot_file)) }
            }
        }, confirmButton = {}, dismissButton = { TextButton({ writing = null }) { Text(stringResource(R.string.cancel)) } })
    }
    starting?.let { s -> Ask(stringResource(R.string.slot_run_ask, s.slot, nameOf(s)), stringResource(if (s.slot == 0) R.string.slot_run_main else R.string.slot_run_other), stringResource(R.string.slot_run), false, { starting = null }) { m.runFirmware(s.slot) } }
}

// ---- passes without the phone

@Composable
fun TakeAlongScreen(vm: RadioViewModel, back: () -> Unit) {
    val m = vm.storage
    val there by m.passes.collectAsState()
    val all by vm.upcomingPasses.collectAsState()
    val satellites by vm.satellites.collectAsState()
    val lat by vm.phoneLat.collectAsState()                 // with it comes hasPhoneFix
    val idle = rememberIdle(vm)
    var chosen by remember { mutableStateOf(emptySet<String>()) }
    var channel by remember { mutableStateOf(emptyMap<String, String>()) }
    val now = rememberMinute()
    val coming = remember(all, now) { all.filter { it.losMs > now && it.satellite.tle1.isNotEmpty() } }
    val picked = coming.filter { it.id in chosen }
    val fix = remember(lat, now) { vm.hasPhoneFix }
    fun channels(p: SatellitePass) = satellites.filter { it.noradId == p.satellite.noradId }.ifEmpty { listOf(p.satellite) }
    fun channel(p: SatellitePass): AmateurSatellite = channels(p).let { l -> l.firstOrNull { it.id == channel[p.id] } ?: l.firstOrNull { it.isSstv } ?: l[0] }

    Page(stringResource(R.string.take_title), back, { IconButton({ m.sendPasses(emptyList()) }, enabled = idle && !there.isNullOrEmpty()) { Icon(Icons.Filled.Delete, stringResource(R.string.take_clear)) } }) { p ->
        Column(Modifier.fillMaxSize().padding(p)) {
            LazyColumn(Modifier.weight(1f)) {
                item { Status(vm) }
                item { Head(stringResource(R.string.take_there)) }
                val l = there
                if (l == null) item { Button({ m.loadPasses() }, Modifier.padding(horizontal = 16.dp), enabled = idle) { Text(stringResource(R.string.take_read)) } }
                else if (l.isEmpty()) item { Note(stringResource(R.string.take_none)) }
                else items(l.size) { i ->
                    val x = l[i]
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) { Text(x.name + if (x.sstv) " · SSTV" else ""); Text(at(x.aosMs) + " – " + at(x.losMs, "HH:mm"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        Text(if (x.losMs < now) stringResource(R.string.take_past) else "${x.elevation}°", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                item { Head(stringResource(R.string.take_choose, picked.size, K10PassEntry.MOST)) }
                items(coming, key = { it.id }) { x ->
                    val on = x.id in chosen
                    val can = on || picked.size < K10PassEntry.MOST
                    val flip = { chosen = if (on) chosen - x.id else chosen + x.id }
                    Column(Modifier.fillMaxWidth().clickable(enabled = can, onClick = flip).padding(horizontal = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(on, { flip() }, enabled = can)
                            Column(Modifier.weight(1f)) { Text(x.satellite.satelliteName); Text(at(x.aosMs) + " – " + at(x.losMs, "HH:mm") + " · " + DateUtils.formatElapsedTime(x.durationSec.toLong()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            Text("${x.maxElevationDeg.roundToInt()}°", Modifier.padding(end = 8.dp), color = if (x.maxElevationDeg >= 40) K10Green else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        val ch = channels(x)
                        if (on && ch.size > 1) Column(Modifier.padding(start = 48.dp, end = 8.dp)) { Pick(stringResource(R.string.take_channel), ch.indexOf(channel(x)), ch.map { it.channelLabel }) { channel = channel + (x.id to ch[it].id) } }
                    }
                }
                item { Note(stringResource(R.string.take_note)) }
            }
            if (!fix) Text(stringResource(R.string.take_no_fix), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = K10Orange)
            Button({ m.sendPasses(picked.map { it to channel(it) }) }, Modifier.fillMaxWidth().padding(16.dp), enabled = idle && fix && picked.isNotEmpty()) { Text(stringResource(R.string.take_send, picked.size)) }
        }
    }
}
