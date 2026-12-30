package io.github.f0c.k10bleplus.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.f0c.k10bleplus.R
import io.github.f0c.k10bleplus.aprs.AprsIsClient
import io.github.f0c.k10bleplus.aprs.AprsIsState
import io.github.f0c.k10bleplus.protocol.AprsDirection
import io.github.f0c.k10bleplus.protocol.AprsPacket
import io.github.f0c.k10bleplus.protocol.AprsPacketType
import io.github.f0c.k10bleplus.protocol.AprsTx
import io.github.f0c.k10bleplus.store.RadioViewModel
import io.github.f0c.k10bleplus.ui.theme.K10Blue
import io.github.f0c.k10bleplus.ui.theme.K10Green
import io.github.f0c.k10bleplus.ui.theme.K10Orange
import io.github.f0c.k10bleplus.ui.theme.K10Purple
import io.github.f0c.k10bleplus.ui.theme.K10Red
import org.osmdroid.util.GeoPoint
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.platform.LocalContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MapAprsScreen(vm: RadioViewModel) {
    val bleState by vm.ble.state.collectAsState()
    var subTab by remember { mutableIntStateOf(0) }
    val subTabs = listOf(
        stringResource(R.string.aprs_sub_map),
        stringResource(R.string.aprs_sub_monitor),
        stringResource(R.string.aprs_sub_messages),
        "TNC"
    )

    var writeTo by remember { mutableStateOf("") }
    val isBusy by vm.isBusy.collectAsState()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("APRS", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    Row(
                        modifier = Modifier
                            .padding(start = 12.dp)
                            .clip(RoundedCornerShape(50))
                            .clickable { vm.setShowBleSheet(true) }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(if (bleState.isConnected) K10Green else Color.Gray))
                        Spacer(Modifier.width(4.dp))
                        Text(if (bleState.isConnected) stringResource(R.string.ble_short_on) else "BLE", style = MaterialTheme.typography.labelMedium)
                    }
                },
                actions = {
                    if (subTab == 0) {
                        var options by remember { mutableStateOf(false) }
                        val age by vm.mapMaxAgeMinutes.collectAsState()
                        val radius by vm.aprsIsRadiusKm.collectAsState()
                        IconButton({ options = true }) {
                            Icon(Icons.Filled.Tune, stringResource(R.string.map_options))
                            DropdownMenu(options, { options = false }) {
                                for (m in listOf(15, 30, 60, 180, 360, 720, 1440)) DropdownMenuItem({ Text(if (m < 60) stringResource(R.string.map_last_min, m) else stringResource(R.string.map_last_hours, m / 60)) }, { options = false; vm.setMapMaxAgeMinutes(m) }, trailingIcon = { if (m == age) Icon(Icons.Filled.Check, null) })
                                HorizontalDivider()
                                for (km in listOf(50, 150, 300, 500)) DropdownMenuItem({ Text(stringResource(R.string.map_radius, km)) }, { options = false; vm.setAprsIsRadiusKm(km); vm.renewAprsIs() }, trailingIcon = { if (km == radius) Icon(Icons.Filled.Check, null) })
                            }
                        }
                        var open by remember { mutableStateOf(false) }
                        val c = LocalContext.current
                        IconButton(onClick = { open = true }) {
                            Icon(Icons.Filled.Share, contentDescription = stringResource(R.string.share))
                            DropdownMenu(open, { open = false }) {
                                DropdownMenuItem({ Text("GPX") }, { open = false; shareGeo(c, vm.aprsExport(), "APRS", false) })
                                DropdownMenuItem({ Text("KML") }, { open = false; shareGeo(c, vm.aprsExport(), "APRS", true) })
                            }
                        }
                    }
                    if (bleState.isConnected) {
                        IconButton(onClick = { vm.syncRadioAprsLog() }, enabled = !isBusy) {
                            Icon(Icons.Filled.CloudDownload, contentDescription = stringResource(R.string.aprs_sync_radio_log))
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                subTabs.forEachIndexed { idx, label ->
                    SegmentedButton(
                        selected = subTab == idx,
                        onClick = { subTab = idx },
                        shape = SegmentedButtonDefaults.itemShape(index = idx, count = subTabs.size)
                    ) {
                        Text(label, maxLines = 1)
                    }
                }
            }

            when (subTab) {
                0 -> AprsMapBody(vm) { writeTo = it; subTab = 2 }
                1 -> AprsMonitorBody(vm)
                2 -> AprsMessagesBody(vm, writeTo) { writeTo = it }
                3 -> AprsTncBody(vm)
            }
        }
    }
}

@Composable
private fun AprsMapBody(vm: RadioViewModel, write: (String) -> Unit) {
    val packets by vm.packets.collectAsState()
    val isStations by vm.isStations.collectAsState()
    val maxAgeMin by vm.mapMaxAgeMinutes.collectAsState()
    val phoneLat by vm.phoneLat.collectAsState()
    val phoneLon by vm.phoneLon.collectAsState()
    val isState by vm.aprsIs.state.collectAsState()
    val bleState by vm.ble.state.collectAsState()

    var selectedStation by remember { mutableStateOf<AprsPacket?>(null) }
    var mapViewRef by remember { mutableStateOf<MapView?>(null) }

    val cutoff = System.currentTimeMillis() - maxAgeMin * 60_000L
    val merged = remember(isStations, packets, maxAgeMin) {
        val map = LinkedHashMap<String, AprsPacket>()
        isStations.values.filter { it.timestampMs >= cutoff && it.latitude != null && it.longitude != null }
            .forEach { map[it.mapDisplayName] = it }
        packets.filter { it.direction == AprsDirection.RX && it.timestampMs >= cutoff && it.latitude != null && it.longitude != null }
            .forEach { map[it.mapDisplayName] = it }
        map.values.toList()
    }

    var newObject by remember { mutableStateOf<GeoPoint?>(null) }
    val is2 by vm.ble.radioIs2.collectAsState()
    val canSend = bleState.isConnected && is2
    val canSendNow = androidx.compose.runtime.rememberUpdatedState(canSend)
    MapLife(mapViewRef)
    MapBox(Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                MapTiles.view(ctx).apply {
                    controller.setZoom(11.0)
                    controller.setCenter(GeoPoint(phoneLat, phoneLon))
                    mapViewRef = this
                }
            },
            update = { map ->
                if (map.tag === merged) return@AndroidView         // a station was touched, nothing else
                map.tag = merged
                map.overlays.clear()
                map.overlays.add(MapEventsOverlay(object : MapEventsReceiver {
                    override fun singleTapConfirmedHelper(p: GeoPoint) = false
                    override fun longPressHelper(p: GeoPoint): Boolean { if (canSendNow.value) newObject = p; return canSendNow.value }
                }))
                for ((_, way) in vm.aprsWays()) map.overlays.add(Polyline(map).apply {
                    setPoints(way.map { GeoPoint(it.latitude!!, it.longitude!!) })
                    outlinePaint.color = android.graphics.Color.rgb(255, 120, 0); outlinePaint.strokeWidth = 6f
                })
                merged.forEach { pkt ->
                    val lat = pkt.latitude ?: return@forEach
                    val lon = pkt.longitude ?: return@forEach
                    val marker = Marker(map).apply {
                        position = GeoPoint(lat, lon)
                        title = pkt.mapDisplayName
                        snippet = pkt.mapText
                        val sym = AprsSymbols.icon(map.context, pkt.symbolTable, pkt.symbolCode)
                        if (sym != null) { icon = sym; setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER) } else setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                        setOnMarkerClickListener { _, _ ->
                            selectedStation = pkt
                            true
                        }
                    }
                    map.overlays.add(marker)
                }
                map.invalidate()
            }
        )

        Column(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            selectedStation?.let { st ->
                Surface(shape = RoundedCornerShape(14.dp), tonalElevation = 6.dp) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(st.mapDisplayName, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                Text(
                                    if (st.direction == AprsDirection.RX) "RF" else "APRS-IS",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (st.direction == AprsDirection.RX) K10Orange else K10Blue
                                )
                            }
                            if (st.mapText.isNotEmpty()) {
                                Text(st.mapText, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                            }
                            Text(
                                String.format(Locale.US, "%.4f, %.4f", st.latitude ?: 0.0, st.longitude ?: 0.0),
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton({ write(st.source) }) { Text(stringResource(R.string.map_write)) }
                        IconButton(onClick = { selectedStation = null }) {
                            Icon(Icons.Filled.Close, contentDescription = "Close")
                        }
                    }
                }
            }

            AprsTxLine(vm, true)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FloatingActionButton(
                    onClick = {
                        vm.refreshPhoneLocation()
                        mapViewRef?.controller?.animateTo(GeoPoint(phoneLat, phoneLon))
                    },
                    modifier = Modifier.size(44.dp)
                ) {
                    Icon(Icons.Filled.MyLocation, contentDescription = "Center")
                }

                Surface(
                    shape = RoundedCornerShape(50),
                    tonalElevation = 4.dp,
                    modifier = Modifier.clickable {
                        val center = mapViewRef?.mapCenter
                        vm.connectAprsIs(center?.latitude ?: phoneLat, center?.longitude ?: phoneLon)
                    }
                ) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(if (isState == AprsIsState.LOGGED) K10Green else Color.Gray))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (isState == AprsIsState.LOGGED) stringResource(R.string.aprs_is_online, merged.size)
                            else stringResource(R.string.aprs_connect_is),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
                if (canSend) {
                    val tx by vm.aprsTx.collectAsState()
                    Spacer(Modifier.weight(1f))
                    Button({ vm.sendAprsBeacon() }, enabled = tx?.busy != true) { Text(stringResource(R.string.atx_beacon), maxLines = 1) }
                }
            }
        }
    }
    newObject?.let { p -> AprsObjectDialog(vm, p.latitude, p.longitude) { newObject = null } }
}

@Composable
private fun AprsMonitorBody(vm: RadioViewModel) {
    val packets by vm.packets.collectAsState()
    var filter by remember { mutableStateOf<AprsPacketType?>(null) }
    val filtered = remember(packets, filter) {
        if (filter == null) packets else packets.filter { it.type == filter }
    }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    Column(Modifier.fillMaxSize()) {
        LazyRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            item {
                FilterChip(selected = filter == null, onClick = { filter = null }, label = { Text(stringResource(R.string.all)) })
            }
            items(AprsPacketType.entries) { t ->
                FilterChip(selected = filter == t, onClick = { filter = t }, label = { Text(t.label) })
            }
        }

        if (filtered.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.aprs_no_packets), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(filtered, key = { it.id }) { pkt ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            val badgeColor = when (pkt.direction) {
                                AprsDirection.RX -> K10Green
                                AprsDirection.TX -> K10Blue
                                AprsDirection.NET -> K10Purple
                            }
                            Surface(shape = RoundedCornerShape(4.dp), color = badgeColor.copy(alpha = 0.2f)) {
                                Text(
                                    pkt.direction.label,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = badgeColor,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                            Text(pkt.source, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(6.dp))
                            Text(pkt.type.label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.weight(1f))
                            Text(timeFmt.format(Date(pkt.timestampMs)), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(pkt.tnc2Line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun AprsMessagesBody(vm: RadioViewModel, to: String, setTo: (String) -> Unit) {
    val packets by vm.packets.collectAsState()
    val acked = remember(packets) { AprsTx.acknowledged(packets) }
    val messages = remember(packets) { packets.filter { it.type == AprsPacketType.MESSAGE } }
    val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.US) }

    Column(Modifier.fillMaxSize()) {
        if (messages.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.aprs_no_messages), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(messages, key = { it.id }) { m ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
                        Row(Modifier.fillMaxWidth()) {
                            Text("${m.source} -> ${m.messageTo ?: "?"}", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.weight(1f))
                            Text(timeFmt.format(Date(m.timestampMs)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(m.messageText ?: m.info, style = MaterialTheme.typography.bodyMedium)
                        if (m.direction == AprsDirection.TX && m.messageId != null) {
                            val got = "${m.messageTo?.uppercase(Locale.US)}|${m.messageId}" in acked
                            Text(stringResource(if (got) R.string.atx_acked else R.string.atx_unacked), style = MaterialTheme.typography.labelSmall, color = if (got) K10Green else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    HorizontalDivider()
                }
            }
        }

        AprsCompose(vm, to, setTo)
    }
}

@Composable
private fun AprsTncBody(vm: RadioViewModel) {
    val bleState by vm.ble.state.collectAsState()
    val isBusy by vm.isBusy.collectAsState()
    val rxCount by vm.tncRxCount.collectAsState()
    val txCount by vm.tncTxCount.collectAsState()
    val igateEnabled by vm.igateEnabled.collectAsState()
    val igateCall by vm.igateCallsign.collectAsState()
    val igateServer by vm.igateServer.collectAsState()
    val isState by vm.aprsIs.state.collectAsState()
    val isVerified by vm.aprsIs.verified.collectAsState()
    val isRx by vm.aprsIs.rxCount.collectAsState()
    val isGated by vm.aprsIs.gatedCount.collectAsState()
    val isErr by vm.aprsIs.lastError.collectAsState()
    val aprsCfg by vm.aprsConfig.collectAsState()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.aprs_rf_frames))
                    Text("RX $rxCount / TX $txCount", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = { vm.syncRadioAprsLog() },
                    enabled = bleState.isConnected && !isBusy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.aprs_sync_radio_log))
                }
            }
        }

        val is2 by vm.ble.radioIs2.collectAsState()
        if (bleState.isConnected && is2) Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val tx by vm.aprsTx.collectAsState()
                var raw by remember { mutableStateOf("") }
                AprsTxLine(vm)
                OutlinedTextField(raw, { t -> raw = t.filter { it.code >= 32 }.take(120) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.atx_raw)) }, placeholder = { Text(">Status") }, textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
                Button({ vm.sendAprsInfo(raw) }, Modifier.fillMaxWidth(), enabled = tx?.busy != true && raw.isNotEmpty()) { Text(stringResource(R.string.atx_raw_send)) }
            }
        }

        Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("APRS-IS (:14580)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.aprs_igate_toggle), modifier = Modifier.weight(1f))
                    Switch(checked = igateEnabled, onCheckedChange = { vm.setIgateEnabled(it) })
                }
                OutlinedTextField(
                    value = igateCall,
                    onValueChange = { vm.setIgateCallsign(it) },
                    label = { Text(stringResource(R.string.aprs_is_callsign)) },
                    placeholder = { Text(aprsCfg.fullCallsign) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Passcode")
                    Text("${AprsIsClient.passcode(vm.effectiveIgateCallsign())}", fontFamily = FontFamily.Monospace)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.aprs_is_stats))
                    Text("$isGated / $isRx", fontFamily = FontFamily.Monospace)
                }
                val servers = listOf("auto", "rotate.aprs2.net", "china.aprs2.net", "asia.aprs2.net", "euro.aprs2.net", "noam.aprs2.net")
                Pick(stringResource(R.string.aprs_server), servers.indexOf(igateServer), servers.mapIndexed { i, n -> if (i == 0) stringResource(R.string.aprs_server_auto) else n }) { vm.setIgateServer(servers[it]); vm.renewAprsIs() }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.status))
                    Text(
                        if (isState == AprsIsState.LOGGED) "${if (isVerified) "Verified" else "Read-only"} · $igateServer" else isState.name,
                        color = if (isState == AprsIsState.LOGGED) K10Green else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (!isErr.isNullOrEmpty()) {
                    Text(isErr!!, style = MaterialTheme.typography.bodySmall, color = K10Red)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = { vm.connectAprsIs() }, modifier = Modifier.weight(1f)) {
                        Text(if (isState == AprsIsState.LOGGED) stringResource(R.string.reconnect) else stringResource(R.string.connect))
                    }
                    if (isState != AprsIsState.OFF) {
                        OutlinedButton(onClick = { vm.aprsIs.disconnect() }) {
                            Text(stringResource(R.string.disconnect), color = K10Red)
                        }
                    }
                }
            }
        }
    }
}
