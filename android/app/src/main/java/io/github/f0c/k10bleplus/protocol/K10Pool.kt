package io.github.f0c.k10bleplus.protocol

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * The app pool of firmware 2.0 (App/apps/app_overlay.h): 428 pages of 4 KB. An app is its header page
 * (its slot, 0..95) and the pages its map lists, anywhere. Only formats and placing here, no Bluetooth.
 */
object K10Pool {
    const val SLOTS = 96
    const val PAGES = 428
    const val PAGE = 0x1000
    const val MAP_AT = 0x64
    const val MAP_MAX = 64
    const val ASSETS_AT = 0x100
    const val ASSETS_NEAR = 0xF00
    const val CODE_AT = 0x1000
    const val MAGIC = 0x31504146L
    const val VERSION = 2
    const val FLAG_PICTURE = 0x2000

    fun sectors(n: Int) = (n + PAGE - 1) / PAGE
    /** Pages past the header page: code, assets that do not fit there, log. */
    fun sectors(code: Int, assets: Int, flags: Int) =
        sectors(code) + sectors(maxOf(0, assets - ASSETS_NEAR)) + (flags shr 4 and 15)

    data class Header(
        val name: String, val version: String, val codeSize: Int, val codeCrc: Long,
        val assetSize: Int, val assetCrc: Int, val flags: Int, val receive: Boolean = false
    ) {
        val isPicture get() = flags and FLAG_PICTURE != 0
        val pages get() = sectors(codeSize, assetSize, flags)

        companion object {
            fun decode(h: ByteArray): Header? {
                if (h.size < 64 || h.readU32LE(0) != MAGIC || h.readU16LE(4) != VERSION) return null
                val code = h.readU32LE(8)
                if (code > PAGES.toLong() * PAGE) return null
                return Header(
                    h.readCString(20, 16), h.readCString(36, 16), code.toInt(), h.readU32LE(12),
                    h.readU16LE(60), h.readU16LE(62), h.readU16LE(18), h.readU16LE(16) == 1
                )
            }
        }
    }

    /** One app or picture place on the radio; [pages] null: its map is damaged. */
    data class Item(val slot: Int, val header: Header, val pages: List<Int>?) {
        val kilobytes get() = (1 + (pages?.size ?: 0)) * 4
    }

    enum class Problem { NOT_APP, OLD, DAMAGED, ZIP }
    class FileException(val problem: Problem) : Exception(problem.name)

    /** A .app file, checked. */
    class App(val raw: ByteArray) {
        val header: Header
        init {
            if (raw.size > 1 && raw[0].toInt() == 0x50 && raw[1].toInt() == 0x4B) throw FileException(Problem.ZIP)
            if (raw.size <= 64 || raw.readU32LE(0) != MAGIC) throw FileException(Problem.NOT_APP)
            if (raw.readU16LE(4) == 1) throw FileException(Problem.OLD)
            val h = Header.decode(raw)
            if (h == null || h.isPicture || h.codeSize <= 0 || h.pages > MAP_MAX || raw.size != 64 + h.codeSize + h.assetSize ||
                K10Protocol.crc32(raw.copyOfRange(64, 64 + h.codeSize)) != h.codeCrc ||
                (h.assetSize > 0 && (K10Protocol.crc32(raw.copyOfRange(64 + h.codeSize, raw.size)) and 0xFFFF).toInt() != h.assetCrc)
            ) throw FileException(Problem.DAMAGED)
            header = h
        }
        val code: ByteArray get() = raw.copyOfRange(64, 64 + header.codeSize)
        val assets: ByteArray get() = raw.copyOfRange(64 + header.codeSize, raw.size)
    }

    fun map(pages: List<Int>): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(pages.size); b.write(0)
        pages.forEach { b.writeU16LE(it) }
        val out = ByteArrayOutputStream()
        out.writeU16LE((K10Protocol.crc32(b.toByteArray()) and 0xFFFF).toInt())
        out.write(b.toByteArray())
        return out.toByteArray()
    }
    fun pagesOf(m: ByteArray): List<Int>? {
        if (m.size < 4) return null
        val n = m[2].toInt() and 0xFF
        if (n > MAP_MAX || m.size < 4 + 2 * n) return null
        if ((K10Protocol.crc32(m.copyOfRange(2, 4 + 2 * n)) and 0xFFFF).toInt() != m.readU16LE(0)) return null
        return (0 until n).map { m.readU16LE(4 + 2 * it) }.takeIf { p -> p.all { it < PAGES } }
    }

    fun taken(items: List<Item>): Set<Int> = items.flatMapTo(HashSet()) { listOf(it.slot) + (it.pages ?: emptyList()) }

    class Full(val needKb: Int, val freeKb: Int) : Exception("$needKb KB needed, $freeKb KB free")

    /** Where: an app of the same name keeps its slot; pages past the slots first, then from the last free slot down. [fromTop]: pictures, from the last slot. */
    fun plan(items: List<Item>, name: String, count: Int, fromTop: Boolean = false): Pair<Int, List<Int>> {
        val old = items.firstOrNull { it.header.name == name }
        val used = HashSet(taken(items.filter { it !== old }))
        val slot = old?.slot ?: (if (fromTop) SLOTS - 1 downTo 0 else 0 until SLOTS).firstOrNull { it !in used } ?: throw Full((count + 1) * 4, 0)
        used += slot
        val free = ((SLOTS until PAGES) + (SLOTS - 1 downTo 0)).filter { it !in used }
        if (free.size < count) throw Full((count + 1) * 4, (free.size + 1) * 4)
        return slot to free.take(count)
    }
}

/** manifest-v2.json of a release (tools/release_manifest.py, schema 2). */
data class K10Release(val version: String, val apps: List<App>, val firmware: File? = null) {
    data class File(val file: String, val size: Int, val sha256: String)
    data class App(val file: String, val name: String, val version: String, val size: Int, val sha256: String, val desc: Map<String, String>)

    companion object {
        const val URL = "https://f0c.github.io/uv-k10-pro-firmware-custom/manifest-v2.json"

        fun parse(text: String): K10Release {
            val j = JSONObject(text)
            require(j.getInt("schema") == 2)
            val a = j.getJSONArray("apps")
            return K10Release(j.getString("version"), (0 until a.length()).map { i ->
                val x = a.getJSONObject(i)
                val d = x.optJSONObject("desc")
                App(x.getString("file"), x.getString("name"), x.getString("version"), x.getInt("size"), x.getString("sha256"),
                    d?.keys()?.asSequence()?.associateWith { d.getString(it) } ?: emptyMap())
            }, j.optJSONObject("firmware")?.takeIf { it.has("file") }?.let { File(it.getString("file"), it.getInt("size"), it.getString("sha256")) })
        }
        fun check(d: ByteArray, a: App) = check(d, File(a.file, a.size, a.sha256))
        fun check(d: ByteArray, a: File): ByteArray {
            val sha = MessageDigest.getInstance("SHA-256").digest(d).joinToString("") { "%02x".format(it) }
            if (d.size != a.size || !sha.equals(a.sha256, true)) throw K10Pool.FileException(K10Pool.Problem.DAMAGED)
            return d
        }
        /** a is newer than b (1.10 > 1.9). */
        fun newer(a: String, b: String): Boolean {
            val x = Regex("\\d+").findAll(a).map { it.value.toLong() }.toList()
            val y = Regex("\\d+").findAll(b).map { it.value.toLong() }.toList()
            for (i in 0 until maxOf(x.size, y.size)) {
                val c = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
                if (c != 0) return c > 0
            }
            return false
        }
    }
}

/** What only firmware 2.0 has, past the settings (0xA18E of the bank); bits not known here are written back as they were. */
data class K10RadioOptions(val raw: Int = 0) {
    private fun bit(b: Int, on: Boolean) = K10RadioOptions(if (on) raw or b else raw and b.inv())
    val autoAck get() = raw and 2 != 0
    val beacon get() = raw and 4 != 0
    val rfLog get() = raw and 8 != 0
    val track get() = raw and 16 != 0
    fun autoAck(on: Boolean) = bit(2, on)
    fun beacon(on: Boolean) = bit(4, on)
    fun rfLog(on: Boolean) = bit(8, on)
    fun track(on: Boolean) = bit(16, on)
    fun encode() = byteArrayOf(raw.toByte(), 0xA8.toByte())
    /** What was changed here since [was], on top of what the radio has now. */
    fun onto(now: K10RadioOptions, was: K10RadioOptions): K10RadioOptions {
        val changed = raw xor was.raw
        return K10RadioOptions((now.raw and changed.inv()) or (raw and changed))
    }

    companion object {
        val AT get() = K10MemoryMap.SETTINGS_BASE + 0x18E
        fun decode(b: ByteArray): K10RadioOptions = when {
            b.size < 2 -> K10RadioOptions()
            b[1] == 0xA8.toByte() -> K10RadioOptions(b[0].toInt() and 0xFF)
            b[1] == 0xA7.toByte() && b[0].toInt() != 0 -> K10RadioOptions(1)
            else -> K10RadioOptions()
        }
    }
}

/** 0x07EA: reads or writes the block an installed app keeps its settings in. */
object K10AppConfig {
    fun request(session: Long, app: String, offset: Int, length: Int, magic: Long, write: ByteArray?): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(if (write == null) 0 else 1); b.write(write?.size ?: 0)
        b.writeU32LE(session); b.writeU32LE(0x31505843L)
        b.write(fixed(app, 16))
        b.writeU16LE(offset); b.write(length); b.write(0); b.writeU32LE(magic)
        if (write != null) b.write(write)
        return b.toByteArray()
    }
}

/** ASCII only, NUL-padded, the last byte always NUL. */
fun fixed(s: String, n: Int): ByteArray {
    val a = s.filter { it.code in 32..126 }.take(n - 1).toByteArray(Charsets.US_ASCII)
    return a.copyOf(n)
}
