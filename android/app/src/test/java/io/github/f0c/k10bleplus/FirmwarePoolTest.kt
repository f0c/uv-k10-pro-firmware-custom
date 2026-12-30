package io.github.f0c.k10bleplus

import io.github.f0c.k10bleplus.protocol.K10PassEntry
import io.github.f0c.k10bleplus.protocol.K10Picture
import io.github.f0c.k10bleplus.protocol.K10Pool
import io.github.f0c.k10bleplus.protocol.K10Protocol
import io.github.f0c.k10bleplus.protocol.K10Slot
import io.github.f0c.k10bleplus.protocol.fixed
import io.github.f0c.k10bleplus.protocol.readU16LE
import io.github.f0c.k10bleplus.protocol.writeU16LE
import io.github.f0c.k10bleplus.protocol.writeU32LE
import io.github.f0c.k10bleplus.store.RadioLink
import io.github.f0c.k10bleplus.store.RadioStorage
import io.github.f0c.k10bleplus.store.StorageException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import kotlin.math.abs

/**
 * Pictures and firmware slots against the firmware's own code (tools/k10-pool-test/radio.py compiles it
 * for this computer). Needs a C compiler and Python: only with K10_RADIO=1 in the environment.
 */
class FirmwarePoolTest {
    private class Wire(repo: File) : RadioLink {
        override val session = 0x4B313050L
        override var isUp = true
        val p: Process = ProcessBuilder("python3", "$repo/tools/k10-pool-test/radio.py", "$repo").redirectError(ProcessBuilder.Redirect.INHERIT).apply { for (k in listOf("CC", "CXX", "LIBRARY_PATH")) environment().remove(k) }.start()
        private val back = DataInputStream(p.inputStream.buffered())
        fun raw(id: Int, b: ByteArray = ByteArray(0)): ByteArray? {
            val q = ByteArrayOutputStream(); q.writeU16LE(b.size); q.writeU16LE(id); q.write(b)
            p.outputStream.write(q.toByteArray()); p.outputStream.flush()
            val n = ByteArray(2).also { back.readFully(it) }.readU16LE(0)
            return if (n == 0xFFFF) null else ByteArray(n).also { back.readFully(it) }
        }
        fun cutAfter(n: Int) { raw(1, byteArrayOf(n.toByte())) }
        fun again() { raw(1, byteArrayOf(-1)); isUp = true }
        val sound get() = raw(3)!!.contentEquals(byteArrayOf(0, 0))
        override suspend fun ask(id: Int, body: ByteArray, timeoutMs: Long): ByteArray {
            if (isUp) raw(id, body)?.let { return it }
            isUp = false; throw IllegalStateException("link lost")
        }
    }
    private fun wire(work: suspend (Wire, RadioStorage) -> Unit) {
        assumeTrue(System.getenv("K10_RADIO") == "1")
        val repo = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "tools/k10-pool-test/radio.py").exists() }
        val w = Wire(repo)
        try { runBlocking { work(w, RadioStorage(w)) } } finally { w.p.destroy() }
    }
    private suspend fun fails(kind: StorageException.Kind, code: Int = 0, f: suspend () -> Unit) {
        try { f() } catch (e: StorageException) { assertEquals(kind to code, e.kind to e.code); return }
        throw AssertionError("no failure: $kind")
    }

    @Test
    fun picturesInTheRadio() = wire { w, r ->
        var items = r.addPlace(false, emptyList()); items = r.addPlace(true, items); items = r.addPlace(false, items)
        assertEquals(items, r.items()); assertTrue(w.sound)
        assertEquals(listOf("RX1", "TX1", "TX2"), items.map { it.header.name }.sorted()); assertTrue(items.first { it.header.name == "RX1" }.header.receive)
        val tx = items.first { it.header.name == "TX1" }
        assertNull(r.picture(tx))
        val px = IntArray(320 * 240) { (0xFF shl 24) or ((it % 320 * 255 / 319) shl 16) or ((it / 320) shl 8) or 90 }
        var last = 0f
        val p = r.writePicture(tx, K10Picture.fromPixels(px), "Q0TEST 你好") { assertTrue(it >= last); last = it }
        assertEquals(1f, last, 0.001f)
        val (q, d) = r.readPicture(tx)
        assertEquals(p, q); assertEquals("Q0TEST ", q.title)
        val back = K10Picture.toPixels(d, q.lines, q.got)
        assertTrue(px.indices.maxOf { i -> listOf(0, 8, 16).maxOf { abs((px[i] shr it and 255) - (back[i] shr it and 255)) } } <= 4)
        r.clearPicture(tx); assertNull(r.picture(tx)); assertTrue(w.sound)
        r.remove(tx); fails(StorageException.Kind.GONE) { r.writePicture(tx, ByteArray(960), "") }
        items = r.items()
        var n = 0
        try { while (n < 20) { items = r.addPlace(true, items); n++ } } catch (_: K10Pool.Full) { }
        assertTrue(n in 6..19 && w.sound)
    }

    private fun firmware(version: String?, size: Int, fill: Int): K10Slot.Image {
        val b = ByteArray(size) { (it * 31 / 7 + fill).toByte() }
        val h = ByteArrayOutputStream(); h.writeU32LE(0x20004000); h.writeU32LE(0x08002201); h.toByteArray().copyInto(b)
        version?.let { "K10 Pro BLE v$it\u0000".toByteArray().copyInto(b, 900) }
        if (size > 7000) b.fill(-1, 6000, 7000)
        return K10Slot.Image(b)
    }

    @Test
    fun firmwareSlotsInTheRadio() = wire { w, r ->
        val fw = firmware("2.0.7", 90001, 1); val other = firmware(null, 20000, 7)
        var s = r.firmwareSlots()
        val main = s[0].version
        assertEquals(5, s.size); assertTrue(s[0].valid && s.drop(1).none { it.valid }); assertEquals(0, r.running())
        r.writeFirmware(fw, "x", 2)
        assertEquals(K10Slot(2, 0, "K10", "v2.0.7", 90001), r.firmwareSlots()[2]); assertEquals(main, r.firmwareSlots()[0].version)
        fails(StorageException.Kind.SLOT, 1) { r.runFirmware(3) }
        fails(StorageException.Kind.WRONG_MAIN) { r.writeFirmware(other, "other", 0) }
        assertEquals("nothing touched", main, r.firmwareSlots()[0].version)

        // cancelled halfway into the main slot: the running one is put back
        var job: Job? = null
        runBlocking { job = launch { r.writeFirmware(fw, "", 0) { if (it > 0.4f) job!!.cancel(CancellationException("x")) } } }
        assertTrue(job!!.isCancelled)
        s = r.firmwareSlots(); assertTrue(s[0].valid); assertEquals(main, s[0].version)
        // the link lost there: no way into another slot before the radio has repaired itself
        w.cutAfter(200); try { r.writeFirmware(fw, "", 0); assertTrue(false) } catch (_: IllegalStateException) { }; w.again()
        assertFalse(r.firmwareSlots()[0].valid); fails(StorageException.Kind.SLOT, 12) { r.runFirmware(2) }
        w.raw(2); assertEquals(main, r.firmwareSlots()[0].version)

        r.writeFirmware(fw, "", 0); r.runFirmware(0)
        assertTrue(w.raw(4)!!.copyOfRange(2, 66).contentEquals(fw.bytes.copyOf(64))); assertEquals(0 to 0, r.running() to r.bank())
        r.writeFirmware(other, "other", 1); r.runFirmware(1)
        assertEquals(1 to 1, r.running() to r.bank()); assertEquals("other", r.firmwareSlots()[1].name)
        fails(StorageException.Kind.NOT_MAIN) { r.writeFirmware(fw, "", 0) }
        r.runFirmware(0); assertEquals(0, r.running())
    }

    @Test
    fun filesAndNames() {
        for (b in listOf(ByteArray(100), ByteArray(5000), ByteArray(K10Slot.MAX + 1), firmware(null, 5000, 0).bytes.also { it[3] = 0x10 }))
            try { K10Slot.Image(b); assertTrue(false) } catch (_: K10Slot.NotFirmware) { }
        assertTrue(firmware("2.0.0x23", 9000, 0).let { it.version == "2.0.0x23" && it.isOurs2 }); assertFalse(firmware("1.3.8", 9000, 0).isOurs2); assertNull(firmware(null, 9000, 0).version)
        assertTrue(K10Picture(240, 100, 1_798_000_000, 14_588_000, "Robot 36", "").fileName.startsWith("SSTV_Robot36_145.880_2026")); assertEquals("SSTV_K10", K10Picture(240, 240, 0, 0, "", "").fileName)
        assertNull(K10Picture.decode(K10Picture(241, 0, 0, 0, "", "").encode())); assertNull(K10Picture.decode(ByteArray(64)))
        assertEquals(0xFF shl 24, K10Picture.toPixels(ByteArray(960), 4, 2)[320 * 3])
        assertEquals(64, K10Picture.place("TX1", false).size); assertEquals(32, fixed("x", 32).size)
    }

    @Test
    fun passesTakenAlong() {
        val pts = (0 until 24).map { K10Protocol.SatTrackPoint((it * 10 - 115).toByte(), 20, 2000 - it) }
        val t = 1_798_000_000_000L
        val pages = (0 until 9).map { K10Protocol.satPage(if (it == 1) 20 else 4, t + it * 6_000_000L, t + it * 6_000_000L + 600_000, 14_588_000, 0, "SONATE-$it", pts) }
        val d = K10PassEntry.encode(pages); val l = K10PassEntry.decode(d)
        assertEquals(1024, d.size); assertEquals("SPG1", String(d, 128, 4)); assertEquals(8, l.size)
        assertEquals(K10PassEntry("SONATE-1", t + 6_000_000, t + 6_600_000, 145.88, true, 75), l[1]); assertFalse(l[0].sstv)
        assertTrue(K10PassEntry.encode(emptyList()).all { it.toInt() == -1 }); assertTrue(K10PassEntry.decode(K10PassEntry.encode(emptyList())).isEmpty())
    }
}
