package io.github.f0c.k10bleplus.protocol

import java.io.ByteArrayOutputStream
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/** Modes of the Si4732, as 0x07D6 / 0x07D7 number them. */
enum class SiMode(val label: String) {
    FM("FM"), AM("AM"), LSB("LSB"), USB("USB");

    val isSsb get() = this == LSB || this == USB
    val minHz get() = if (this == FM) 64_000_000L else 150_000L
    val maxHz get() = if (this == FM) 108_000_000L else 30_000_000L
    val defaultHz get() = when (this) { FM -> 98_000_000L; AM -> 7_200_000L; LSB -> 7_050_000L; USB -> 14_270_000L }
    val steps get() = when (this) {
        FM -> listOf(100_000, 200_000, 1_000_000)          // the BK1080 knows no finer
        AM -> listOf(1_000, 5_000, 9_000, 10_000, 100_000)
        else -> listOf(10, 50, 100, 500, 1_000, 5_000)
    }
    val defaultStep get() = when (this) { FM -> 100_000; AM -> 5_000; else -> 100 }
    /** Code of the chip and its label, narrow to wide. */
    val bandwidths: List<Pair<Int, String>> get() = when (this) {
        FM -> emptyList()
        AM -> listOf(4 to "1.0 kHz", 5 to "1.8 kHz", 3 to "2.0 kHz", 6 to "2.5 kHz", 2 to "3.0 kHz", 1 to "4.0 kHz", 0 to "6.0 kHz")
        else -> listOf(4 to "0.5 kHz", 5 to "1.0 kHz", 0 to "1.2 kHz", 1 to "2.2 kHz", 2 to "3.0 kHz", 3 to "4.0 kHz")
    }
    fun format(hz: Long): String = when (this) {
        FM -> String.format(Locale.US, "%.2f MHz", hz / 1e6)
        AM -> String.format(Locale.US, "%.0f kHz", hz / 1e3)
        else -> String.format(Locale.US, "%.2f kHz", hz / 1e3)
    }
    companion object { fun of(code: Int) = entries.getOrElse(code) { AM } }
}

/** 0x07D7: 16 bytes. */
data class SiStatus(
    val status: Int, val active: Boolean, val mode: SiMode, val bw: Int, val hz: Long, val bfo: Int,
    val agc: Int, val volume: Int, val rssi: Int, val snr: Int, val present: Boolean, val muted: Boolean
) {
    companion object {
        fun decode(b: ByteArray): SiStatus? {
            if (b.size < 15) return null
            fun u(i: Int) = b[i].toInt() and 0xFF
            return SiStatus(u(0), u(1) != 0, SiMode.of(u(2)), u(3), b.readU32LE(4), b.readS16LE(8), u(10), u(11), u(12), u(13), u(14) != 0,
                b.size > 15 && u(15) and 1 != 0)
        }
    }
}

object SiProtocol {
    val QUERY = byteArrayOf(0)
    val STOP = byteArrayOf(2)

    fun tune(mode: SiMode, hz: Long, bfo: Int, bw: Int, agc: Int, volume: Int, flags: Int): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(1); b.write(mode.ordinal); b.writeU32LE(hz); b.writeU16LE(bfo and 0xFFFF)
        b.write(bw); b.write(agc); b.write(volume); b.write(flags)
        return b.toByteArray()
    }

    // ---- one question, the signal of up to 30 frequencies (firmware 2.0.0x22, SW Radio 2.4)
    const val SCAN_MOST = 30
    data class Point(val hz: Long, val rssi: Int, val snr: Int) { val level get() = rssi + snr }

    fun scan(mode: SiMode, startHz: Long, stepKHz: Int, count: Int): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(3); b.write(mode.ordinal); b.writeU32LE(startHz); b.writeU16LE(stepKHz); b.write(count.coerceAtMost(SCAN_MOST))
        return b.toByteArray()
    }
    /** null: older firmware answers with the plain status. */
    fun points(b: ByteArray, startHz: Long, stepKHz: Int): List<Point>? {
        if (b.size < 4 || b[0].toInt() != 0 || b[1].toInt() != 3) return null
        val n = b[2].toInt() and 0xFF
        if (b.size < 4 + 2 * n) return null
        return (0 until n).map { Point(startHz + it * stepKHz * 1000L, b[4 + 2 * it].toInt() and 0xFF, b[5 + 2 * it].toInt() and 0xFF) }
    }
    /** Local tops 6 dB over the median. */
    fun peaks(p: List<Point>): List<Point> {
        if (p.size < 3) return emptyList()
        val floor = p.map { it.level }.sorted()[p.size / 2]
        return p.filterIndexed { i, x ->
            x.level >= floor + 6 && x.snr >= 3 && (i == 0 || p[i - 1].level < x.level) && (i + 1 == p.size || p[i + 1].level <= x.level)
        }
    }

    data class Band(val name: String, val from: Int, val to: Int, val step: Int, val mode: SiMode) { val count get() = (to - from) / step + 1 }
    val BANDS = listOf(
        Band("MW", 531, 1602, 9, SiMode.AM), Band("90m", 3200, 3400, 5, SiMode.AM), Band("75m", 3900, 4000, 5, SiMode.AM),
        Band("60m", 4750, 5060, 5, SiMode.AM), Band("49m", 5900, 6200, 5, SiMode.AM), Band("41m", 7200, 7450, 5, SiMode.AM),
        Band("31m", 9400, 9900, 5, SiMode.AM), Band("25m", 11600, 12100, 5, SiMode.AM), Band("22m", 13570, 13870, 5, SiMode.AM),
        Band("19m", 15100, 15830, 5, SiMode.AM), Band("16m", 17480, 17900, 5, SiMode.AM), Band("15m", 18900, 19020, 5, SiMode.AM),
        Band("13m", 21450, 21850, 5, SiMode.AM), Band("11m", 25670, 26100, 5, SiMode.AM), Band("FM", 87500, 108000, 100, SiMode.FM)
    )

    // ---- SSB offsets in Hz, one for each 3 MHz, kept in the radio's app SW Radio
    const val CAL_APP = "SW Radio"
    const val CAL_LENGTH = 24
    const val CAL_MAGIC = 0x4C434953L
    const val CAL_BANDS = 10
    fun calBand(hz: Long) = ((maxOf(1L, hz) - 1) / 3_000_000L).toInt().coerceAtMost(CAL_BANDS - 1)
    fun encodeCal(hz: List<Int>): ByteArray {
        val b = ByteArrayOutputStream()
        b.writeU32LE(CAL_MAGIC)
        for (i in 0 until CAL_BANDS) b.writeU16LE(hz.getOrElse(i) { 0 }.coerceIn(-2000, 2000) and 0xFFFF)
        return b.toByteArray()
    }
    fun decodeCal(b: ByteArray): List<Int>? =
        if (b.size != CAL_LENGTH || b.readU32LE(0) != CAL_MAGIC) null else (0 until CAL_BANDS).map { b.readS16LE(4 + 2 * it) }
}

/** The EiBi shortwave schedule (www.eibispace.de; free to use and pass on): frequency and time to the station it probably is. */
object Eibi {
    data class Row(
        val khz: Double, val start: Int, val end: Int, val days: Int, val note: String,
        val country: String, val station: String, val language: String, val target: String, val from: Int?, val to: Int?
    ) {
        val isBroadcast get() = !language.startsWith("-")
        val hours: String get() = String.format(Locale.US, "%02d%02d–%02d%02d", start / 60, start % 60, end / 60, end % 60)

        fun isOn(ms: Long): Boolean {
            val c = utc(ms)
            val m = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
            var day = (c.get(Calendar.DAY_OF_WEEK) + 5) % 7                 // 0 = Monday
            when {
                start < end -> if (m !in start until end) return false
                start > end -> { if (m < start && m >= end) return false; if (m < end) day = (day + 6) % 7 }
                else -> return false
            }
            if (days shr day and 1 == 0) return false
            if (from != null && to != null) {
                val d = (c.get(Calendar.MONTH) + 1) * 100 + c.get(Calendar.DAY_OF_MONTH)
                return if (from <= to) d in from..to else d >= from || d <= to
            }
            return true
        }
    }
    private fun utc(ms: Long): Calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US).apply { timeInMillis = ms }

    /** "a26" from the last Sunday of March, "b26" from the last Sunday of October. */
    fun season(ms: Long): String {
        val c = utc(ms)
        val y = c.get(Calendar.YEAR)
        fun lastSunday(month: Int): Long {
            val d = utc(0).apply { clear(); set(y, month, 31, 1, 0) }
            d.add(Calendar.DAY_OF_MONTH, -(d.get(Calendar.DAY_OF_WEEK) - 1))
            return d.timeInMillis
        }
        if (ms < lastSunday(Calendar.MARCH)) return String.format(Locale.US, "b%02d", (y - 1) % 100)
        return String.format(Locale.US, if (ms < lastSunday(Calendar.OCTOBER)) "a%02d" else "b%02d", y % 100)
    }
    fun url(season: String) = "http://www.eibispace.de/dx/sked-$season.csv"

    fun parse(text: String): List<Row> = text.lineSequence().mapNotNull { line(it) }.sortedBy { it.khz }.toList()
    fun line(s: String): Row? {
        val f = s.split(';').map { it.trim() }
        if (f.size < 11) return null
        val khz = f[0].toDoubleOrNull()?.takeIf { it > 0 } ?: return null
        val t = f[1].split('-').mapNotNull { minutes(it) }
        if (t.size != 2) return null
        val p = f[8].toIntOrNull() ?: 1
        if (p % 10 == 8) return null                                         // off the air
        val (days, note) = days(f[2])
        val dated = p % 10 == 6
        return Row(khz, t[0], t[1], days, note, f[3], f[4], f[5], f[6], if (dated) date(f[9]) else null, if (dated) date(f[10]) else null)
    }
    private fun minutes(s: String): Int? = s.toIntOrNull()?.takeIf { it in 0..2400 && it % 100 < 60 }?.let { it / 100 * 60 + it % 100 }
    /** "0401": the 4th of January. */
    private fun date(s: String): Int? = s.toIntOrNull()?.takeIf { s.length == 4 && it / 100 in 1..31 && it % 100 in 1..12 }?.let { it % 100 * 100 + it / 100 }
    private val NAMES = listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su")
    /** Bits, 0 = Monday, and what could not be read: such a row counts as every day. */
    fun days(s: String): Pair<Int, String> {
        if (s.isEmpty()) return 0x7F to ""
        if (s.all { it in '1'..'7' }) return s.fold(0) { b, c -> b or (1 shl (c - '1')) } to ""
        var bits = 0
        var last = -1
        var range = false
        var i = 0
        while (i < s.length) {
            if (s[i] == '-' && last >= 0 && !range) { range = true; i++; continue }
            if (s[i] == ',' && !range) { i++; continue }
            val d = NAMES.indexOfFirst { s.startsWith(it, i) }
            if (d < 0) return 0x7F to s
            if (range) { var k = last; while (k != d) { k = (k + 1) % 7; bits = bits or (1 shl k) }; range = false }
            bits = bits or (1 shl d); last = d; i += 2
        }
        return if (range) 0x7F to s else bits to ""
    }

    private val ISO = mapOf(
        "E" to "en", "M" to "zh", "C" to "zh", "CA" to "yue", "J" to "ja", "K" to "ko", "R" to "ru", "S" to "es", "F" to "fr", "A" to "ar", "P" to "pt",
        "D" to "de", "I" to "it", "VN" to "vi", "T" to "th", "IN" to "id", "ML" to "ms", "HI" to "hi", "UR" to "ur", "BE" to "bn", "FS" to "fa", "PS" to "ps",
        "TU" to "tr", "GR" to "el", "RO" to "ro", "HU" to "hu", "BU" to "bg", "CZ" to "cs", "SO" to "so", "MO" to "mn", "KZ" to "kk", "UZ" to "uz",
        "UI" to "ug", "TB" to "bo", "KU" to "ku", "KH" to "km", "HA" to "ha"
    )
    fun language(code: String, locale: Locale): String = when (code) {
        "-CW" -> "CW"; "-TS" -> "Time"; "-TY" -> "RTTY"; "-MX" -> "♪"
        else -> ISO[code.substringBefore(',')]?.let { Locale(it).getDisplayLanguage(locale) } ?: code
    }

    class Table(val rows: List<Row>) {
        private fun first(khz: Double): Int {
            var a = 0
            var b = rows.size
            while (a < b) { val m = (a + b) / 2; if (rows[m].khz < khz) a = m + 1 else b = m }
            return a
        }
        /** On the air now at this frequency: near and certain ones first. */
        fun on(khz: Double, ms: Long, within: Double = 2.0): List<Row> =
            rows.subList(first(khz - within), rows.size).asSequence().takeWhile { it.khz <= khz + within }.filter { it.isOn(ms) }
                .sortedWith(compareBy({ abs(it.khz - khz) }, { it.note.isNotEmpty() })).toList()
        fun on(from: Double, to: Double, ms: Long): List<Row> =
            rows.subList(first(from), rows.size).asSequence().takeWhile { it.khz <= to }.filter { it.isBroadcast && it.isOn(ms) }.toList()
    }
}
