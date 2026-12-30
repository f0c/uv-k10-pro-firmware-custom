package io.github.f0c.k10bleplus.protocol

import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** One picture in a place of the app pool (App/apps/k10_pic.h): 64 bytes of head, the lines from 256 on, two lines in 960 bytes. */
data class K10Picture(val lines: Int, val got: Int, val utc: Long, val freq10Hz: Long, val mode: String, val title: String) {
    fun encode(): ByteArray {
        val b = ByteArrayOutputStream(64)
        b.writeU32LE(MAGIC); b.writeU16LE(lines); b.writeU16LE(got); b.writeU32LE(0); b.writeU32LE(utc); b.writeU32LE(freq10Hz)
        b.write(fixed(mode, 12)); b.write(fixed(title, 32))
        return b.toByteArray()
    }
    /** As the pictures the phone decodes itself: SSTV_Robot36_145.880_20261227-180501 */
    val fileName: String get() = listOfNotNull(
        "SSTV", mode.replace(" ", "").ifEmpty { "K10" }, if (freq10Hz > 0) "%.3f".format(Locale.US, freq10Hz / 1e5) else null,
        if (utc > 0) SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(utc * 1000)) else null
    ).joinToString("_").replace('/', '-')

    companion object {
        const val WIDTH = 320
        const val HEIGHT = 240
        const val BYTES = 0x1F000
        const val DATA = 256
        const val PAIR = 960
        private const val MAGIC = 0x5049434BL

        fun decode(b: ByteArray): K10Picture? {
            if (b.size < 64 || b.readU32LE(0) != MAGIC) return null
            val p = K10Picture(b.readU16LE(4), b.readU16LE(6), b.readU32LE(12), b.readU32LE(16), b.readCString(20, 12), b.readCString(32, 32))
            return p.takeIf { it.lines in 2..256 && it.lines and 1 == 0 && it.got <= it.lines }
        }
        /** The header page of an empty place. */
        fun place(name: String, receive: Boolean): ByteArray {
            val b = ByteArrayOutputStream(64)
            b.writeU32LE(K10Pool.MAGIC); b.writeU16LE(K10Pool.VERSION); b.write(17); b.write(5); b.writeU32LE(BYTES.toLong()); b.writeU32LE(0)
            b.writeU16LE(if (receive) 1 else 0); b.writeU16LE(K10Pool.FLAG_PICTURE or 1)
            b.write(fixed(name, 16)); b.write(fixed("picture", 16)); b.write(ByteArray(12))
            return b.toByteArray()
        }

        private fun clamp(v: Double) = v.roundToInt().coerceIn(0, 255)
        /** 320 x 240 pixels (0xRRGGBB) to Y, Y, Cb, Cr for every two lines (4:2:0). */
        fun fromPixels(px: IntArray): ByteArray {
            val out = ByteArray(HEIGHT / 2 * PAIR)
            for (p in 0 until HEIGHT / 2) {
                for (k in 0..1) for (x in 0 until WIDTH) {
                    val c = px[(2 * p + k) * WIDTH + x]
                    out[p * PAIR + k * WIDTH + x] = clamp(0.299 * (c shr 16 and 255) + 0.587 * (c shr 8 and 255) + 0.114 * (c and 255)).toByte()
                }
                for (q in 0 until WIDTH / 2) {
                    var r = 0.0; var g = 0.0; var b = 0.0
                    for (k in 0..1) for (j in 0..1) { val c = px[(2 * p + k) * WIDTH + 2 * q + j]; r += (c shr 16 and 255) / 4.0; g += (c shr 8 and 255) / 4.0; b += (c and 255) / 4.0 }
                    out[p * PAIR + 640 + q] = clamp(128 - 0.168736 * r - 0.331264 * g + 0.5 * b).toByte()
                    out[p * PAIR + 800 + q] = clamp(128 + 0.5 * r - 0.418688 * g - 0.081312 * b).toByte()
                }
            }
            return out
        }
        /** Back to 320 x [lines] opaque pixels; lines that never came are black. */
        fun toPixels(d: ByteArray, lines: Int, got: Int): IntArray = IntArray(WIDTH * lines) { i ->
            val y = i / WIDTH; val x = i % WIDTH; val p = y / 2 * PAIR
            if (y >= got || p + PAIR > d.size) 0xFF shl 24
            else {
                fun u8(o: Int) = d[p + o].toInt() and 0xFF
                val l = u8((y and 1) * WIDTH + x).toDouble(); val b = u8(640 + x / 2) - 128; val r = u8(800 + x / 2) - 128
                (0xFF shl 24) or (clamp(l + 1.402 * r) shl 16) or (clamp(l - 0.344136 * b - 0.714136 * r) shl 8) or clamp(l + 1.772 * b)
            }
        }
    }
}

/** Passes taken along (App/apps/sat_list.h): up to 8 of 128 bytes each, for Sat and SSTV on the radio. */
data class K10PassEntry(val name: String, val aosMs: Long, val losMs: Long, val mhz: Double, val sstv: Boolean, val elevation: Int) {
    companion object {
        const val AT = 0x321000L
        const val MOST = 8
        const val SIZE = 128
        private const val MAGIC = 0x31475053L

        fun decode(d: ByteArray): List<K10PassEntry> = (0..minOf(d.size, MOST * SIZE) - SIZE step SIZE).mapNotNull { o ->
            if (d.readU32LE(o) != MAGIC || d[o + 5].toInt() != 24) return@mapNotNull null
            val near = (0 until 24).minOf { k -> val e = d[o + 32 + 4 * k].toDouble(); val n = d[o + 33 + 4 * k].toDouble(); sqrt(e * e + n * n) }
            K10PassEntry(d.readCString(o + 24, 8), d.readU32LE(o + 8) * 1000, d.readU32LE(o + 12) * 1000, d.readU32LE(o + 16) / 1e5, d[o + 4].toInt() and 16 != 0, (90 - near * 0.75).roundToInt())
        }
        /** [pages]: bodies of 0x07D4 in the order of their beginning; the rest is 0xFF. */
        fun encode(pages: List<ByteArray>): ByteArray {
            val out = ByteArray(MOST * SIZE) { -1 }
            pages.take(MOST).forEachIndexed { i, p ->
                val h = ByteArrayOutputStream(); h.writeU32LE(MAGIC); h.write(p, 0, minOf(p.size, SIZE - 4))
                h.toByteArray().copyInto(out, i * SIZE)
            }
            return out
        }
    }
}

/** The firmware slots (App/driver/mb_flash.h). */
data class K10Slot(val slot: Int, val status: Int, val name: String, val version: String, val size: Int) {
    val valid get() = status == 0

    class NotFirmware : Exception("not a firmware for this radio")
    /** A firmware file; [version] only of this firmware ("2.0.1"). */
    class Image(val bytes: ByteArray) {
        val version: String?
        init {
            if (bytes.size <= 4096 || bytes.size > MAX) throw NotFirmware()
            val sp = bytes.readU32LE(0); val pc = bytes.readU32LE(4)
            if (sp shr 16 != 0x2000L || pc and 1 != 1L || pc < BASE || pc - BASE >= bytes.size) throw NotFirmware()
            val at = String(bytes, Charsets.ISO_8859_1).indexOf(MARK)
            version = if (at < 0) null else String(bytes, Charsets.ISO_8859_1).substring(at + MARK.length).take(12).takeWhile { it.code in 33..126 }
        }
        /** This firmware from 2.0 on: the phone can still manage the radio after it. */
        val isOurs2 get() = (version?.substringBefore('.')?.toIntOrNull() ?: 0) >= 2
        fun header(name: String): ByteArray {
            val b = ByteArrayOutputStream(64)
            b.writeU32LE(0x31424D46L); b.writeU16LE(1); b.writeU16LE(1); b.writeU32LE(bytes.size.toLong()); b.writeU32LE(K10Protocol.crc32(bytes))
            b.write(fixed(if (version == null) name else "K10", 16)); b.write(fixed(version?.let { "v$it" } ?: "", 16)); b.write(ByteArray(16))
            return b.toByteArray()
        }
    }

    companion object {
        const val COUNT = 5
        const val IMAGE_AT = 0x1000
        const val MAX = 0x1E000
        private const val BASE = 0x08002000L
        private const val MARK = "K10 Pro BLE v"
        fun decode(slot: Int, status: Int, h: ByteArray) =
            if (status == 0) K10Slot(slot, 0, h.readCString(16, 16), h.readCString(32, 16), h.readU32LE(8).toInt()) else K10Slot(slot, status, "", "", 0)
    }
}
