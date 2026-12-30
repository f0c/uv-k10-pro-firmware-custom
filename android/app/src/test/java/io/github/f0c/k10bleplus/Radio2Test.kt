package io.github.f0c.k10bleplus

import io.github.f0c.k10bleplus.audio.conceal
import io.github.f0c.k10bleplus.protocol.Eibi
import io.github.f0c.k10bleplus.protocol.GeoExport
import io.github.f0c.k10bleplus.protocol.AprsDirection
import io.github.f0c.k10bleplus.protocol.Ax25Aprs
import io.github.f0c.k10bleplus.protocol.K10AprsLog
import io.github.f0c.k10bleplus.protocol.K10MemoryMap
import io.github.f0c.k10bleplus.protocol.K10Pool
import io.github.f0c.k10bleplus.protocol.K10Protocol
import io.github.f0c.k10bleplus.protocol.K10RadioOptions
import io.github.f0c.k10bleplus.protocol.K10Release
import io.github.f0c.k10bleplus.protocol.K10StockSettings
import io.github.f0c.k10bleplus.protocol.SiProtocol
import io.github.f0c.k10bleplus.protocol.TrackPoint
import io.github.f0c.k10bleplus.protocol.Trip
import io.github.f0c.k10bleplus.protocol.fixed
import io.github.f0c.k10bleplus.protocol.readU16LE
import io.github.f0c.k10bleplus.protocol.readU32LE
import io.github.f0c.k10bleplus.protocol.writeU16LE
import io.github.f0c.k10bleplus.protocol.writeU32LE
import io.github.f0c.k10bleplus.store.RadioLink
import io.github.f0c.k10bleplus.store.RadioStorage
import io.github.f0c.k10bleplus.store.StorageException
import io.github.f0c.k10bleplus.ui.TileTrim
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class Radio2Test {
    private fun utc(s: String) = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(s)!!.time

    // ---- the app pool, against a radio of its own that keeps what is written as the firmware does

    private fun file(name: String, code: Int, assets: Int, version: String = "1.0"): ByteArray {
        val c = ByteArray(code) { (it * 7 + name.length).toByte() }
        val a = ByteArray(assets) { (it * 5).toByte() }
        val h = ByteArrayOutputStream()
        h.writeU32LE(K10Pool.MAGIC); h.writeU16LE(2); h.write(17); h.write(5); h.writeU32LE(code.toLong()); h.writeU32LE(K10Protocol.crc32(c)); h.writeU16LE(0); h.writeU16LE(1)
        h.write(fixed(name, 16)); h.write(fixed(version, 16)); h.write(ByteArray(8)); h.writeU16LE(assets); h.writeU16LE((K10Protocol.crc32(a) and 0xFFFF).toInt())
        assertEquals(64, h.size())
        return h.toByteArray() + c + a
    }

    private class Radio : RadioLink {
        override val session = 0x4B313050L
        override var isUp = true
        val page = Array(K10Pool.PAGES) { ByteArray(K10Pool.PAGE) { 0xFF.toByte() } }
        var lose = 0
        var asked = 0
        private fun at(slot: Int, o: Int): Pair<ByteArray, Int>? {
            if (o < K10Pool.PAGE) return page[slot] to o
            val m = K10Pool.pagesOf(page[slot].copyOfRange(K10Pool.MAP_AT, K10Pool.MAP_AT + 132)) ?: return null
            return m.getOrNull(o / K10Pool.PAGE - 1)?.let { page[it] to o % K10Pool.PAGE }
        }
        override suspend fun ask(id: Int, body: ByteArray, timeoutMs: Long): ByteArray {
            if (lose > 0 && ++asked % lose == 0) throw IllegalStateException("lost")
            val s = body[0].toInt() and 0xFF
            val out = ByteArrayOutputStream()
            when (id) {
                0x0730 -> { out.write(s); out.write(if (K10Pool.Header.decode(page[s]) == null) 1 else 0); out.write(page[s], 0, 64); out.write(s) }
                0x0732 -> {
                    assertEquals(session, body.readU32LE(2))
                    val m = K10Pool.pagesOf(page[s].copyOfRange(K10Pool.MAP_AT, K10Pool.MAP_AT + 132))
                    if (body[1].toInt() == 2) m!!.forEach { page[it].fill(0xFF.toByte()) } else page[s].fill(0xFF.toByte())
                    out.write(s); out.write(0)
                }
                0x0734 -> {
                    val o = body.readU32LE(2).toInt()
                    val n = body.readU16LE(6)
                    assertEquals(12 + n, body.size)
                    for (i in 0 until n) {
                        val (p, k) = at(s, o + i)!!
                        assertTrue("written over", p[k] == 0xFF.toByte() || p[k] == body[12 + i])
                        p[k] = body[12 + i]
                    }
                    out.write(s); out.write(0)
                }
                0x072A -> { out.write(s); out.write(0); out.write(1); out.write(3) }
                0x0736 -> { out.write(s); out.write(0) }
                0x0760 -> {
                    val o = body.readU32LE(2).toInt()
                    val n = body.readU16LE(6)
                    out.write(s); out.write(0); out.writeU16LE(n); out.writeU32LE(o.toLong())
                    for (i in 0 until n) { val x = at(s, o + i); out.write((x?.let { it.first[it.second] } ?: 0xFF.toByte()).toInt()) }
                }
                else -> error("0x%04X".format(id))
            }
            return out.toByteArray()
        }
    }

    @Test
    fun appsAreInstalledUpdatedAndRemoved() = runBlocking {
        val r = Radio()
        val s = RadioStorage(r)
        assertEquals(emptyList<K10Pool.Item>(), s.items())
        r.lose = 5                                      // every fifth answer is lost
        var items = s.install(K10Pool.App(file("One", 9000, 5000)), emptyList())
        var last = 0f
        items = s.install(K10Pool.App(file("Two", 300, 0)), items) { assertTrue(it >= last); last = it }
        assertEquals(1f, last, 0.001f)
        val one = items.first { it.header.name == "One" }
        assertEquals(0, one.slot)
        assertEquals(listOf(96, 97, 98, 99), one.pages)  // 3 pages of code, 1 of the assets past the header page
        items = s.install(K10Pool.App(file("One", 20000, 100, "1.1")), items)
        assertEquals(0, items.first { it.header.name == "One" }.slot)
        r.lose = 0
        val read = s.items()
        assertEquals(items.map { it.header.name to it.header.version }, read.map { it.header.name to it.header.version })
        assertEquals(items.map { it.pages }, read.map { it.pages })
        val f = file("One", 20000, 100, "1.1")
        assertArrayEquals(f.copyOfRange(64, 20064), s.read(0, K10Pool.CODE_AT, 20000))
        s.remove(read.first { it.header.name == "Two" })
        assertEquals(listOf("One"), s.items().map { it.header.name })
        try { s.remove(read.first { it.header.name == "Two" }); assertTrue(false) } catch (e: StorageException) { assertEquals(StorageException.Kind.GONE, e.kind) }
    }

    @Test
    fun filesAreChecked() {
        fun problem(b: ByteArray) = try { K10Pool.App(b); null } catch (e: K10Pool.FileException) { e.problem }
        val f = file("One", 900, 50)
        assertNull(problem(f))
        assertEquals(K10Pool.Problem.DAMAGED, problem(f.copyOf().also { it[100] = 0x55 }))
        assertEquals(K10Pool.Problem.DAMAGED, problem(f.copyOf(f.size - 1)))
        assertEquals(K10Pool.Problem.OLD, problem(f.copyOf().also { it[4] = 1 }))
        assertEquals(K10Pool.Problem.ZIP, problem(byteArrayOf(0x50, 0x4B, 3, 4)))
        assertEquals(K10Pool.Problem.NOT_APP, problem(ByteArray(200)))
        val full = (0 until 96).map { K10Pool.Item(it, K10Pool.Header("A$it", "", 1, 0, 0, 0, 0), if (it == 0) (96 until 428).toList() else emptyList()) }
        try { K10Pool.plan(full.drop(1).dropLast(1) + full[0], "New", 3); assertTrue(false) } catch (e: K10Pool.Full) { assertEquals(16, e.needKb) }
    }

    @Test
    fun release() {
        val r = K10Release.parse("""{"schema":2,"version":"2.0.0","firmware":{},"apps":[{"file":"a/NAV.app","name":"NAV","version":"1.0","size":3,"sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","origin":"k10","recommended":false,"desc":{"en":"x","zh":"y"}}]}""")
        assertEquals("y", r.apps[0].desc["zh"])
        assertEquals(3, K10Release.check("abc".toByteArray(), r.apps[0]).size)
        try { K10Release.check("abd".toByteArray(), r.apps[0]); assertTrue(false) } catch (_: K10Pool.FileException) { }
        assertTrue(K10Release.newer("1.10", "1.9") && K10Release.newer("2.0.0x22", "2.0.0x9") && !K10Release.newer("1.0", "1.0") && !K10Release.newer("1.9", "1.10"))
    }

    @Test
    fun optionsKeepWhatTheyDoNotKnow() {
        val was = K10RadioOptions.decode(byteArrayOf(0x42, 0xA8.toByte()))
        assertTrue(was.autoAck && !was.track)
        val now = was.track(true).onto(K10RadioOptions(0x44), was)      // the radio changed ACK and beacon meanwhile
        assertEquals(0x54, now.raw)
        assertArrayEquals(byteArrayOf(0x54, 0xA8.toByte()), now.encode())
        assertEquals(K10RadioOptions(0), K10RadioOptions.decode(byteArrayOf(-1, -1)))
    }

    @Test
    fun settingsBank() = runBlocking {
        assertEquals(3, RadioStorage(Radio()).bank())
        try {
            K10MemoryMap.bank = K10MemoryMap.BANK_BASES[3]
            assertEquals(listOf(0x18C18EL, 0x186000L, 0x18C000L), listOf(K10RadioOptions.AT, K10MemoryMap.CHANNEL_NAMES_BASE, K10MemoryMap.SETTINGS_BASE))
        } finally { K10MemoryMap.bank = K10MemoryMap.BANK_BASES[0] }
        assertEquals(listOf(0x0CA18EL, 0x0C4000L, 0x0CA010L), listOf(K10RadioOptions.AT, K10MemoryMap.CHANNEL_NAMES_BASE, K10MemoryMap.VFO_STATE_BASE))
    }

    @Test
    fun settingsKeepWhatTheRadioChanged() {
        val read = K10StockSettings(squelch = 3, rawBytes = ByteArray(384) { 0x55 }).encode()
        val was = K10StockSettings.decode(read)
        val now = read.copyOf().also { it[1] = 7; it[0x0A9] = 30; it[0x15D] = 0x2C; it[0x0ED] = 9 }     // on the radio meanwhile
        assertArrayEquals(now, was.merged(now, was))
        val mine = was.copy(rogerMode = 2, lcdInvert = !was.lcdInvert, bootMsgLine1 = "Q0TEST")
        val out = mine.merged(now, was)
        val changed = out.indices.filter { out[it] != now[it] }
        assertTrue(changed.all { it == 0x0C1 || it == 0x15D || it in 0x0C8 until 0x0D8 } && 0x0C1 in changed && 0x15D in changed)
        assertEquals(0x10, (out[0x15D].toInt() xor now[0x15D].toInt()) and 0xFF)
        assertEquals("Q0TEST", K10StockSettings.decode(out).bootMsgLine1)
        val keys = was.copy(keyMLong = 30, sideKey1Short = 30, sideKey1Long = 30, sideKey2Short = 30, sideKey2Long = 30, sideKey3Short = 30, sideKey3Long = 30).merged(read, was)
        assertTrue(listOf(0x0A9, 0x0AA, 0x0AB, 0x0AC, 0x158, 0x159).all { keys[it].toInt() == 30 } && keys[0x0A8].toInt() and 0xFF shr 1 == 30)
        assertArrayEquals(mine.copy(rawBytes = now).encode(), mine.merged(now, null))
    }

    @Test
    fun aprsLog() {
        val flash = ByteArray(K10AprsLog.SECTORS * K10AprsLog.SECTOR) { 0xFF.toByte() }
        fun put(seq: Int, utc: Long) {
            val o = seq % 240 * 256
            if (seq % 16 == 0) flash.fill(0xFF.toByte(), o, o + K10AprsLog.SECTOR)
            val h = ByteArrayOutputStream()
            h.writeU32LE(seq.toLong()); h.writeU32LE(utc); h.write(ByteArray(12)); h.write(if (seq % 2 == 1) 'T'.code else 0); h.write(byteArrayOf(-1, -1, -1))
            h.write(Ax25Aprs.encodeAX25("Q0TEST", "APZK10", "", ">no $seq")); h.write(0)
            h.toByteArray().copyInto(flash, o)
        }
        fun first() = (0 until K10AprsLog.SECTORS).map { flash.readU32LE(it * K10AprsLog.SECTOR) }
        fun sector(k: Int) = K10AprsLog.decode(k, flash.copyOfRange(k * K10AprsLog.SECTOR, (k + 1) * K10AprsLog.SECTOR))
        assertTrue(K10AprsLog.order(first()).isEmpty())
        put(0, 300)                                                 // the very first record, before the clock was set
        val r = sector(0).single()
        assertEquals(listOf(0), K10AprsLog.order(first()))
        assertEquals(0L to 0L, r.seq to r.utc)
        assertEquals(">no 0", r.packet.info)
        assertTrue(K10AprsLog.isKnown(r, listOf(r.packet.copy(timestampMs = 5))) && !K10AprsLog.isKnown(r, emptyList()))
        for (i in 1..500) put(i, 1_798_600_000L + 60 * i)
        val order = K10AprsLog.order(first())
        assertEquals(listOf(1, 0, 14, 13), order.take(4))
        assertEquals((276..500).toList(), order.flatMap { sector(it) }.map { it.seq.toInt() }.sorted().dropWhile { it < 276 })
        val a = sector(1).first { it.seq == 499L }
        assertEquals(AprsDirection.TX, a.packet.direction)
        assertTrue(K10AprsLog.isKnown(a, listOf(a.packet.copy(timestampMs = a.packet.timestampMs + 3000))) && !K10AprsLog.isKnown(a, listOf(a.packet.copy(timestampMs = a.packet.timestampMs + 60_000))))
    }

    // ---- shortwave

    @Test
    fun schedule() {
        assertEquals(listOf("b26", "b25", "a26", "a26", "b26", "b26"), listOf("2026-12-30 00:00", "2026-03-28 12:00", "2026-03-29 12:00", "2026-10-24 12:00", "2026-10-25 12:00", "2027-01-02 00:00").map { Eibi.season(utc(it)) })
        assertNull(Eibi.line("kHz:75;Time(UTC):93;Days:59;ITU:49;Station:201;Lng:49;Target:62;Remarks:135;P:35;Start:60;Stop:60;"))
        assertNull(Eibi.line("9410;0000-2400;;G;BBC;E;As;s;8;;"))
        val bbc = Eibi.line("9410;2200-0100;Mo-Fr;G;BBC;E;As;s;1;;")!!
        assertEquals(listOf(true, true, false, false), listOf("2027-01-01 23:00", "2027-01-02 00:30", "2027-01-02 23:00", "2027-01-01 01:00").map { bbc.isOn(utc(it)) })
        val saq = Eibi.line("17.2;0730-0830;24Dec;S;SAQ Grimeton;-CW;Glo;gr;6;1712;2412")!!
        assertTrue(saq.isOn(utc("2026-12-20 08:00")) && !saq.isOn(utc("2026-12-26 08:00")) && !saq.isBroadcast)
        assertEquals(listOf(0b0011011, 0b1100001, 0b0010101, 3, 0x7F), listOf("1245", "Sa-Mo", "MoWeFr", "Mo,Tu", "1.Sa").map { Eibi.days(it).first })
        val t = Eibi.Table(Eibi.parse("9409;0000-2400;;G;Far;E;As;s;1;;\n9410;2200-0100;Mo-Fr;G;BBC;E;As;s;1;;\r\n9410;0000-2400;irr;X;Maybe;E;As;s;1;;\n9500;0000-2400;;CHN;CNR1;M;CHN;x;1;;"))
        assertEquals(listOf("BBC", "Maybe", "Far"), t.on(9410.0, utc("2027-01-01 23:00")).map { it.station })
        assertEquals(2, t.on(9000.0, 9450.0, utc("2027-01-01 10:00")).size)
        assertTrue(t.on(30000.0, 0).isEmpty())
    }

    @Test
    fun scanAndOffsets() {
        val p = SiProtocol.points(byteArrayOf(0, 3, 5, 0, 10, 0, 11, 1, 40, 20, 12, 1, 10, 0), 5_900_000, 5)!!
        assertEquals(listOf(SiProtocol.Point(5_910_000, 40, 20)), SiProtocol.peaks(p))
        assertNull(SiProtocol.points(byteArrayOf(2, 1) + ByteArray(14), 0, 5))
        assertNull(SiProtocol.points(byteArrayOf(0, 3, 9, 0, 1), 0, 5))
        assertEquals(listOf(0, 0, 40, 0, -75, 0, 0, 0, 0, 2000), SiProtocol.decodeCal(SiProtocol.encodeCal(listOf(0, 0, 40, 0, -75, 0, 0, 0, 0, 9999))))
        assertEquals(listOf(0, 0, 1, 4, 9), listOf(150_000L, 3_000_000L, 3_000_001L, 14_230_000L, 30_000_000L).map { SiProtocol.calBand(it) })
    }

    // ---- tracks, export, map tiles, audio

    @Test
    fun trips() {
        fun p(s: Long, la: Double, first: Boolean = false) = TrackPoint(1_798_600_000 + s, la, 120.0, 10, 20, first)
        val all = TrackPoint.merge(listOf(p(0, 30.0, true), p(10, 30.001)), listOf(p(10, 30.001), p(20, 30.002), p(200, 30.01, true), p(210, 30.011), p(9000, 31.0, true)))
        val t = Trip.split(all)
        assertEquals(6, all.size)
        assertEquals(listOf(3, 2), t[1].pieces.map { it.size })
        assertEquals(333.6, t[1].metres, 1.0)
        val heads = listOf(p(3000, 1.0), p(4000, 1.0), null, p(1000, 1.0), p(2000, 1.0))
        assertEquals(listOf(1, 0, 4, 3), TrackPoint.order(heads, null))
        assertEquals(listOf(1, 0), TrackPoint.order(heads, 1_798_603_500))
        val g = GeoExport("A<B", listOf(GeoExport.Track("T&1", t[1].pieces.map { x -> x.map { GeoExport.Point(it.lat, it.lon, it.utc, it.alt) } })), listOf(GeoExport.Mark("P\u0001\"1\"", GeoExport.Point(1.0, 2.0), "x")))
        fun count(x: String, tag: String) = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(x.byteInputStream()).getElementsByTagName(tag).length
        assertEquals(listOf(2, 5, 1), listOf("trkseg", "trkpt", "wpt").map { count(g.gpx(), it) })
        assertEquals(listOf(2, 1), listOf("LineString", "Point").map { count(g.kml(), it) })
    }

    @Test
    fun leastUsedTilesGoFirst() {
        val t = listOf(TileTrim.Tile("often", 1000, 5, 1), TileTrim.Tile("once-old", 1000, 1, 2), TileTrim.Tile("once-new", 1000, 1, 9), TileTrim.Tile("twice", 1000, 2, 1), TileTrim.Tile("never", 1000, 0, 9))
        assertTrue(TileTrim.pick(t, 9000, 100).isEmpty())
        assertEquals(listOf("never", "once-old"), TileTrim.pick(t, 3000, 3400).map { it.path })
    }

    @Test
    fun lostFramesAreBridged() {
        for (f in listOf(180.0, 700.0, 1900.0)) {
            val s = ShortArray(720) { (8000 * sin(2 * PI * f * it / 8000.8)).toInt().toShort() }
            val g = conceal(s.copyOf(400), 320)
            assertEquals(320, g.size)
            val err = (0 until 80).sumOf { val d = g[it].toDouble() - s[400 + it]; d * d }
            assertTrue("$f Hz", err < (0 until 80).sumOf { s[400 + it].toDouble() * s[400 + it] } / 4)
        }
        val long = conceal(ShortArray(400) { (8000 * sin(it / 2.0)).toInt().toShort() }, 3200)
        assertTrue(long.drop(500).all { it.toInt() == 0 } && long.take(100).any { abs(it.toInt()) > 4000 })
        assertFalse(conceal(ShortArray(0), 10).any { it.toInt() != 0 })
    }
}
