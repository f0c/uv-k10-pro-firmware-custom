package io.github.f0c.k10bleplus.protocol

import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** The way the radio records by itself (App/app/k10_track.c): 14 sectors at 0x332000, 16 bytes a point, a ring. */
data class TrackPoint(val utc: Long, val lat: Double, val lon: Double, val alt: Int, val kmh: Int, val first: Boolean) {
    companion object {
        const val AT = 0x332000L
        const val SECTORS = 14
        const val SECTOR = 4096
        const val SIZE = 16

        fun decode(b: ByteArray, at: Int = 0): TrackPoint? {
            if (at + SIZE > b.size) return null
            val tag = b[at + 15].toInt() and 0xFF
            if (tag != 0xA5 && tag != 0xA6) return null
            val la = b.readU32LE(at + 4).toInt() / 1e6
            val lo = b.readU32LE(at + 8).toInt() / 1e6
            if (abs(la) > 90 || abs(lo) > 180) return null
            return TrackPoint(b.readU32LE(at), la, lo, b.readS16LE(at + 12), b[at + 14].toInt() and 0xFF, tag == 0xA6)
        }
        fun decodeAll(b: ByteArray): List<TrackPoint> = (0..b.size - SIZE step SIZE).mapNotNull { decode(b, it) }

        /** Sectors to read, newest first, from the first point of each; [since]: the phone has all up to then. */
        fun order(heads: List<TrackPoint?>, since: Long?): List<Int> {
            val new = heads.indices.filter { heads[it] != null }.sortedByDescending { heads[it]!!.utc }
            val i = if (since == null) -1 else new.indexOfFirst { heads[it]!!.utc <= since }
            return if (i < 0) new else new.take(i + 1)
        }
        fun merge(a: List<TrackPoint>, b: List<TrackPoint>) = (a + b).sortedBy { it.utc }.distinctBy { it.utc }
        fun metres(a: TrackPoint, b: TrackPoint): Double {
            val r = PI / 180
            val x = (b.lon - a.lon) * r * cos((a.lat + b.lat) / 2 * r)
            val y = (b.lat - a.lat) * r
            return sqrt(x * x + y * y) * 6_371_000
        }
    }
}

/** One trip: half an hour without a point ends it; where the fix was lost it is in pieces. */
data class Trip(val pieces: List<List<TrackPoint>>) {
    val points get() = pieces.flatten()
    val start get() = pieces.first().first().utc
    val end get() = pieces.last().last().utc
    val metres get() = pieces.sumOf { p -> p.zipWithNext { a, b -> TrackPoint.metres(a, b) }.sum() }
    val top get() = points.maxOf { it.kmh }

    companion object {
        fun split(p: List<TrackPoint>): List<Trip> {
            val out = mutableListOf<MutableList<MutableList<TrackPoint>>>()
            var last: Long? = null
            for (x in p) {
                if (last == null || x.utc - last > 1800) out += mutableListOf(mutableListOf(x))
                else if (x.first) out.last() += mutableListOf(x)
                else out.last().last() += x
                last = x.utc
            }
            return out.map { Trip(it) }.reversed()
        }
    }
}

/** Waypoints: one sector at 0x331000, 128 x 32 bytes. The radio fills free records, the phone writes the sector whole. */
data class Waypoint(val name: String, val lat: Double, val lon: Double, val utc: Long) {
    companion object {
        const val AT = 0x331000L
        const val MOST = 128
        const val SIZE = 32

        fun decode(b: ByteArray): List<Waypoint> = (0..minOf(b.size, MOST * SIZE) - SIZE step SIZE).mapNotNull { i ->
            if (b[i] != 0xA5.toByte()) return@mapNotNull null
            val la = b.readU32LE(i + 8).toInt() / 1e6
            val lo = b.readU32LE(i + 12).toInt() / 1e6
            if (abs(la) > 90 || abs(lo) > 180) null
            else Waypoint(b.readCString(i + 16, 16), la, lo, b.readU32LE(i + 4).let { if (it == 0xFFFFFFFFL) 0 else it })
        }
        fun encode(w: List<Waypoint>): ByteArray {
            val o = ByteArrayOutputStream()
            for (x in w.take(MOST)) {
                o.write(0xA5); o.write(ByteArray(3)); o.writeU32LE(x.utc)
                o.writeU32LE((x.lat * 1e6).roundToLong()); o.writeU32LE((x.lon * 1e6).roundToLong())
                o.write(fixed(x.name, 16))
            }
            return o.toByteArray().let { b -> ByteArray(MOST * SIZE) { if (it < b.size) b[it] else 0xFF.toByte() } }
        }
    }
}

/** GPX and KML for other programs. */
class GeoExport(val title: String, val tracks: List<Track> = emptyList(), val marks: List<Mark> = emptyList()) {
    class Point(val lat: Double, val lon: Double, val utc: Long? = null, val alt: Int? = null)
    class Track(val name: String, val pieces: List<List<Point>>)
    class Mark(val name: String, val at: Point, val note: String = "")

    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private fun time(p: Point) = p.utc?.takeIf { it > 0 }?.let { iso.format(Date(it * 1000)) }
    private fun n(v: Double) = String.format(Locale.US, "%.6f", v)
    private fun esc(s: String) = s.filter { it.code >= 32 || it == '\n' || it == '\t' }
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    fun gpx(): String = buildString {
        fun inside(p: Point) = (p.alt?.let { "<ele>$it</ele>" } ?: "") + (time(p)?.let { "<time>$it</time>" } ?: "")
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<gpx version=\"1.1\" creator=\"K10 BLE Plus\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n<metadata><name>${esc(title)}</name></metadata>\n")
        for (m in marks) append("<wpt lat=\"${n(m.at.lat)}\" lon=\"${n(m.at.lon)}\">${inside(m.at)}<name>${esc(m.name)}</name>${if (m.note.isEmpty()) "" else "<desc>${esc(m.note)}</desc>"}</wpt>\n")
        for (t in tracks) {
            append("<trk><name>${esc(t.name)}</name>\n")
            for (p in t.pieces) if (p.isNotEmpty()) {
                append("<trkseg>\n")
                for (x in p) append("<trkpt lat=\"${n(x.lat)}\" lon=\"${n(x.lon)}\">${inside(x)}</trkpt>\n")
                append("</trkseg>\n")
            }
            append("</trk>\n")
        }
        append("</gpx>\n")
    }
    fun kml(): String = buildString {
        fun at(p: Point) = "${n(p.lon)},${n(p.lat)}" + (p.alt?.let { ",$it" } ?: "")
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<kml xmlns=\"http://www.opengis.net/kml/2.2\"><Document><name>${esc(title)}</name>\n<Style id=\"t\"><LineStyle><color>ff0078ff</color><width>4</width></LineStyle></Style>\n")
        for (m in marks) append("<Placemark><name>${esc(m.name)}</name>${if (m.note.isEmpty()) "" else "<description>${esc(m.note)}</description>"}${time(m.at)?.let { "<TimeStamp><when>$it</when></TimeStamp>" } ?: ""}<Point><coordinates>${at(m.at)}</coordinates></Point></Placemark>\n")
        for (t in tracks) {
            val p = t.pieces.filter { it.size > 1 }
            if (p.isEmpty()) continue
            append("<Placemark><name>${esc(t.name)}</name><styleUrl>#t</styleUrl><MultiGeometry>\n")
            for (x in p) append("<LineString><tessellate>1</tessellate><coordinates>${x.joinToString(" ") { at(it) }}</coordinates></LineString>\n")
            append("</MultiGeometry></Placemark>\n")
        }
        append("</Document></kml>\n")
    }
}
