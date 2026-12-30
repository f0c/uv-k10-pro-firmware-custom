package io.github.f0c.k10bleplus.audio

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** What a recording can be found by: what its name says, and what the phone keeps besides (.index.json next to the files). */
data class RecordingInfo(val file: String, val dateMs: Long, val seconds: Double, val picture: Boolean = false, val extra: Extra = Extra()) {
    /** [dbm]: the strongest while it was recorded; [lat], [lon]: where the phone was. They never leave the phone. */
    data class Extra(val star: Boolean = false, val tags: List<String> = emptyList(), val note: String = "", val dbm: Int? = null, val lat: Double? = null, val lon: Double? = null)

    // FM-144.640_20261204-234443.wav, FM-437.550_ISS_20261204-234443-2.wav, REC_20261204-234443.wav
    private val parts = file.substringBeforeLast('.').split("_")
    val mode: String = parts[0].substringBefore('-', "")
    val mhz: Double? = parts[0].substringAfter('-', "").toDoubleOrNull()
    val sat: String = if (parts.size > 2) parts[1] else ""
    val band: String get() = BANDS.firstOrNull { (a, b, _) -> mhz != null && mhz in a..b }?.third ?: ""

    enum class Sort { NEWEST, LONGEST, STRONGEST }
    /** [days]: 0 = all, 1 = today. */
    data class Query(val text: String = "", val star: Boolean = false, val picture: Boolean = false, val satellite: Boolean = false, val atLeast: Int = 0, val days: Int = 0, val sort: Sort = Sort.NEWEST)

    /** Every word must fit: frequency (144, 144.64), mode, band, satellite, tag, note, date (2026-12-30, 12-30). */
    fun matches(q: Query, nowMs: Long): Boolean {
        if (q.star && !extra.star || q.picture && !picture || q.satellite && sat.isEmpty() || seconds < q.atLeast) return false
        if (q.days > 0) {
            val c = Calendar.getInstance().apply { timeInMillis = nowMs; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0); add(Calendar.DATE, 1 - q.days) }
            if (dateMs < c.timeInMillis) return false
        }
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(dateMs)
        return q.text.split(' ').map { it.trim('#') }.filter { it.isNotEmpty() }.all { w ->
            // numbers from the beginning: 144 is not 7.144
            w.toDoubleOrNull() != null && mhz != null && "%.5f".format(Locale.US, mhz).startsWith(w) ||
                (listOf(mode, band, sat, extra.note) + extra.tags).any { it.contains(w, true) } || '-' in w && w in day
        }
    }

    companion object {
        private val BANDS = listOf(
            Triple(1.8, 2.0, "160m"), Triple(3.5, 4.0, "80m"), Triple(7.0, 7.3, "40m"), Triple(10.1, 10.15, "30m"), Triple(14.0, 14.35, "20m"), Triple(18.068, 18.168, "17m"), Triple(21.0, 21.45, "15m"),
            Triple(24.89, 24.99, "12m"), Triple(28.0, 29.7, "10m"), Triple(50.0, 54.0, "6m"), Triple(87.5, 108.0, "FM"), Triple(108.0, 137.0, "AIR"), Triple(144.0, 148.0, "2m"), Triple(420.0, 450.0, "70cm")
        )
        fun find(all: List<RecordingInfo>, q: Query, nowMs: Long = System.currentTimeMillis()): List<RecordingInfo> {
            val newest = compareByDescending<RecordingInfo> { it.dateMs }.thenByDescending { it.file }
            return all.filter { it.matches(q, nowMs) }.sortedWith(when (q.sort) {
                Sort.NEWEST -> newest
                Sort.LONGEST -> compareByDescending<RecordingInfo> { it.seconds }.then(newest)
                Sort.STRONGEST -> compareByDescending<RecordingInfo> { it.extra.dbm ?: -999 }.then(newest)
            })
        }
        /** "ISS, good test" -> three tags */
        fun tags(s: String): List<String> = s.split(',', '，', '、', ';', '；', ' ', '#').filter { it.isNotEmpty() }.distinctBy { it.lowercase() }

        /** The time in a file's name: when it began. */
        fun stamp(name: String): Long? = try {
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).parse(name.substringBeforeLast('.').substringAfterLast('_').take(15))?.time
        } catch (_: ParseException) { null }

        fun load(dir: File): Map<String, Extra> = try {
            val j = JSONObject(File(dir, INDEX).readText())
            j.keys().asSequence().associateWith { k ->
                val x = j.getJSONObject(k); val t = x.optJSONArray("tags")
                Extra(x.optBoolean("star"), List(t?.length() ?: 0) { t!!.getString(it) }, x.optString("note"),
                    if (x.has("dbm")) x.getInt("dbm") else null, if (x.has("lat")) x.getDouble("lat") else null, if (x.has("lon")) x.getDouble("lon") else null)
            }
        } catch (_: Exception) { emptyMap() }

        fun save(m: Map<String, Extra>, dir: File) {
            val j = JSONObject()
            for ((k, x) in m) if (x != Extra()) j.put(k, JSONObject().apply {
                put("star", x.star); put("tags", JSONArray(x.tags)); put("note", x.note)
                x.dbm?.let { put("dbm", it) }; x.lat?.let { put("lat", it) }; x.lon?.let { put("lon", it) }
            })
            try {
                val t = File(dir, "$INDEX.new"); t.writeText(j.toString()); t.renameTo(File(dir, INDEX))
            } catch (_: Exception) { }
        }
        private const val INDEX = ".index.json"
    }
}
