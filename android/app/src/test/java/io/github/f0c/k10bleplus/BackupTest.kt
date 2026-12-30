package io.github.f0c.k10bleplus

import io.github.f0c.k10bleplus.protocol.*
import org.junit.Assert.*
import org.junit.Test

class BackupTest {
    private val a = K10Channel(index = 0, rxFreq10Hz = 14_500_000, name = "FM, ONE", rxCtcssTenths = 885, txCtcssTenths = 885, scanlistMask = 3, compander = 2, busyLock = true)
    private val b = K10Channel(index = 3, rxFreq10Hz = 43_850_000, txOffset10Hz = 500_000, offsetDir = K10OffsetDirection.MINUS, txPower = K10TxPower.LOW,
        bandwidth = K10Bandwidth.NARROW, modulation = K10Modulation.AM, rxDcsType = 2, rxDcsCode = 5, name = "RPT", stepIndex = 5, txLock = true)

    @Test fun binaryKeepsEverything() {
        val d = K10Backup.channels(listOf(b, a))
        assertEquals(4 * 34 + 6, d.size)
        val back = K10Backup.channelsFrom(d)!!
        assertEquals(listOf(a, K10Channel.empty(1), K10Channel.empty(2), b), back)
        assertEquals(4, K10Backup.channelsFrom(d.copyOf(64))!!.size)          // records only: an old file
        assertNull(K10Backup.channelsFrom(d.copyOf(d.size - 1)))
        assertNull(K10Backup.channelsFrom(ByteArray(0)))
    }

    @Test fun emptySlotsOfAFileChangeNothing() {
        val now = (0 until 5).map { a.copy(index = it, name = "N$it") }
        val file = K10Backup.channelsFrom(K10Backup.channels(listOf(b)))!!            // 0..2 empty, 3 in use
        assertEquals(listOf("N0", "N1", "N2", "RPT", "N4"), K10Backup.merge(now, file).map { it.name })
        assertEquals(listOf(true, true, true, false), K10Backup.merge(emptyList(), file).map { it.isEmpty })
        assertTrue(K10Backup.merge(emptyList(), emptyList()).isEmpty())
    }

    @Test fun tableBothWays() {
        val t = K10Backup.csv(listOf(a, b))
        assertTrue(t.startsWith("Index,Name,RxMHz,OffsetMHz,OffsetDir,RxCTCSS,TxCTCSS,Power,Bandwidth,Modulation,"))
        assertEquals(listOf(a.copy(name = "FM  ONE"), b), K10Backup.fromCsv(t, listOf(a, b)))      // DCS and lists from what is there
        val alone = K10Backup.fromCsv(t)
        assertEquals(0, alone[1].rxDcsType)
        assertEquals(b.offsetDir, alone[1].offsetDir)
        // a table of an earlier version of this app: other names, other order
        val old = K10Backup.fromCsv("Channel,Name,RxMHz,OffsetMHz,OffsetDir,Power,Bandwidth,Modulation,RxCTCSS,TxCTCSS,BCL,TxLock\n7,X,433.50000,5.00000,PLUS,MEDIUM,NARROW,FM,0.0,100.0,0,1\n")
        assertEquals(6, old[0].index); assertEquals(1000, old[0].txCtcssTenths); assertEquals(0, old[0].rxCtcssTenths)
        assertEquals(K10TxPower.MEDIUM, old[0].txPower); assertEquals(K10Bandwidth.NARROW, old[0].bandwidth); assertTrue(old[0].txLock)
        // from a spreadsheet; lines that make no sense are left out
        assertEquals(1, K10Backup.fromCsv("\uFEFF\"Index\",\"Name\",\"RxMHz\"\r\n\"1\",\"A\",\"145.5\"\r\n0,B,145\r\n5,C,x\r\n9999,D,145\r\n").size)
        assertTrue(K10Backup.fromCsv("nothing here").isEmpty())
    }

    @Test fun settingsGoRoundAndIntoTheRadio() {
        val raw = ByteArray(K10MemoryMap.SETTINGS_SIZE) { 0xFF.toByte() }
        val s = K10StockSettings(rawBytes = raw).copy(dtmfPreloadMs = 250, scanListDefault = 26, scanListPriorityEnabled = true, scanPriorityCh1 = 1000, oneCallChannel = 3, sideKey1Short = 30, timeZoneIndex = 10, bootMsgLine1 = "Ä b")
        val back = K10Backup.settingsFrom(K10Backup.settings(s, K10AprsConfig(), "2.0", 0).toByteArray())!!
        assertArrayEquals(s.encode(), back.encode()); assertEquals(10, back.timeZoneIndex)
        val d = K10StockSettings.decode(s.encode())
        assertEquals(250, d.dtmfPreloadMs); assertEquals(26, d.scanListDefault); assertTrue(d.scanListPriorityEnabled)
        assertEquals(1000, d.scanPriorityCh1); assertEquals(K10StockSettings.NO_CHANNEL, d.scanPriorityCh2); assertEquals(3, d.oneCallChannel)
        // one of the new ones changed: nothing else is written
        val now = d.encode()
        val new = d.copy(scanPriorityCh2 = 513).merged(now, d)
        assertEquals(listOf(0x133, 0x134), now.indices.filter { now[it] != new[it] })
        assertNull(K10Backup.settingsFrom("{}".toByteArray())); assertNull(K10Backup.settingsFrom(ByteArray(10)))
    }

    /** A file as K10 BLE Plus on the iPhone writes it, given by tools/… when it is there. */
    @Test fun readsTheFileOfTheOtherApp() {
        val dir = System.getenv("K10_IOS_FILES") ?: return
        val s = K10Backup.settingsFrom(java.io.File(dir, "ios.json").readBytes())!!
        assertEquals(260, s.dtmfPreloadMs); assertEquals(2, s.rogerMode); assertEquals(17, s.scanPriorityCh1); assertEquals("HELLO", s.bootMsgLine1)
        val c = K10Backup.channelsFrom(java.io.File(dir, "ios.bin").readBytes())!!
        assertEquals("RPT", c[2].name); assertEquals(43_850_000L, c[2].rxFreq10Hz)
        java.io.File(dir, "android.json").writeText(K10Backup.settings(s.copy(squelch = 7), K10AprsConfig(), "2.0", 1_700_000_000_000))
        java.io.File(dir, "android.bin").writeBytes(K10Backup.channels(c))
        java.io.File(dir, "android.csv").writeText(K10Backup.csv(c))
    }

    @Test fun packetsStay() {
        val p = Ax25Aprs.decodeAX25(Ax25Aprs.encodeAX25("N0CALL-7", info = "!3000.00N/12000.00E[tab\there"), AprsDirection.RX)!!.copy(timestampMs = 5)
        val q = AprsKept.packet(AprsKept.line(p))!!
        assertEquals(p.tnc2Line, q.tnc2Line); assertEquals(p.latitude, q.latitude); assertEquals(5L, q.timestampMs); assertEquals(p.direction, q.direction)
        assertNull(AprsKept.packet("rubbish"))
    }
}
