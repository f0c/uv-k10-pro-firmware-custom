package io.github.f0c.k10bleplus

import io.github.f0c.k10bleplus.protocol.K10CwMessages
import io.github.f0c.k10bleplus.protocol.K10RfLog
import io.github.f0c.k10bleplus.protocol.K10Station
import io.github.f0c.k10bleplus.protocol.RfActivity
import io.github.f0c.k10bleplus.protocol.fixed
import io.github.f0c.k10bleplus.protocol.readU16LE
import io.github.f0c.k10bleplus.protocol.readU32LE
import io.github.f0c.k10bleplus.store.RadioLink
import io.github.f0c.k10bleplus.store.RadioStorage
import io.github.f0c.k10bleplus.store.StorageException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class StationLogTest {
    // ---- the station, against a radio that keeps the blocks of its apps

    private class Radio : RadioLink {
        override val session = 0x4B313050L
        override val isUp = true
        val block = mutableMapOf("" to ByteArray(10))
        val magic = mapOf("" to 0L, "APRS" to 0x38435041L, "CW Mem" to 0x324D5743L)
        var status = 2                                  // for an app that is not there
        override suspend fun ask(id: Int, body: ByteArray, timeoutMs: Long): ByteArray {
            assertEquals(0x07EA, id); assertEquals(session, body.readU32LE(2)); assertEquals(0x31505843L, body.readU32LE(6))
            val app = String(body, 10, 16, Charsets.US_ASCII).trimEnd('\u0000')
            val b = block[app] ?: return byteArrayOf(status.toByte(), 0)
            assertEquals(if (app == "APRS") 28 else 0, body.readU16LE(26)); assertEquals(b.size, body[28].toInt()); assertEquals(magic[app], body.readU32LE(30))
            if (body[0].toInt() == 1) { assertEquals(b.size, body[1].toInt()); assertEquals(34 + b.size, body.size); body.copyInto(b, 0, 34) }
            return byteArrayOf(0, b.size.toByte()) + b
        }
    }

    @Test
    fun stationIsWrittenAndReadBack() = runBlocking {
        val r = Radio(); val s = RadioStorage(r)
        assertEquals("", s.myCall())
        assertEquals("Q0TEST", s.myCall("Q0TEST")); assertEquals("Q0TEST", s.myCall())
        assertNull(s.station()); assertNull(s.cwMessages())             // not installed: no failure
        r.status = 3
        try { s.station(); assertTrue(false) } catch (e: StorageException) { assertEquals(3, e.code) }

        r.block["APRS"] = byteArrayOf(0x41, 0x50, 0x43, 0x38, 0, 0x17, 5, 0x84.toByte()) + ByteArray(102)
        val a = s.station()!!
        assertEquals(listOf(7, 1, 5), listOf(a.ssid, a.path, a.symbol))
        val b = s.station(a.with(ssid = 9, path = 2, symbol = 18, lat = -12.34567, lon = 45.12345, comment = "Hello 你好 73"))!!
        assertEquals(listOf<Any>(9, 2, "/>", "Hello  73"), listOf<Any>(b.ssid, b.path, K10Station.SYMBOLS[b.symbol], b.comment))
        assertEquals(-12.34567, b.lat, 1e-4); assertEquals(45.12345, b.lon, 1e-4)
        assertEquals("what is not known stays", 0x85, r.block["APRS"]!![7].toInt() and 0xFF)
        // shown with 4 decimals and written again: the same place
        val again = b.with(lat = "%.4f".format(java.util.Locale.US, b.lat).toDouble(), lon = "%.4f".format(java.util.Locale.US, b.lon).toDouble()).encode()
        assertTrue(again.contentEquals(b.encode()))
        assertEquals(180.0, s.station(b.with(lat = 90.0, lon = 180.0))!!.lon, 0.0)

        r.block["CW Mem"] = byteArrayOf(0x43, 0x57, 0x4D, 0x32) + ByteArray(96)
        assertEquals(listOf("CQ CQ DE Q0TEST", "", "73"), s.cwMessages(s.cwMessages()!!.with(listOf("cq cq de q0test", "", "73")))!!.text)
        assertEquals(31, s.cwMessages(s.cwMessages()!!.with(listOf("A".repeat(40), "", "")))!!.text[0].length)
        assertEquals("CW2", String(fixed("CW2", 4), 0, 3))
        assertTrue(K10Station.isCall("Q0TEST"))
        for (c in listOf("N0CALL", "ABC", "123", "Q0-TST", "q0test", "Q0", "Q0TESTS")) assertFalse(c, K10Station.isCall(c))
        assertNull(K10CwMessages.decode(ByteArray(3)))
    }

    // ---- the log, as the firmware's own code wrote it (tools/k10-rflog-test)

    private fun read(d: ByteArray): Pair<List<Int>, List<K10RfLog>> {
        assertEquals(K10RfLog.SECTORS * K10RfLog.SECTOR, d.size)
        val o = K10RfLog.order((0 until 8).map { d.copyOfRange(it * 4096, it * 4096 + 64) })
        return o to o.fold(emptyList()) { l, s -> K10RfLog.merge(l, K10RfLog.decodeAll(d.copyOfRange(s * 4096, s * 4096 + 4096))) }
    }
    private fun file(n: Int) = javaClass.getResourceAsStream("/rflog$n.bin")!!.use { it.readBytes() }

    @Test
    fun logOfTheFirmware() {
        val (o5, l5) = read(file(5))
        assertEquals(listOf(0), o5); assertEquals(6, l5.size)
        assertTrue(l5.last().session && l5[4].tx && !l5[4].monitor)
        assertEquals("0:01 · USER · 7.00 V", l5[4].detail)
        assertEquals(listOf(0, 0), listOf(l5[4].channel, l5[4].bank)); assertNull(l5[0].channel)
        val csv = K10RfLog.csv(l5) { "A\"B" }.trim().lines()
        assertEquals(6, csv.size); assertEquals("5,,TX,144.00000,1,\"A\"\"B\",1,,,0,7.00", csv[5])

        val (o, l) = read(file(2500))
        assertEquals(8, o.size); assertTrue(l.size > 880 && l.zipWithNext().all { (a, b) -> a.sequence == b.sequence + 1 })
        assertTrue(read(ByteArray(32768) { -1 }).second.isEmpty())

        val (_, n) = read(file(19))
        assertEquals(964, n.size); assertTrue(n.zipWithNext().all { (a, b) -> a.sequence == b.sequence + 1 && a.utc!! - b.utc!! == 60L })
        val rx = n.first { !it.tx }
        assertEquals("0:01 · S4 · -120 dBm", rx.detail); assertEquals("0:01 · MID", n.first { it.tx }.detail)
        assertTrue(K10RfLog.csv(listOf(rx)) { "" }.trim().lines()[1].let { it.contains("Z,RX,") && it.endsWith(",-120,,") })
    }

    @Test
    fun activity() {
        val m = 1_798_588_800L                          // 2026-12-30 00:00 UTC
        fun e(s: Long, f: Long, t: Long, sec: Int, dbm: Int = -100, tx: Boolean = false) = K10RfLog(s, t.takeIf { it != 0L }, f, sec, null, tx, false, false, 0, null, if (tx) null else dbm, null)
        val l = listOf(e(1, 14_464_000, m + 3600 * 8 + 3590, 30, -90), e(2, 14_464_000, m + 3600 * 9, 20, -70), e(3, 43_850_000, m + 3600 * 23 + 3000, 4000), e(4, 14_500_000, m, 5, tx = true), e(5, 14_464_000, 0, 7))
        val z = TimeZone.getTimeZone("UTC")
        val a = RfActivity(l, zone = z)
        assertEquals(listOf(14_464_000L, 43_850_000L), a.top(9, false).map { it.freq10Hz }); assertEquals(listOf(43_850_000L), a.top(1, true).map { it.freq10Hz })
        assertEquals(RfActivity.Frequency(14_464_000, 3, 57, -70, m + 3600 * 9), a.top(1, false)[0])
        assertEquals(listOf(10, 40, 600, 3400), listOf(8, 9, 23, 0).map { a.hours[it] }); assertEquals(4050, a.hours.sum())
        assertEquals(listOf(14_500_000L), RfActivity(l, true, z).frequencies.map { it.freq10Hz }); assertEquals(3, RfActivity(l, null, z).frequencies.size)
        assertTrue(RfActivity(emptyList()).top(3, false).isEmpty())
    }
}
