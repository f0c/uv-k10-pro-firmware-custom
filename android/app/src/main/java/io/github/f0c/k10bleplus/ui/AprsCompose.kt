package io.github.f0c.k10bleplus.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import io.github.f0c.k10bleplus.R
import io.github.f0c.k10bleplus.protocol.AprsTx
import io.github.f0c.k10bleplus.protocol.utf8Prefix
import io.github.f0c.k10bleplus.store.RadioViewModel
import io.github.f0c.k10bleplus.ui.theme.K10Green
import io.github.f0c.k10bleplus.ui.theme.K10Red
import java.util.Locale
import kotlin.math.abs
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AssistChip

/** What becomes of the frame the radio was given. */
@Composable
internal fun AprsTxLine(vm: RadioViewModel, card: Boolean = false) {
    val n = vm.aprsTx.collectAsState().value ?: return
    val c = LocalContext.current
    @Composable fun line() = Text(n.text.get(c), Modifier.padding(if (card) 8.dp else 0.dp), style = MaterialTheme.typography.bodySmall, color = if (n.text.failed) K10Red else if (n.busy) MaterialTheme.colorScheme.onSurfaceVariant else K10Green)
    if (card) Surface(shape = RoundedCornerShape(8.dp), tonalElevation = 4.dp) { line() } else line()
}

/** A message for the radio to send. */
@Composable
internal fun AprsCompose(vm: RadioViewModel, to: String, setTo: (String) -> Unit) {
    val link by vm.ble.state.collectAsState()
    val is2 by vm.ble.radioIs2.collectAsState()
    val tx by vm.aprsTx.collectAsState()
    var text by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().imePadding().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!link.isConnected || !is2) { Text(stringResource(R.string.atx_need), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant); return@Column }
        AprsTxLine(vm)
        val mhz by vm.currentTuneMHz.collectAsState()
        val lat by vm.phoneLat.collectAsState()
        val lon by vm.phoneLon.collectAsState()
        val ready = listOfNotNull(
            if (vm.hasPhoneFix) R.string.atx_q_where to "QTH %.4f%s %.4f%s".format(Locale.US, abs(lat), if (lat >= 0) "N" else "S", abs(lon), if (lon >= 0) "E" else "W") else null,
            R.string.atx_q_signal to "UR SIG 59 Q5", R.string.atx_q_listen to "QRV %.3fMHz".format(Locale.US, mhz), R.string.atx_q_got to "QSL RGR", R.string.atx_q_73 to "TNX QSO 73")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) { for ((n, t) in ready) AssistChip({ text = t }, { Text(stringResource(n)) }) }
        OutlinedTextField(to, { t -> setTo(t.uppercase(Locale.US).filter { it in 'A'..'Z' || it in '0'..'9' || it == '-' }.take(9)) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.atx_to)) }, keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(text, { text = String(it.utf8Prefix(AprsTx.MESSAGE)) }, Modifier.weight(1f), singleLine = true, label = { Text(stringResource(R.string.atx_text)) })
            Button({ val t = text; text = ""; vm.sendAprsMessage(to, t) { ok -> if (!ok && text.isEmpty()) text = t } }, enabled = tx?.busy != true && to.isNotBlank() && text.isNotBlank()) { Text(stringResource(R.string.atx_send)) }
        }
    }
}

@Composable
internal fun AprsObjectDialog(vm: RadioViewModel, lat: Double, lon: Double, close: () -> Unit) {
    val symbols = listOf("/;" to R.string.obj_camp, "/+" to R.string.obj_aid, "/c" to R.string.obj_post, "/r" to R.string.obj_repeater, "/#" to R.string.obj_digi, "/-" to R.string.obj_house, "/[" to R.string.obj_person, "\\P" to R.string.obj_parking, "/!" to R.string.obj_warning)
    var name by remember { mutableStateOf("") }
    var symbol by remember { mutableStateOf(0) }
    var comment by remember { mutableStateOf("") }
    var alive by remember { mutableStateOf(true) }
    val tx by vm.aprsTx.collectAsState()
    AlertDialog(close, title = { Text(stringResource(R.string.obj_title)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("%.5f, %.5f".format(Locale.US, lat, lon), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(name, { t -> name = t.filter { it.code in 32..126 && it !in ";*_" }.take(9) }, singleLine = true, label = { Text(stringResource(R.string.obj_name)) })
            Pick(stringResource(R.string.sta_symbol), symbol, symbols.map { "${stringResource(it.second)} ${it.first}" }) { symbol = it }
            OutlinedTextField(comment, { t -> comment = t.filter { it.code in 32..126 }.take(43) }, singleLine = true, label = { Text(stringResource(R.string.obj_comment)) })
            Row(verticalAlignment = Alignment.CenterVertically) { Text(stringResource(R.string.obj_alive), Modifier.weight(1f)); Switch(alive, { alive = it }) }
            Text(stringResource(R.string.obj_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }, confirmButton = { TextButton({ vm.sendAprsObject(name, lat, lon, symbols[symbol].first, comment, alive); close() }, enabled = tx?.busy != true && name.isNotBlank()) { Text(stringResource(R.string.atx_send)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
}
