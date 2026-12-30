package io.github.f0c.k10bleplus.store

import io.github.f0c.k10bleplus.protocol.K10AppConfig
import io.github.f0c.k10bleplus.protocol.K10CwMessages
import io.github.f0c.k10bleplus.protocol.K10Picture
import io.github.f0c.k10bleplus.protocol.K10Pool
import io.github.f0c.k10bleplus.protocol.K10Protocol
import io.github.f0c.k10bleplus.protocol.K10Slot
import io.github.f0c.k10bleplus.protocol.K10Station
import io.github.f0c.k10bleplus.protocol.SiProtocol
import io.github.f0c.k10bleplus.protocol.fixed
import io.github.f0c.k10bleplus.protocol.readCString
import io.github.f0c.k10bleplus.protocol.readU16LE
import io.github.f0c.k10bleplus.protocol.readU32LE
import io.github.f0c.k10bleplus.protocol.writeU16LE
import io.github.f0c.k10bleplus.protocol.writeU32LE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** Questions and answers: the answer's command is the question's plus one. */
interface RadioLink {
    val session: Long
    val isUp: Boolean
    suspend fun ask(id: Int, body: ByteArray, timeoutMs: Long): ByteArray
}

class StorageException(val kind: Kind, val code: Int = 0) : Exception("$kind $code") {
    enum class Kind { NOT2, IN_APP, APP, SLOT, READ_BACK, GONE, NO_RELEASE, NOT_MAIN, WRONG_MAIN }
}

/** The app pool of firmware 2.0 over Bluetooth: 0x073x, 0x0760, 0x07EA. One thing at a time. */
class RadioStorage(private val link: RadioLink) {
    private fun session(o: ByteArrayOutputStream) = o.writeU32LE(link.session)

    /** Asked again when the answer is lost: writing the same twice does no harm. */
    private suspend fun ask(id: Int, body: ByteArray, timeoutMs: Long = 2000, least: Int = 2, tries: Int = 4, match: (ByteArray) -> Boolean = { true }): ByteArray {
        var last: Exception = StorageException(StorageException.Kind.GONE)
        repeat(tries) {
            currentCoroutineContext().ensureActive()
            try {
                val r = link.ask(id, body, timeoutMs)
                if (r.size >= least && match(r)) return r
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                last = e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
                if (!link.isUp || e is StorageException) throw e
            }
        }
        throw if (last is CancellationException) StorageException(StorageException.Kind.GONE) else last
    }
    private fun app(code: Byte) { if (code.toInt() != 0) throw StorageException(StorageException.Kind.APP, code.toInt() and 0xFF) }

    /** 0x072A, the firmware slots: 0 ask, 1 run, 2 open the main slot for writing, 3 keep the running one in it again. */
    private class Host(val status: Int, val running: Int, val bank: Int)
    private suspend fun host(slot: Int, op: Int, timeoutMs: Long = 6000): Host {
        val q = ByteArrayOutputStream()
        q.write(slot); q.write(op); session(q)
        // to run another firmware is said once: without an answer it may be at it already
        val r = ask(0x072A, q.toByteArray(), timeoutMs, 4, if (op == 1) 1 else 4)
        return Host(r[1].toInt() and 0xFF, r[2].toInt() and 0xFF, r[3].toInt() and 0xFF)
    }
    /** The settings bank in use. */
    suspend fun bank(): Int = host(0, 0, 3000).bank
    suspend fun running(): Int = host(0, 0).running

    suspend fun read(slot: Int, at: Int, n: Int, step: (Int) -> Unit = {}): ByteArray {
        val out = ByteArrayOutputStream(n)
        var wrong = 0
        while (out.size() < n) {
            val k = minOf(CHUNK, n - out.size())
            val o = at + out.size()
            val q = ByteArrayOutputStream()
            q.write(slot); q.write(0); q.writeU32LE(o.toLong()); q.writeU16LE(k); session(q)
            val r = ask(0x0760, q.toByteArray()) { it[0].toInt() and 0xFF == slot }
            app(r[1])
            if (r.size < 8 + k || r.readU32LE(4) != o.toLong()) {
                if (++wrong > 8) throw StorageException(StorageException.Kind.GONE)
                continue
            }
            out.write(r, 8, k); step(k)
        }
        return out.toByteArray()
    }
    private suspend fun write(slot: Int, at: Int, d: ByteArray, step: (Int) -> Unit = {}) {
        for (o in d.indices step CHUNK) {
            val c = d.copyOfRange(o, minOf(o + CHUNK, d.size))
            val q = ByteArrayOutputStream()
            q.write(slot); q.write(0); q.writeU32LE((at + o).toLong()); q.writeU16LE(c.size); session(q); q.write(c)
            app(ask(0x0734, q.toByteArray())[1]); step(c.size)
        }
    }
    private suspend fun erase(slot: Int, how: Int) {
        val q = ByteArrayOutputStream()
        q.write(slot); q.write(how); session(q)
        app(ask(0x0732, q.toByteArray(), 12_000)[1])
    }
    private suspend fun header(slot: Int): K10Pool.Header? =
        K10Pool.Header.decode(ask(0x0730, byteArrayOf(slot.toByte(), 0), least = 66) { it[0].toInt() and 0xFF == slot }.copyOfRange(2, 66))

    suspend fun items(progress: (Float) -> Unit = {}): List<K10Pool.Item> {
        val out = mutableListOf<K10Pool.Item>()
        for (s in 0 until K10Pool.SLOTS) {
            header(s)?.let { out += K10Pool.Item(s, it, K10Pool.pagesOf(read(s, K10Pool.MAP_AT, 4 + 2 * K10Pool.MAP_MAX))) }
            progress((s + 1f) / K10Pool.SLOTS)
        }
        return out
    }

    /** The pages for an app or a picture, mapped and empty. [how]: 0 keeps the app's settings, 1 not. */
    private suspend fun place(items: List<K10Pool.Item>, name: String, count: Int, fromTop: Boolean, how: Int): Pair<Int, List<Int>> {
        val p = K10Pool.plan(items, name, count, fromTop)
        erase(p.first, how)
        write(p.first, K10Pool.MAP_AT, K10Pool.map(p.second))
        erase(p.first, 2)
        return p
    }
    /** Installs or updates; the header comes last, so half an app never runs. The app's own settings stay. */
    suspend fun install(a: K10Pool.App, items: List<K10Pool.Item>, progress: (Float) -> Unit = {}): List<K10Pool.Item> {
        val h = a.header
        val (slot, pages) = place(items, h.name, h.pages, false, 0)
        val assets = a.assets
        val near = assets.copyOfRange(0, minOf(assets.size, K10Pool.ASSETS_NEAR))
        val far = assets.copyOfRange(near.size, assets.size)
        val parts = listOf(K10Pool.CODE_AT to a.code, K10Pool.ASSETS_AT to near, (1 + K10Pool.sectors(h.codeSize)) * K10Pool.PAGE to far)
        var done = 0
        val step = { n: Int -> done += n; progress(done / (2f * (h.codeSize + h.assetSize))) }
        for ((at, d) in parts) write(slot, at, d, step)
        for ((at, d) in parts) if (!read(slot, at, d.size, step).contentEquals(d)) throw StorageException(StorageException.Kind.READ_BACK)
        write(slot, 0, a.raw.copyOfRange(0, 64))
        app(ask(0x0736, byteArrayOf(slot.toByte(), 0), 6000)[1])
        return (items.filter { it.slot != slot } + K10Pool.Item(slot, h, pages)).sortedBy { it.slot }
    }
    suspend fun remove(i: K10Pool.Item) {
        check(i)
        erase(i.slot, 1)
    }
    /** Is it still the one of the list? */
    private suspend fun check(i: K10Pool.Item) { if (header(i.slot)?.name != i.header.name) throw StorageException(StorageException.Kind.GONE) }

    // ---- places for pictures

    suspend fun picture(i: K10Pool.Item): K10Picture? = K10Picture.decode(read(i.slot, K10Pool.CODE_AT, 64))
    suspend fun addPlace(receive: Boolean, items: List<K10Pool.Item>): List<K10Pool.Item> {
        val kind = if (receive) "RX" else "TX"
        val names = items.mapTo(HashSet()) { it.header.name }
        val name = generateSequence(1) { it + 1 }.map { "$kind$it" }.first { it !in names }
        val h = K10Picture.place(name, receive)
        val (slot, pages) = place(items, name, K10Pool.sectors(K10Picture.BYTES), true, 1)
        write(slot, 0, h)
        return (items + K10Pool.Item(slot, K10Pool.Header.decode(h)!!, pages)).sortedBy { it.slot }
    }
    suspend fun readPicture(i: K10Pool.Item, progress: (Float) -> Unit = {}): Pair<K10Picture, ByteArray> {
        check(i)
        val p = picture(i) ?: throw StorageException(StorageException.Kind.GONE)
        val n = (p.got + 1) / 2 * K10Picture.PAIR
        var done = 0
        val d = read(i.slot, K10Pool.CODE_AT + K10Picture.DATA, n) { done += it; progress(done / maxOf(1, n).toFloat()) }
        if (picture(i) != p) throw StorageException(StorageException.Kind.GONE)     // another one came in meanwhile
        return p to d
    }
    suspend fun writePicture(i: K10Pool.Item, data: ByteArray, title: String, progress: (Float) -> Unit = {}): K10Picture {
        check(i)
        erase(i.slot, 2)
        var done = 0
        val at = K10Pool.CODE_AT + K10Picture.DATA
        val step = { n: Int -> done += n; progress(done / (2f * data.size)) }
        write(i.slot, at, data, step)
        if (!read(i.slot, at, data.size, step).contentEquals(data)) throw StorageException(StorageException.Kind.READ_BACK)
        val h = K10Picture(K10Picture.HEIGHT, K10Picture.HEIGHT, System.currentTimeMillis() / 1000, 0, "", title).encode()
        write(i.slot, K10Pool.CODE_AT, h)
        return K10Picture.decode(h)!!
    }
    suspend fun clearPicture(i: K10Pool.Item) { check(i); erase(i.slot, 2) }

    // ---- firmware slots

    private fun slot(code: Int) { if (code != 0) throw StorageException(StorageException.Kind.SLOT, code) }
    suspend fun firmwareSlots(): List<K10Slot> = (0 until K10Slot.COUNT).map { s ->
        val r = ask(0x0720, byteArrayOf(s.toByte(), 0), least = 66) { it[0].toInt() and 0xFF == s }
        K10Slot.decode(s, r[1].toInt() and 0xFF, r.copyOfRange(2, 66))
    }
    /** Only stores it. The main slot has to be opened first; not finished, the radio puts the running one back into it. */
    suspend fun writeFirmware(image: K10Slot.Image, name: String, slot: Int, progress: (Float) -> Unit = {}) {
        if (slot == 0) {
            if (!image.isOurs2) throw StorageException(StorageException.Kind.WRONG_MAIN)
            val r = host(0, 2)
            if (r.running != 0) throw StorageException(StorageException.Kind.NOT_MAIN)
            slot(r.status)
        }
        try {
            writeSlot(image, name, slot, progress)
        } catch (e: Exception) {
            // also when cancelled; without a link the radio does it itself when it starts
            if (slot == 0 && link.isUp) withContext(NonCancellable) { try { host(0, 3, 25_000) } catch (_: Exception) { } }
            throw e
        }
    }
    private suspend fun writeSlot(image: K10Slot.Image, name: String, slot: Int, progress: (Float) -> Unit) {
        val e = ByteArrayOutputStream()
        e.write(slot); e.write(0); session(e)
        slot(ask(0x0722, e.toByteArray(), 20_000)[1].toInt() and 0xFF)
        suspend fun put(at: Int, c: ByteArray) {
            val q = ByteArrayOutputStream()
            q.write(slot); q.write(0); q.writeU32LE(at.toLong()); q.writeU16LE(c.size); session(q); q.write(c)
            slot(ask(0x0724, q.toByteArray())[1].toInt() and 0xFF)
        }
        val b = image.bytes
        for (o in b.indices step CHUNK) {
            val c = b.copyOfRange(o, minOf(o + CHUNK, b.size))
            if (c.any { it.toInt() != -1 }) put(K10Slot.IMAGE_AT + o, c)
            progress((o + c.size) / b.size.toFloat())
        }
        put(0, image.header(name))
        val v = ask(0x0726, byteArrayOf(slot.toByte(), 0), 10_000, 6)
        slot(v[5].toInt() and 0xFF)
        if (v.readU32LE(0) != K10Protocol.crc32(b)) slot(5)
    }
    /** The radio answers, changes the firmware about a second later and restarts. */
    suspend fun runFirmware(slot: Int) = slot(host(slot, 1, 8000).status)

    private suspend fun config(app: String, offset: Int, length: Int, magic: Long, write: ByteArray?): ByteArray {
        val r = ask(0x07EA, K10AppConfig.request(link.session, app, offset, length, magic, write), 4000)
        app(r[0])
        if (r.size < 2 + length) throw StorageException(StorageException.Kind.GONE)
        return r.copyOfRange(2, 2 + length)
    }
    suspend fun siCalibration(write: List<Int>? = null): List<Int>? =
        SiProtocol.decodeCal(config(SiProtocol.CAL_APP, 0, SiProtocol.CAL_LENGTH, SiProtocol.CAL_MAGIC, write?.let { SiProtocol.encodeCal(it) }))

    /** The callsign all apps use: no app's name. */
    suspend fun myCall(write: String? = null): String = config("", 0, 10, 0, write?.let { fixed(it, 10) }).readCString(0, 10)
    /** null: that app is not on the radio. */
    private suspend fun <T> ifThere(f: suspend () -> T?): T? =
        try { f() } catch (e: StorageException) { if (e.kind == StorageException.Kind.APP && e.code == 2) null else throw e }
    suspend fun station(write: K10Station? = null): K10Station? =
        ifThere { K10Station.decode(config(K10Station.APP, K10Station.OFFSET, K10Station.LENGTH, K10Station.MAGIC, write?.encode())) }
    suspend fun cwMessages(write: K10CwMessages? = null): K10CwMessages? =
        ifThere { K10CwMessages.decode(config(K10CwMessages.APP, 0, K10CwMessages.LENGTH, K10CwMessages.MAGIC, write?.encode())) }

    companion object { const val CHUNK = K10Protocol.MAX_FLASH_CHUNK }
}
