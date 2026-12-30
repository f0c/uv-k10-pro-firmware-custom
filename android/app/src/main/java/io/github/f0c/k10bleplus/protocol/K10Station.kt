package io.github.f0c.k10bleplus.protocol

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** What the app APRS keeps of the station (0x07EA, in its assets). [raw]: as read; what is not known here goes back as it was. */
class K10Station private constructor(private val raw: ByteArray, val ssid: Int, val path: Int, val symbol: Int, val lat: Double, val lon: Double, val comment: String) {
    fun with(ssid: Int = this.ssid, path: Int = this.path, symbol: Int = this.symbol, lat: Double = this.lat, lon: Double = this.lon, comment: String = this.comment) =
        K10Station(raw, ssid, path, symbol, lat, lon, comment)

    fun encode(): ByteArray {
        val b = raw.copyOf()
        b[5] = (path.coerceIn(0, 5) shl 4 or ssid.coerceIn(0, 15)).toByte()
        b[6] = symbol.toByte()
        b[7] = (b[7].toInt() and 0xFC or (if (lat < 0) 1 else 0) or (if (lon < 0) 2 else 0)).toByte()
        val a = (minOf(90.0, abs(lat)) * 6000).roundToInt()
        val o = (minOf(180.0, abs(lon)) * 6000).roundToInt()
        "%02d%04d%03d%04d".format(Locale.US, a / 6000, a % 6000, o / 6000, o % 6000).forEachIndexed { i, c -> b[8 + i] = (c - '0').toByte() }
        val c = comment.filter { it.code in 32..126 }.take(COMMENT)
        b[4] = c.length.toByte()
        for (i in 0 until COMMENT) b[21 + i] = (c.getOrNull(i) ?: ' ').code.toByte()
        return b
    }

    companion object {
        const val APP = "APRS"
        const val OFFSET = 28
        const val LENGTH = 110
        const val MAGIC = 0x38435041L
        const val COMMENT = 89
        val PATHS = listOf("", "WIDE1-1", "WIDE1-1,WIDE2-1", "ARISS", "WIDE2-2", "WIDE1-1,WIDE2-2")
        val SYMBOLS = listOf(
            "/#", "/X", "/&", "/Y", "/'", "/[", "/-", "/r", "/.", "/^", "/0", "/_", "/:", "/a", "/;", "/b", "/<", "/f", "/>", "\\a", "\\i", "/j", "/E", "/k",
            "/I", "/m", "/K", "/O", "/P", "/s", "/R", "/v", "/y", "/T", "/U", "/V", "\\#", "\\&", "\\-", "/W", "\\_", "\\0", "E0", "/Q", "/`", "YY", "\\^", "\\Y", "\\c"
        )

        fun decode(b: ByteArray): K10Station? {
            if (b.size != LENGTH) return null
            fun u8(i: Int) = b[i].toInt() and 0xFF
            fun n(from: Int, to: Int) = (from until to).fold(0) { v, i -> v * 10 + minOf(9, u8(8 + i)) }
            return K10Station(
                b, u8(5) and 15, minOf(u8(5) shr 4, PATHS.size - 1), minOf(u8(6), SYMBOLS.size - 1),
                (n(0, 2) + n(2, 6) / 6000.0) * if (u8(7) and 1 != 0) -1 else 1, (n(6, 9) + n(9, 13) / 6000.0) * if (u8(7) and 2 != 0) -1 else 1,
                String(b, 21, minOf(u8(4), COMMENT), Charsets.US_ASCII)
            )
        }
        /** A callsign without SSID that may go on the air. */
        fun isCall(c: String) = c.length in 3..6 && c.all { it in 'A'..'Z' || it in '0'..'9' } && c.any { it in '0'..'9' } && c.any { it in 'A'..'Z' } && c != "N0CALL" && c != "NOCALL"
    }
}

/** The three texts of the app CW Mem, on the keys 7 to 9. */
class K10CwMessages private constructor(private val raw: ByteArray, val text: List<String>) {
    fun with(text: List<String>) = K10CwMessages(raw, text)
    fun encode(): ByteArray = text.fold(raw.copyOf(4)) { b, t -> b + fixed(t.uppercase(Locale.US), 32) }

    companion object {
        const val APP = "CW Mem"
        const val LENGTH = 100
        const val MAGIC = 0x324D5743L
        const val MOST = 31
        fun decode(b: ByteArray): K10CwMessages? = if (b.size != LENGTH) null else K10CwMessages(b, (0 until 3).map { b.readCString(4 + 32 * it, 32) })
    }
}
