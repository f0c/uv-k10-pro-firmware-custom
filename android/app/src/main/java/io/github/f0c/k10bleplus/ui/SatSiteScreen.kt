package io.github.f0c.k10bleplus.ui

import android.content.Context
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.f0c.k10bleplus.R
import io.github.f0c.k10bleplus.sat.AmateurSatellite
import io.github.f0c.k10bleplus.sat.PassQuality
import io.github.f0c.k10bleplus.sat.SatelliteEngine
import io.github.f0c.k10bleplus.sat.SatellitePass
import io.github.f0c.k10bleplus.sat.Terrain
import io.github.f0c.k10bleplus.sat.TerrainStore
import io.github.f0c.k10bleplus.ui.theme.K10Orange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private data class Spot(val name: String, val lat: Double, val lon: Double)
private class Ground(val lat: Double, val lon: Double, val grid: Terrain.Grid, val houses: List<Terrain.House>?, val failed: Boolean)
private class Found(val height: Double, val hills: Terrain.Horizon, val built: Terrain.Horizon?, val seen: Terrain.Visibility, val quality: PassQuality, val indoors: Boolean, val count: Int, val known: Int)

private fun work(g: Ground, sat: AmateurSatellite, p: SatellitePass, houses: Boolean, floors: Int): Found? {
    val h = g.grid.elevation(g.lat, g.lon) ?: return null
    val hills = Terrain.horizon(g.lat, g.lon, h, g.grid::elevation)
    val l = if (houses) g.houses else null
    val built = l?.let { Terrain.houseHorizon(g.lat, g.lon, h, it, floors * Terrain.FLOOR_M, g.grid::elevation) }
    val v = Terrain.visibility(p.aosMs, p.losMs, hills.with(built)) { t -> SatelliteEngine.lookAngle(sat, t, g.lat, g.lon)?.let { it.azimuthDeg to it.elevationDeg } }
    return Found(h, hills, built, v, PassQuality.rate(v), l?.any { Terrain.inside(g.lat, g.lon, it) } == true, l?.size ?: 0, l?.count { it.height != null } ?: 0)
}

@Composable
fun qualityName(g: PassQuality.Grade) = stringResource(when (g) { PassQuality.Grade.EXCELLENT -> R.string.site_excellent; PassQuality.Grade.GOOD -> R.string.site_good; PassQuality.Grade.FAIR -> R.string.site_fair; PassQuality.Grade.POOR -> R.string.site_poor })

/** Tap a place: what of this pass can be seen from the ground there, over the hills and houses around. */
@Composable
fun SatSiteScreen(sat: AmateurSatellite, pass: SatellitePass, lat: Double, lon: Double, back: () -> Unit) {
    val c = LocalContext.current
    val store = remember { TerrainStore(c.applicationContext) }
    val prefs = remember { c.getSharedPreferences("k10_sites", Context.MODE_PRIVATE) }
    var spots by remember {
        mutableStateOf<List<Spot>>(try { JSONArray(prefs.getString("spots", "[]") ?: "[]").let { a -> List(a.length()) { a.getJSONObject(it).let { o -> Spot(o.getString("name"), o.getDouble("lat"), o.getDouble("lon")) } } } } catch (_: Exception) { emptyList() })
    }
    fun keep(l: List<Spot>) { spots = l; prefs.edit().putString("spots", JSONArray(l.map { JSONObject().put("name", it.name).put("lat", it.lat).put("lon", it.lon) }).toString()).apply() }
    val mine = remember { GeoPoint(lat, lon) }              // where the phone was when the page was opened
    var site by remember { mutableStateOf(mine) }
    var fly by remember { mutableIntStateOf(0) }
    var houses by remember { mutableStateOf(prefs.getBoolean("houses", true)) }
    var floors by remember { mutableIntStateOf(prefs.getInt("floors", 6)) }
    var ground by remember { mutableStateOf<Ground?>(null) }
    var found by remember { mutableStateOf<Found?>(null) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(site, houses) {
        val old = ground?.takeIf { it.lat == site.latitude && it.lon == site.longitude }
        if (old != null && (!houses || old.houses != null)) { busy = false; return@LaunchedEffect }
        error = null; busy = true
        if (old == null) { ground = null; found = null }
        try {
            val g = old?.grid ?: store.grid(site.latitude, site.longitude)
            ground = Ground(site.latitude, site.longitude, g, null, false)              // the houses may take half a minute: the hills first
            if (houses) {
                val l = try { store.houses(site.latitude, site.longitude) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                ground = Ground(site.latitude, site.longitude, g, l, l == null)
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message ?: "" }
        busy = false
    }
    LaunchedEffect(ground, houses, floors) { found = ground?.let { g -> withContext(Dispatchers.Default) { work(g, sat, pass, houses, floors) } } }

    val star = spots.firstOrNull { it.lat == site.latitude && it.lon == site.longitude }
    Page(stringResource(R.string.site_title), back, {
        IconButton({ menu = true }) {
            Icon(Icons.Filled.Star, stringResource(R.string.site_places))
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text(stringResource(R.string.site_mine)) }, { menu = false; site = mine; fly++ })
                for (s in spots) DropdownMenuItem({ Text("★ " + s.name) }, { menu = false; site = GeoPoint(s.lat, s.lon); fly++ })
                if (star == null) DropdownMenuItem({ Text(stringResource(R.string.site_keep)) }, { menu = false; naming = "%.4f, %.4f".format(Locale.US, site.latitude, site.longitude) })
                else DropdownMenuItem({ Text(stringResource(R.string.site_forget)) }, { menu = false; keep(spots - star) })
            }
        }
    }) { p ->
        Column(Modifier.fillMaxSize().padding(p)) {
            var map by remember { mutableStateOf<MapView?>(null) }
            MapLife(map)
            val f = found
            MapBox(Modifier.weight(1f).fillMaxWidth()) { AndroidView({ x -> MapTiles.view(x).apply { map = this; controller.setZoom(15.0); controller.setCenter(mine) } }, Modifier.fillMaxSize()) { m ->
                if (m.getTag(R.id.site_fly) != fly) { m.setTag(R.id.site_fly, fly); m.controller.animateTo(site) }
                val drawn = listOf(site, f, spots)
                if (m.tag == drawn) return@AndroidView              // a menu, a name being typed: nothing on the map
                m.tag = drawn
                val all = f?.let { it.hills.with(it.built) }
                m.overlays.clear()
                m.overlays.add(MapEventsOverlay(object : MapEventsReceiver {
                    override fun singleTapConfirmedHelper(q: GeoPoint): Boolean { site = q; return true }
                    override fun longPressHelper(q: GeoPoint) = false
                }))
                f?.seen?.samples?.forEachIndexed { i, s ->
                    if (i % 6 != 0) return@forEachIndexed                       // every 30 s
                    val e = Terrain.destination(site.latitude, site.longitude, s.az, if (s.visible) 1500.0 else all!!.dist[Terrain.degree(s.az)].coerceAtLeast(40.0))
                    m.overlays.add(Polyline(m).apply { setPoints(listOf(site, GeoPoint(e.first, e.second))); outlinePaint.color = if (s.visible) AndroidColor.rgb(46, 160, 67) else AndroidColor.RED; outlinePaint.strokeWidth = 7f; setOnClickListener { _, _, _ -> false } })
                }
                for (s in spots) if (s != star) m.overlays.add(Marker(m).apply { position = GeoPoint(s.lat, s.lon); alpha = .6f; setOnMarkerClickListener { _, _ -> site = GeoPoint(s.lat, s.lon); true } })
                m.overlays.add(Marker(m).apply { position = site; setOnMarkerClickListener { _, _ -> true } })
                m.invalidate()
            } }
            Column(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(star?.name ?: stringResource(if (site == mine) R.string.site_mine else R.string.site_chosen), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    f?.let { Text(stringResource(R.string.site_height, it.height.roundToInt()), style = MaterialTheme.typography.bodySmall) }
                }
                error?.let { Text(stringResource(R.string.site_no_terrain, it), color = K10Orange, style = MaterialTheme.typography.bodySmall) }
                f?.let { r ->
                    fun dur(s: Double) = "%d:%02d".format(Locale.US, s.toInt() / 60, s.toInt() % 60)
                    val percent = if (r.seen.aboveSec > 0) (r.seen.visibleSec / r.seen.aboveSec * 100).roundToInt() else 0
                    Text(qualityName(r.quality.grade) + " · " + stringResource(R.string.site_seen, dur(r.seen.visibleSec), percent, r.quality.peakElDeg.roundToInt()), fontWeight = FontWeight.SemiBold)
                    if (r.seen.first != null && r.seen.last != null) { val t = SimpleDateFormat("HH:mm:ss", Locale.US); Text(stringResource(R.string.site_from_to, t.format(Date(r.seen.first)), t.format(Date(r.seen.last)), dur(r.seen.longestSec)), style = MaterialTheme.typography.bodySmall) }
                    val ways = r.seen.samples.map { Terrain.degree(it.az) }.distinct()
                    @Composable fun top(h: Terrain.Horizon?, name: Int) {
                        val i = h?.let { x -> ways.maxByOrNull { x.el[it] } } ?: return
                        if (h.el[i] >= .5) Text(stringResource(name, h.el[i].roundToInt(), i, if (h.dist[i] >= 1000) "%.1f km".format(Locale.US, h.dist[i] / 1000) else "%.0f m".format(Locale.US, h.dist[i])), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    top(r.hills, R.string.site_hill); top(r.built, R.string.site_house)
                    if (r.indoors) Text(stringResource(R.string.site_indoors), color = K10Orange, style = MaterialTheme.typography.bodySmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically) { Text(stringResource(R.string.site_houses), Modifier.weight(1f)); Switch(houses, { houses = it; prefs.edit().putBoolean("houses", it).apply() }) }
                if (houses) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.site_floors, floors), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        fun set(n: Int) { floors = n.coerceIn(0, 40); prefs.edit().putInt("floors", floors).apply() }
                        TextButton({ set(floors - 1) }) { Text("−") }; TextButton({ set(floors + 1) }) { Text("+") }
                    }
                    ground?.let { g -> Text(if (g.failed) stringResource(R.string.site_houses_failed) else if (g.houses == null) stringResource(R.string.site_houses_wait) else stringResource(R.string.site_houses_count, f?.count ?: 0, f?.known ?: 0), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                Text(stringResource(R.string.site_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    naming?.let { n ->
        AlertDialog({ naming = null }, title = { Text(stringResource(R.string.site_keep)) }, text = { OutlinedTextField(n, { naming = it }, singleLine = true, label = { Text(stringResource(R.string.tr_name)) }) },
            confirmButton = { TextButton({ keep(spots + Spot(n.trim().ifEmpty { "–" }, site.latitude, site.longitude)); naming = null }) { Text(stringResource(R.string.save)) } }, dismissButton = { TextButton({ naming = null }) { Text(stringResource(R.string.cancel)) } })
    }
}
