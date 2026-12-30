package io.github.f0c.k10bleplus.ui

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.drawable.Drawable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.f0c.k10bleplus.R
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.MapTileProviderBasic
import org.osmdroid.tileprovider.modules.TileWriter
import org.osmdroid.tileprovider.tilesource.TileSourcePolicy
import org.osmdroid.tileprovider.tilesource.XYTileSource
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.MapView
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** What to delete when the tiles have grown over the limit: the least used first, of these the longest unused. */
object TileTrim {
    const val LIMIT = 500_000_000L
    const val KEEP = 400_000_000L
    data class Tile(val path: String, val size: Long, val uses: Int, val last: Long)

    fun pick(all: List<Tile>, limit: Long = LIMIT, keep: Long = KEEP): List<Tile> {
        var sum = all.sumOf { it.size }
        if (sum <= limit) return emptyList()
        return all.sortedWith(compareBy({ it.uses }, { it.last })).takeWhile { t -> (sum > keep).also { if (it) sum -= t.size } }
    }
}

/**
 * The map: tiles that have been viewed stay on the phone by themselves, nothing to manage. No download ahead,
 * OpenStreetMap does not allow it.
 */
object MapTiles {
    private class Uses(c: Context) : SQLiteOpenHelper(c, "tile-uses.db", null, 1) {
        override fun onCreate(d: SQLiteDatabase) = d.execSQL("CREATE TABLE uses (path TEXT PRIMARY KEY, n INTEGER NOT NULL, last INTEGER NOT NULL)")
        override fun onUpgrade(d: SQLiteDatabase, a: Int, b: Int) {}
    }
    private val worker = Executors.newSingleThreadExecutor()
    private val fresh = ConcurrentHashMap<String, Int>()
    @Volatile private var seen = 0
    private var db: Uses? = null

    private class Source(name: String, zoom: Int, notice: String, vararg urls: String) : XYTileSource(
        name, 0, zoom, 256, ".png", urls, notice,
        TileSourcePolicy(2, TileSourcePolicy.FLAG_NO_BULK or TileSourcePolicy.FLAG_NO_PREVENTIVE or TileSourcePolicy.FLAG_USER_AGENT_MEANINGFUL or TileSourcePolicy.FLAG_USER_AGENT_NORMALIZED)
    ) {
        /** Every tile shown from the phone's storage comes through here. */
        override fun getDrawable(path: String?): Drawable? {
            if (path != null) {
                fresh.merge(path, 1, Int::plus)
                if (++seen % 200 == 0) worker.execute { save(); trim() }
            }
            return super.getDrawable(path)
        }
        override fun getTileURLString(i: Long) = baseUrl + MapTileIndex.getZoom(i) + "/" + MapTileIndex.getX(i) + "/" + MapTileIndex.getY(i) + ".png"
    }

    private val street = Source("OSM", 19, "© OpenStreetMap contributors", "https://tile.openstreetmap.org/")
    /** Contour lines and hill shading, made from OpenStreetMap. Free for apps that name it and download nothing ahead (opentopomap.org/about). */
    private val relief = Source("OpenTopoMap", 17, "© OpenStreetMap contributors, SRTM | © OpenTopoMap (CC-BY-SA)",
        "https://a.tile.opentopomap.org/", "https://b.tile.opentopomap.org/", "https://c.tile.opentopomap.org/")

    /** The same for every map in the app. */
    var topo by mutableStateOf(false)
        private set
    fun choose(c: Context, on: Boolean) {
        topo = on
        c.getSharedPreferences("k10_map", Context.MODE_PRIVATE).edit().putBoolean("topo", on).apply()
    }
    val credit: String get() = (if (topo) relief else street).copyrightNotice
    fun dress(m: MapView) { (if (topo) relief else street).let { if (m.tileProvider.tileSource !== it) m.setTileSource(it) } }

    fun start(c: Context) {
        topo = c.getSharedPreferences("k10_map", Context.MODE_PRIVATE).getBoolean("topo", false)
        val k = Configuration.getInstance()
        k.userAgentValue = c.packageName
        k.osmdroidBasePath = File(c.filesDir, "map")
        k.osmdroidTileCache = File(c.filesDir, "map/tiles")
        k.tileFileSystemCacheMaxBytes = Long.MAX_VALUE / 2          // osmdroid would delete the oldest: trim() does it here
        k.tileFileSystemCacheTrimBytes = Long.MAX_VALUE / 2
        db = Uses(c.applicationContext)
        worker.execute { trim() }
    }
    fun view(c: Context): MapView = MapView(c, MapTileProviderBasic(c, if (topo) relief else street, TileWriter())).apply { setMultiTouchControls(true) }

    private fun save() {
        val d = db?.writableDatabase ?: return
        val now = System.currentTimeMillis()
        d.beginTransaction()
        try {
            for (p in fresh.keys.toList()) {
                val n = fresh.remove(p) ?: continue
                val v = ContentValues().apply { put("path", p); put("n", n + uses(d, p)); put("last", now) }
                d.insertWithOnConflict("uses", null, v, SQLiteDatabase.CONFLICT_REPLACE)
            }
            d.setTransactionSuccessful()
        } finally { d.endTransaction() }
    }
    private fun uses(d: SQLiteDatabase, p: String) = d.rawQuery("SELECT n FROM uses WHERE path = ?", arrayOf(p)).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    private fun trim() {
        val d = db?.writableDatabase ?: return
        val files = Configuration.getInstance().osmdroidTileCache.walkTopDown().filter { it.isFile }.toList()
        if (files.sumOf { it.length() } <= TileTrim.LIMIT) return
        val known = HashMap<String, Pair<Int, Long>>()
        d.rawQuery("SELECT path, n, last FROM uses", null).use { while (it.moveToNext()) known[it.getString(0)] = it.getInt(1) to it.getLong(2) }
        for (t in TileTrim.pick(files.map { f -> val u = known[f.path]; TileTrim.Tile(f.path, f.length(), u?.first ?: 0, u?.second ?: f.lastModified()) })) {
            if (File(t.path).delete()) d.delete("uses", "path = ?", arrayOf(t.path))
        }
    }
}

/** Loads tiles only while the app is on the screen; let go when the map is left. */
@Composable
fun MapLife(map: MapView?) {
    val life = LocalLifecycleOwner.current.lifecycle
    val topo = MapTiles.topo
    LaunchedEffect(map, topo) { map?.let { MapTiles.dress(it) } }
    DisposableEffect(map, life) {
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) map?.onResume() else if (e == Lifecycle.Event.ON_PAUSE) map?.onPause() }
        life.addObserver(o)
        onDispose { life.removeObserver(o); map?.onPause(); map?.onDetach() }
    }
}

/** A map with who made it, as its licence asks, and the choice between streets and relief. */
@Composable
internal fun MapBox(modifier: Modifier, map: @Composable BoxScope.() -> Unit) = Box(modifier.clipToBounds()) {
    map()
    val c = LocalContext.current
    var open by remember { mutableStateOf(false) }
    Text(MapTiles.credit, Modifier.align(Alignment.TopStart).padding(end = 60.dp).background(Color.White.copy(alpha = .75f)).padding(horizontal = 4.dp, vertical = 1.dp), color = Color.Black, fontSize = 10.sp, lineHeight = 12.sp)
    Surface(Modifier.align(Alignment.TopEnd).padding(8.dp), shape = CircleShape, tonalElevation = 4.dp) {
        IconButton({ open = true }) {
            Icon(Icons.Filled.Layers, stringResource(R.string.map_kind))
            DropdownMenu(open, { open = false }) {
                for (t in listOf(false, true)) DropdownMenuItem({ Text(stringResource(if (t) R.string.map_topo else R.string.map_street)) }, { open = false; MapTiles.choose(c, t) }, trailingIcon = { if (t == MapTiles.topo) Icon(Icons.Filled.Check, null) })
            }
        }
    }
}
