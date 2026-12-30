package io.github.f0c.k10bleplus.protocol

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The radio's RX/TX log (App/app/k10_rflog.c): 32 KB from 0x0D8000, a ring of 1024 records of 32 bytes.
 * 2.0.0x18 and before wrote no time, only the order; the signal as S units, and the lowest voltage.
 */
data class K10RfLog(
    val sequence: Long,
    /** When it began; null: an old firmware, or the clock was not set. */
    val utc: Long?,
    val freq10Hz: Long,
    val seconds: Int,
    /** From 0; null: no channel, a frequency. */
    val channel: Int?,
    val tx: Boolean, val monitor: Boolean, val session: Boolean,
    /** The settings bank it was in, 0 the main firmware's; null: not said. */
    val bank: Int?,
    /** RX: S units, above 9 it is S9 + (n - 9) dB. TX: the power step. */
    val meter: Int?,
    val dbm: Int?,
    val volts: Double?
) {
    val mhz: String get() = "%.5f".format(Locale.US, freq10Hz / 1e5)
    val detail: String get() = listOfNotNull(
        duration(seconds),
        meter?.let { if (tx) POWERS[it.coerceAtMost(7)] else if (it > 9) "S9+${it - 9}" else "S$it" },
        dbm?.let { "$it dBm" },
        volts?.let { "%.2f V".format(Locale.US, it) }
    ).joinToString(" · ")

    companion object {
        const val AT = 0x0D8000L
        const val SECTORS = 8
        const val SECTOR = 4096
        const val SIZE = 32
        private val POWERS = listOf("USER", "LOW1", "LOW2", "LOW3", "LOW4", "LOW5", "MID", "HIGH")

        fun duration(s: Int) = if (s < 3600) "%d:%02d".format(Locale.US, s / 60, s % 60) else "%d:%02d:%02d".format(Locale.US, s / 3600, s / 60 % 60, s % 60)

        private fun crc(b: ByteArray, at: Int): Int {
            var c = 0x5A
            for (i in 0 until 30) {
                c = c xor (b[at + i].toInt() and 0xFF)
                repeat(8) { c = (if (c and 0x80 != 0) (c shl 1) xor 0x31 else c shl 1) and 0xFF }
            }
            return c
        }

        fun decode(b: ByteArray, at: Int = 0): K10RfLog? {
            if (b.size < at + SIZE) return null
            fun u8(i: Int) = b[at + i].toInt() and 0xFF
            val new = u8(15) == 1
            if (u8(31) != 0xA5 || !new && u8(30) != crc(b, at)) return null
            val sequence = b.readU32LE(at + 16)
            val freq = b.readU32LE(at)
            if (sequence == 0xFFFFFFFFL || freq == 0xFFFFFFFFL) return null
            val f = u8(12)
            val tx = f and 1 != 0
            val level = u8(13).takeIf { it != 0xFF }
            val dbm = if (new && !tx) level?.let { -it } else null
            return K10RfLog(
                sequence, b.readU32LE(at + 4).takeIf { new && it != 0L }, freq, b.readU16LE(at + 8),
                b.readU16LE(at + 10).takeIf { it != 0xFFFF }, tx, f and 4 != 0, f and 8 != 0, (f shr 5).takeIf { it != 0 }?.minus(1),
                if (dbm != null) { if (dbm >= -93) 9 + minOf(dbm + 93, 40) else maxOf(0, (dbm + 147) / 6) } else level,
                dbm, if (new || u8(14) == 0xFF) null else (600 + u8(14)) / 100.0
            )
        }
        /** The good ones, the newest first. */
        fun decodeAll(d: ByteArray): List<K10RfLog> = (0..d.size - SIZE step SIZE).mapNotNull { decode(d, it) }.sortedByDescending { it.sequence }
        /** Which sectors to read, the newest first; empty ones not. [heads]: the first two records of each. */
        fun order(heads: List<ByteArray>): List<Int> =
            heads.mapIndexedNotNull { i, h -> decodeAll(h).firstOrNull()?.let { i to it.sequence } }.sortedByDescending { it.second }.map { it.first }
        fun merge(a: List<K10RfLog>, b: List<K10RfLog>): List<K10RfLog> = (a + b).distinctBy { it.sequence }.sortedByDescending { it.sequence }

        fun csv(l: List<K10RfLog>, name: (K10RfLog) -> String): String {
            val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            val s = StringBuilder("number,utc,direction,frequency_mhz,channel,name,seconds,s_meter,dbm,power,lowest_v\n")
            l.filter { !it.session }.forEachIndexed { i, e ->
                val m = e.meter?.toString() ?: ""
                s.append(listOf(
                    i + 1, e.utc?.let { iso.format(Date(it * 1000)) } ?: "", if (e.tx) "TX" else if (e.monitor) "MONI" else "RX", e.mhz, e.channel?.plus(1) ?: "",
                    "\"" + name(e).replace("\"", "\"\"") + "\"", e.seconds, if (e.tx) "" else m, e.dbm ?: "", if (e.tx) m else "", e.volts?.let { "%.2f".format(Locale.US, it) } ?: ""
                ).joinToString(",")).append('\n')
            }
            return s.toString()
        }
    }
}

/** From the log: which frequencies and which hours of the day are the busiest. [tx] null: both directions. */
class RfActivity(log: List<K10RfLog>, tx: Boolean? = false, zone: TimeZone = TimeZone.getDefault()) {
    data class Frequency(val freq10Hz: Long, val count: Int, val seconds: Int, val dbm: Int?, val last: Long?) {
        val mhz: String get() = "%.4f".format(Locale.US, freq10Hz / 1e5)
    }
    private val used = log.filter { !it.session && (tx == null || it.tx == tx) }
    val frequencies: List<Frequency> = used.groupBy { it.freq10Hz }.map { (f, l) ->
        Frequency(f, l.size, l.sumOf { it.seconds }, l.mapNotNull { it.dbm }.maxOrNull(), l.mapNotNull { it.utc }.maxOrNull())
    }
    /** Seconds in each hour, local time; one that goes on into the next hour counts in both. */
    val hours = IntArray(24)
    val from: Long? = used.mapNotNull { it.utc }.minOrNull()
    val to: Long? = used.mapNotNull { it.utc }.maxOrNull()

    init {
        val c = Calendar.getInstance(zone)
        for (e in used) {
            var at = e.utc ?: continue
            var left = e.seconds
            while (left > 0) {
                c.timeInMillis = at * 1000
                val n = minOf(left, 3600 - c.get(Calendar.MINUTE) * 60 - c.get(Calendar.SECOND))
                hours[c.get(Calendar.HOUR_OF_DAY)] += n
                left -= n; at += n
            }
        }
    }
    fun top(n: Int, byTime: Boolean): List<Frequency> = frequencies.sortedWith(
        (if (byTime) compareByDescending<Frequency> { it.seconds }.thenByDescending { it.count } else compareByDescending<Frequency> { it.count }.thenByDescending { it.seconds }).thenBy { it.freq10Hz }
    ).take(n)
}
