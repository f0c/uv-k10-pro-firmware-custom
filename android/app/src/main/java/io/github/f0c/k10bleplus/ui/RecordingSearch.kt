package io.github.f0c.k10bleplus.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.f0c.k10bleplus.R
import io.github.f0c.k10bleplus.audio.AudioRecording
import io.github.f0c.k10bleplus.audio.RecordingInfo
import java.util.Locale

@Composable
internal fun RecordingFilter(q: RecordingInfo.Query, set: (RecordingInfo.Query) -> Unit, more: () -> Unit) {
    OutlinedTextField(q.text, { set(q.copy(text = it)) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.rec_search)) })
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        FilterChip(q.star, { set(q.copy(star = !q.star)) }, { Text(stringResource(R.string.rec_star)) })
        FilterChip(q.picture, { set(q.copy(picture = !q.picture)) }, { Text(stringResource(R.string.rec_picture)) })
        FilterChip(q.satellite, { set(q.copy(satellite = !q.satellite)) }, { Text(stringResource(R.string.tab_satellites)) })
        IconButton(more) {
            Icon(Icons.Filled.FilterList, stringResource(R.string.rec_more), tint = if (q.days > 0 || q.atLeast > 0 || q.sort != RecordingInfo.Sort.NEWEST) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun RecordingOptions(q: RecordingInfo.Query, set: (RecordingInfo.Query) -> Unit, done: () -> Unit) {
    val days = listOf(0, 1, 7, 30)
    val least = listOf(0, 3, 10, 60)
    AlertDialog(done, title = { Text(stringResource(R.string.rec_more)) }, text = {
        Column {
            Pick(stringResource(R.string.rec_date), days.indexOf(q.days), days.map { when (it) { 0 -> stringResource(R.string.all); 1 -> stringResource(R.string.rec_today); else -> stringResource(R.string.rec_days, it) } }) { set(q.copy(days = days[it])) }
            Pick(stringResource(R.string.act_time), least.indexOf(q.atLeast), least.map { if (it == 0) stringResource(R.string.all) else stringResource(R.string.rec_seconds, it) }) { set(q.copy(atLeast = least[it])) }
            Pick(stringResource(R.string.rec_sort), q.sort.ordinal, listOf(stringResource(R.string.rec_newest), stringResource(R.string.rec_longest), stringResource(R.string.rec_strongest))) { set(q.copy(sort = RecordingInfo.Sort.entries[it])) }
        }
    }, confirmButton = { TextButton(done) { Text(stringResource(R.string.done)) } })
}

@Composable
internal fun RecordingEditor(r: AudioRecording, done: () -> Unit, save: (RecordingInfo.Extra) -> Unit) {
    val x = r.info.extra
    var star by remember(r) { mutableStateOf(x.star) }
    var tags by remember(r) { mutableStateOf(x.tags.joinToString(" ")) }
    var note by remember(r) { mutableStateOf(x.note) }
    AlertDialog(done, title = { Text(r.title) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { Text(stringResource(R.string.rec_star), Modifier.weight(1f)); Switch(star, { star = it }) }
            OutlinedTextField(tags, { tags = it }, singleLine = true, label = { Text(stringResource(R.string.rec_tags)) })
            OutlinedTextField(note, { note = it }, label = { Text(stringResource(R.string.rec_note)) })
            val facts = listOfNotNull(x.dbm?.let { "≤ $it dBm" }, if (x.lat != null && x.lon != null) "%.4f, %.4f".format(Locale.US, x.lat, x.lon) else null).joinToString(" · ")
            if (facts.isNotEmpty()) Text(facts, style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.rec_private), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }, confirmButton = { TextButton({ save(x.copy(star = star, tags = RecordingInfo.tags(tags), note = note.trim())); done() }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(done) { Text(stringResource(R.string.cancel)) } })
}
