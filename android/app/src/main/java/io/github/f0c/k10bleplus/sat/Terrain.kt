package io.github.f0c.k10bleplus.sat

import org.json.JSONObject
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/**
 * How high the hills and houses around a place stand in each direction, and what of a pass is left.
 * Heights: AWS Terrain Tiles (Terrarium PNG, zoom 11); houses: OpenStreetMap. No download here.
 */
object Terrain {
    const val ZOOM = 11
    const val RADIUS_M = 25_000.0
    /** The antenna in the hand, above the ground. */
    const val EYE_M = 2.0
    /** 4/3 of the Earth's: the air bends radio waves. */
    const val EARTH_R = 6_371_000.0 * 4 / 3
    private const val M_DEG = 111_320.0
    private const val RAD = PI / 180

    data class Key(val z: Int, val x: Int, val y: Int)

    fun tileXY(lat: Double, lon: Double, z: Int): Pair<Double, Double> {
        val n = (1 shl z).toDouble()
        return (lon + 180) / 360 * n to (1 - asinh(tan(lat * RAD)) / PI) / 2 * n
    }
    fun tiles(lat: Double, lon: Double, radiusM: Double = RADIUS_M, z: Int = ZOOM): List<Key> {
        val dLat = radiusM / M_DEG; val dLon = radiusM / (M_DEG * cos(lat * RAD))
        val (x0, y0) = tileXY(lat + dLat, lon - dLon, z); val (x1, y1) = tileXY(lat - dLat, lon + dLon, z)
        return (y0.toInt()..y1.toInt()).flatMap { y -> (x0.toInt()..x1.toInt()).map { Key(z, it, y) } }
    }
    fun terrarium(rgb: Int): Float = (rgb shr 16 and 255) * 256f + (rgb shr 8 and 255) + (rgb and 255) / 256f - 32768f

    /** 256 x 256 heights in metres a tile. */
    class Grid(val tiles: Map<Key, FloatArray>, private val z: Int = ZOOM) {
        /** null: that tile is missing. */
        fun elevation(lat: Double, lon: Double): Double? {
            val (tx, ty) = tileXY(lat, lon, z)
            val px = tx * 256 - 0.5; val py = ty * 256 - 0.5
            val x = floor(px).toInt(); val y = floor(py).toInt(); val fx = px - x; val fy = py - y
            fun at(a: Int, b: Int): Double? = tiles[Key(z, Math.floorDiv(a, 256), Math.floorDiv(b, 256))]?.let { it[Math.floorMod(b, 256) * 256 + Math.floorMod(a, 256)].toDouble() }
            val a = at(x, y) ?: return null; val b = at(x + 1, y) ?: return null; val c = at(x, y + 1) ?: return null; val d = at(x + 1, y + 1) ?: return null
            return (a * (1 - fx) + b * fx) * (1 - fy) + (c * (1 - fx) + d * fx) * fy
        }
    }

    /** For each degree, clockwise from north: the elevation of what blocks the view, and how far away that is. */
    class Horizon(val el: DoubleArray = DoubleArray(360) { -90.0 }, val dist: DoubleArray = DoubleArray(360)) {
        fun at(az: Double): Double {
            val a = az.mod(360.0); val i = a.toInt() % 360; val f = a - floor(a)
            return el[i] * (1 - f) + el[(i + 1) % 360] * f
        }
        /** The higher one in each direction. */
        fun with(o: Horizon?): Horizon {
            if (o == null) return this
            val r = Horizon(el.copyOf(), dist.copyOf())
            for (i in 0 until 360) if (o.el[i] > el[i]) { r.el[i] = o.el[i]; r.dist[i] = o.dist[i] }
            return r
        }
        internal fun raise(i: Int, e: Double, d: Double) { if (e > el[i]) { el[i] = e; dist[i] = d } }
    }

    fun horizon(lat: Double, lon: Double, groundM: Double, elevation: (Double, Double) -> Double?): Horizon {
        val ds = generateSequence(60.0) { it + max(30.0, it * 0.02) }.takeWhile { it <= RADIUS_M }.toList()
        val mLon = M_DEG * cos(lat * RAD); val eye = groundM + EYE_M; val h = Horizon()
        for (az in 0 until 360) {
            val n = cos(az * RAD) / M_DEG; val e = sin(az * RAD) / mLon
            for (d in ds) { val t = elevation(lat + d * n, lon + d * e) ?: continue; h.raise(az, atan2(t - d * d / (2 * EARTH_R) - eye, d) / RAD, d) }
        }
        return h
    }

    data class Sample(val ms: Long, val az: Double, val el: Double, val visible: Boolean)
    class Visibility(val samples: List<Sample>, val stepSec: Double) {
        val aboveSec = samples.size * stepSec
        val visibleSec = samples.count { it.visible } * stepSec
        val longestSec: Double = run { var best = 0; var n = 0; for (s in samples) { n = if (s.visible) n + 1 else 0; best = max(best, n) }; best * stepSec }
        val first: Long? = samples.firstOrNull { it.visible }?.ms
        val last: Long? = samples.lastOrNull { it.visible }?.ms
    }
    fun visibility(fromMs: Long, toMs: Long, horizon: Horizon?, stepSec: Int = 5, look: (Long) -> Pair<Double, Double>?): Visibility =
        Visibility((fromMs..toMs step stepSec * 1000L).mapNotNull { t -> look(t)?.takeIf { it.second > 0 }?.let { (a, e) -> Sample(t, a, e, e > (horizon?.at(a) ?: 0.0)) } }, stepSec.toDouble())

    fun destination(lat: Double, lon: Double, az: Double, m: Double) = lat + m * cos(az * RAD) / M_DEG to lon + m * sin(az * RAD) / (M_DEG * cos(lat * RAD))

    // ---- houses

    const val HOUSES_M = 800
    const val FLOOR_M = 3.0
    /** [ring]: latitude and longitude of its corners; [height] null: OpenStreetMap does not say. */
    class House(val ring: List<Pair<Double, Double>>, val height: Double?)

    fun query(lat: Double, lon: Double): String {
        val a = String.format(Locale.US, "%d,%.6f,%.6f", HOUSES_M, lat, lon)
        return "[out:json][timeout:60];(way[\"building\"](around:$a);relation[\"building\"](around:$a););out tags geom;"
    }
    private fun number(s: String?): Double? = s?.trim()?.lowercase()?.replace("m", "")?.split(';')?.first()?.trim()?.toDoubleOrNull()?.takeIf { it > 0 }
    fun houses(json: String): List<House> {
        val e = JSONObject(json).getJSONArray("elements"); val out = ArrayList<House>()
        for (i in 0 until e.length()) {
            val x = e.getJSONObject(i); val t = x.optJSONObject("tags")
            val h = number(t?.optString("height")) ?: number(t?.optString("building:levels"))?.let { it * FLOOR_M }
            fun ring(o: JSONObject) {
                val g = o.optJSONArray("geometry") ?: return
                if (g.length() >= 3) out += House((0 until g.length()).map { g.getJSONObject(it).let { p -> p.getDouble("lat") to p.getDouble("lon") } }, h)
            }
            if (x.optString("type") == "way") ring(x)
            else x.optJSONArray("members")?.let { m -> for (k in 0 until m.length()) m.getJSONObject(k).let { if (it.optString("role") == "outer") ring(it) } }
        }
        return out
    }
    fun inside(lat: Double, lon: Double, h: House): Boolean {
        var r = false
        for (k in h.ring.indices) { val (a, b) = h.ring[k]; val (c, d) = h.ring[(k + h.ring.size - 1) % h.ring.size]; if ((a > lat) != (c > lat) && lon < (d - b) * (lat - a) / (c - a) + b) r = !r }
        return r
    }
    /** [unknownM]: height of the houses without one, 0 leaves them out. */
    fun houseHorizon(lat: Double, lon: Double, groundM: Double, houses: List<House>, unknownM: Double, ground: (Double, Double) -> Double?): Horizon {
        val mLon = M_DEG * cos(lat * RAD); val eye = groundM + EYE_M; val out = Horizon()
        for (b in houses) {
            val h = b.height ?: unknownM
            if (h <= 0) continue
            val top = (ground(b.ring.sumOf { it.first } / b.ring.size, b.ring.sumOf { it.second } / b.ring.size) ?: groundM) + h
            val p = b.ring.map { (it.second - lon) * mLon to (it.first - lat) * M_DEG }            // metres east, north
            for (k in p.indices) {
                val (px, py) = p[k]; val (qx, qy) = p[(k + 1) % p.size]; val dx = qx - px; val dy = qy - py
                val from = atan2(px, py) / RAD
                var span = atan2(qx, qy) / RAD - from
                if (span > 180) span -= 360 else if (span < -180) span += 360
                if (abs(span) >= 179) continue                                  // the wall goes right through the place
                var az = ceil(min(from, from + span)); val end = max(from, from + span)
                while (az <= end) {
                    val ux = sin(az * RAD); val uy = cos(az * RAD); val den = ux * dy - uy * dx
                    if (abs(den) > 1e-9) {
                        val t = (px * dy - py * dx) / den; val s = (px * uy - py * ux) / den    // metres along the view, place on the wall
                        if (t > 1 && s in -1e-9..1 + 1e-9) out.raise(az.toInt().mod(360), atan2(top - t * t / (2 * EARTH_R) - eye, t) / RAD, t)
                    }
                    az++
                }
            }
        }
        return out
    }
    fun degree(az: Double) = az.roundToInt().mod(360)
}
