package io.github.f0c.k10bleplus

import io.github.f0c.k10bleplus.aprs.AprsIsClient
import io.github.f0c.k10bleplus.audio.K10AudioEngine
import io.github.f0c.k10bleplus.audio.SstvDecoder
import io.github.f0c.k10bleplus.audio.SstvImage
import io.github.f0c.k10bleplus.audio.SstvMode
import io.github.f0c.k10bleplus.audio.Upsampler
import io.github.f0c.k10bleplus.protocol.AprsDirection
import io.github.f0c.k10bleplus.protocol.AprsPacketType
import io.github.f0c.k10bleplus.protocol.Ax25Aprs
import io.github.f0c.k10bleplus.protocol.K10AprsConfig
import io.github.f0c.k10bleplus.protocol.K10Bandwidth
import io.github.f0c.k10bleplus.protocol.K10Channel
import io.github.f0c.k10bleplus.protocol.K10MemoryMap
import io.github.f0c.k10bleplus.protocol.K10Modulation
import io.github.f0c.k10bleplus.protocol.K10OffsetDirection
import io.github.f0c.k10bleplus.protocol.K10Protocol
import io.github.f0c.k10bleplus.protocol.K10StockSettings
import io.github.f0c.k10bleplus.protocol.K10TxPower
import io.github.f0c.k10bleplus.protocol.readU16LE
import io.github.f0c.k10bleplus.protocol.readU32LE
import io.github.f0c.k10bleplus.sat.AmateurSatellite
import io.github.f0c.k10bleplus.sat.AmsatStatus
import io.github.f0c.k10bleplus.sat.PassQuality
import io.github.f0c.k10bleplus.sat.SatelliteEngine
import io.github.f0c.k10bleplus.sat.SatellitePass
import io.github.f0c.k10bleplus.store.consecutiveRuns
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure-JVM JUnit 4 tests for K10 BLE Plus protocol, memory layouts, APRS, ADPCM, SSTV, AMSAT & SGP4.
 */
class K10CoreUnitTest {

    @Test
    fun testProtocolWrapAndFragmentedParse() {
        val frame = K10Protocol.makeLiveTune(
            rxHz = 145_800_000L,
            txHz = 145_990_000L,
            txCtcssTenths = 670,
            noAck = false,
            squelch = 0
        )
        val parser = K10Protocol.StreamParser()
        val decoded = mutableListOf<K10Protocol.DecodedFrame>()
        var off = 0
        while (off < frame.size) {
            val end = minOf(off + 7, frame.size)
            decoded.addAll(parser.append(frame.copyOfRange(off, end)))
            off = end
        }
        assertEquals(1, decoded.size)
        assertEquals(K10Protocol.CMD_LIVE_TUNE, decoded[0].cmd)
        assertEquals(145_800_000L, decoded[0].body.readU32LE(0))
        assertEquals(145_990_000L, decoded[0].body.readU32LE(4))
        assertEquals(670, decoded[0].body.readU16LE(8))
        assertEquals(0x10, decoded[0].body[12].toInt() and 0xFF)
    }

    @Test
    fun testSatPageFrameFormat() {
        val pts = List(24) { i -> K10Protocol.SatTrackPoint((i - 12).toByte(), (12 - i).toByte(), 850 + i * 10) }
        val frame = K10Protocol.makeSatPage(
            flags = 4,
            aosMs = 1_750_000_000_000L,
            losMs = 1_750_000_600_000L,
            down10Hz = 14_580_000L,
            up10Hz = 0L,
            name = "ISS-SSTV",
            points = pts
        )
        val parsed = K10Protocol.StreamParser().append(frame)
        assertEquals(1, parsed.size)
        assertEquals(K10Protocol.CMD_SAT_PAGE, parsed[0].cmd)
        assertEquals(28 + 24 * 4, parsed[0].body.size)
        assertEquals(4, parsed[0].body[0].toInt() and 0xFF)
        assertEquals(24, parsed[0].body[1].toInt() and 0xFF)
        assertEquals(14_580_000L, parsed[0].body.readU32LE(12))
    }


    @Test
    fun testChannelEncodeDecodeRoundtrip() {
        val ch = K10Channel(
            index = 5,
            rxFreq10Hz = K10Channel.fromMHz(145.82500),
            txOffset10Hz = 0L,
            offsetDir = K10OffsetDirection.NONE,
            txPower = K10TxPower.HIGH,
            bandwidth = K10Bandwidth.WIDE,
            modulation = K10Modulation.FM,
            rxCtcssTenths = 0,
            txCtcssTenths = 670,
            busyLock = true,
            txLock = false,
            name = "ISS-APRS"
        )
        val decoded = K10Channel.decode(5, ch.encode(), ch.encodeName(), ch.attrWord)
        assertFalse(decoded.isEmpty)
        assertEquals("ISS-APRS", decoded.name)
        assertEquals(145.82500, decoded.rxFreqMHz, 0.00002)
        assertEquals(670, decoded.txCtcssTenths)
        assertEquals(K10TxPower.HIGH, decoded.txPower)
        assertEquals(K10Bandwidth.WIDE, decoded.bandwidth)
        assertTrue(decoded.busyLock)
    }

    @Test
    fun testChannelKeepsWhatTheEditorDoesNotShow() {
        // 438.5 MHz, RX DCS N index 5, TX DCS I index 9, reversed, PTT ID, step 4
        val raw = ByteArray(16)
        val f = 43_850_000
        for (i in 0 until 4) raw[i] = (f ushr (8 * i)).toByte()
        raw[8] = 5; raw[9] = 9; raw[10] = 0x32; raw[12] = ((7 shl 2) or 1).toByte(); raw[13] = 4; raw[14] = 4
        val attr = 0x0100 or 0x80 or (2 shl 3) or 5
        val ch = K10Channel.decode(3, raw, null, attr)
        assertArrayEquals(raw, ch.encode())
        assertEquals(attr, ch.attrWord)
        // a CTCSS tone replaces the DCS of that side only
        val e = ch.copy(rxCtcssTenths = 670).encode()
        assertEquals(0x31, e[10].toInt())
        assertEquals(0, e[8].toInt())
        assertEquals(9, e[9].toInt())
        // the radio's bands start at 108 and 137 MHz
        assertEquals(0, K10Channel(index = 0, rxFreq10Hz = 8_800_000L).attrWord)
        assertEquals(1, K10Channel(index = 0, rxFreq10Hz = 12_000_000L).attrWord)
    }

    @Test
    fun testChannelWritesOnlyNeighboursTogether() {
        val runs = consecutiveRuns(listOf(9, 2, 3, 10, 5).map { K10Channel(index = it) })
        assertEquals(listOf(listOf(2, 3), listOf(5), listOf(9, 10)), runs.map { r -> r.map { it.index } })
    }

    @Test
    fun testTimeZoneMark() {
        assertArrayEquals(byteArrayOf(0x54, 0x5A, 40), K10MemoryMap.encodeTimeZone(40))
        assertEquals(12, K10MemoryMap.decodeTimeZone(byteArrayOf(0x54, 0x5A, 12)))
        assertNull(K10MemoryMap.decodeTimeZone(byteArrayOf(40, 0x5A, 12)))
        assertNull(K10MemoryMap.decodeTimeZone(byteArrayOf(-1, -1, -1)))
    }

    @Test
    fun testSettingsLongTextAndChanges() {
        val base = ByteArray(K10MemoryMap.SETTINGS_SIZE)
        val out = K10StockSettings(bootMsgLine1 = "一二三四五六七八九十", bootMsgLine2 = "B", rawBytes = base).encode()
        assertEquals("一二三四五", String(out, 0x0C8, 15, Charsets.UTF_8))
        assertEquals(0, out[0x0C8 + 15].toInt())
        assertEquals('B'.code, out[0x0D8].toInt())
        // other bytes of the sector alone are a change too: a StateFlow drops equal values
        assertNotEquals(K10StockSettings(rawBytes = ByteArray(384)), K10StockSettings(rawBytes = ByteArray(384) { 1 }))
        assertNotEquals(K10StockSettings(rawBytes = base), K10StockSettings(rawBytes = base, rogerMode = 1))
    }

    @Test
    fun testGateLineKeepsBytesAndRules() {
        fun rf(info: ByteArray, path: String = "WIDE1-1") =
            Ax25Aprs.decodeAX25(Ax25Aprs.encodeAX25("BG4XXX-9", "S32U6T", path, "") + info, AprsDirection.RX)!!
        val micE = byteArrayOf('`'.code.toByte(), '('.code.toByte(), '_'.code.toByte(), 0x1C, 0x7F, 0x1D, '!'.code.toByte(), '>'.code.toByte(), '/'.code.toByte())
        val pkt = rf(micE)
        assertNotNull(pkt.latitude)
        assertFalse(pkt.info.any { it.isISOControl() })
        val line = AprsIsClient.buildGateLine(pkt, "BG4YYY-10")!!
        val head = "BG4XXX-9>S32U6T,WIDE1-1,qAO,BG4YYY-10:".toByteArray(Charsets.ISO_8859_1)
        assertArrayEquals(head + micE + byteArrayOf(13, 10), line)

        assertNull(AprsIsClient.buildGateLine(rf(">x".toByteArray(), "RFONLY"), "BG4YYY"))
        assertNull(AprsIsClient.buildGateLine(rf(">x".toByteArray(), "NOGATE"), "BG4YYY"))
        assertNull(AprsIsClient.buildGateLine(rf("?APRS?".toByteArray()), "BG4YYY"))
        assertNull(AprsIsClient.buildGateLine(rf("}A1A>APRS,TCPIP,B1B*:>x".toByteArray()), "BG4YYY"))
        assertEquals(
            "A1A>APRS,qAO,BG4YYY:>x\r\n",
            String(AprsIsClient.buildGateLine(rf("}A1A>APRS:>x".toByteArray()), "BG4YYY")!!, Charsets.ISO_8859_1)
        )
        assertEquals("你好", rf(">你好".toByteArray()).comment)
    }

    @Test
    fun testStockSettingsAndAprsConfigRoundtrip() {
        val s = K10StockSettings(squelch = 4, dualWatch = true, crossBand = false, mainVfoB = true, timeZoneIndex = 40)
        val s2 = K10StockSettings.decode(s.encode(), 40)
        assertEquals(4, s2.squelch)
        assertTrue(s2.dualWatch)
        assertTrue(s2.mainVfoB)
        assertEquals(40, s2.timeZoneIndex)

        val cfg = K10AprsConfig(callsign = "BG4XXX", ssid = 7, pathIndex = 2, comment = "K10 Pro")
        val cfg2 = K10AprsConfig.decodePorted(cfg.encodePorted())
        assertEquals("BG4XXX", cfg2.callsign)
        assertEquals(7, cfg2.ssid)
        assertEquals("BG4XXX-7", cfg2.fullCallsign)
    }

    @Test
    fun testAx25PositionAndMessageRoundtrip() {
        val posInfo = Ax25Aprs.buildPositionInfo(31.2304, 121.4737, "/", "[", "Shanghai K10")
        val ax25Pos = Ax25Aprs.encodeAX25("BG4XXX-7", Ax25Aprs.DEFAULT_DEST, "WIDE1-1,WIDE2-1", posInfo)
        val pkt = Ax25Aprs.decodeAX25(ax25Pos, AprsDirection.RX)
        assertNotNull(pkt)
        assertEquals("BG4XXX-7", pkt!!.source)
        assertEquals(AprsPacketType.POSITION, pkt.type)
        assertEquals(31.2304, pkt.latitude!!, 0.002)
        assertEquals(121.4737, pkt.longitude!!, 0.002)

        val msgInfo = Ax25Aprs.buildMessageInfo("BG4YYY-9", "Hello K10", "42")
        val ax25Msg = Ax25Aprs.encodeAX25("BG4XXX-7", Ax25Aprs.DEFAULT_DEST, "WIDE1-1", msgInfo)
        val msgPkt = Ax25Aprs.decodeAX25(ax25Msg, AprsDirection.TX)
        assertNotNull(msgPkt)
        assertEquals(AprsPacketType.MESSAGE, msgPkt!!.type)
        assertEquals("BG4YYY-9", msgPkt.messageTo)
        assertEquals("Hello K10", msgPkt.messageText)
        assertEquals("42", msgPkt.messageId)
    }

    @Test
    fun testAdpcmAndLegacy12BitDecode() {
        val body = ByteArray(5 + K10AudioEngine.ADPCM_SAMPLES / 2)
        body[0] = 17
        body[1] = 1
        body[2] = 0x00
        body[3] = 0x01
        body[4] = 10
        val res = K10AudioEngine.decodeAdpcm(body)
        assertNotNull(res)
        assertEquals(17, res!!.first)
        assertTrue(res.second)
        assertEquals(K10AudioEngine.ADPCM_SAMPLES, res.third.size)

        val legacy = ByteArray(182)
        legacy[0] = 0xC0.toByte()
        val pcm12 = K10AudioEngine.decodeLegacy12Bit(legacy)
        assertNotNull(pcm12)
        assertEquals(120, pcm12!!.size)
    }

    /** A frame as the firmware's own coder makes it (1234 Hz), and the rate change behind it. */
    @Test
    fun testLinearFrameAndUpsampler() {
        val hex = "f0005d5d5e5d5d5e5e5d5288f9f101acf7060cfe5308f9f3018cf706ccfd7484f835028b7b07cafd9504f875026afb1788fd9684e7b702497b1848fdb684e7f70248ff1806fdb700d7f902277f29c6fcd880d63b0307ff2984fcf900c67b03067f3a84fc1981c5bd03e57e3a42fc3a01b5fd0bc5fe4a02f43b81b43d0ca47e5bc2f35b81a47d0c84fe5b80eb7c01947f14837e6c40eb9c8193bf14627e7c00ebbd0183ff1c"
        val (seq, gap, s) = K10AudioEngine.decodeLinear(ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() })!!
        assertEquals(240, seq)
        assertFalse(gap)
        assertEquals(listOf(3720, -20088, -20088, 5208, 5208, -18600), (s.take(4) + s.takeLast(2)).map { it.toInt() })
        assertEquals(3739304, s.sumOf { kotlin.math.abs(it.toInt()) })
        assertNull(K10AudioEngine.decodeLinear(ByteArray(164)))

        val fr = 13201.3 / 2
        val up = Upsampler()
        val x = ShortArray(248 * 400) { (12000 * kotlin.math.sin(2 * Math.PI * 1900 * it / fr)).toInt().toShort() }
        val whole = Upsampler().run(x)
        val parts = (0 until 400).flatMap { up.run(x.copyOfRange(it * 248, it * 248 + 248)).toList() }.toShortArray()
        assertArrayEquals("frame by frame as in one piece", whole, parts)
        assertEquals((248 * 400 * 40 + 32) / 33, whole.size)
        var c = 0.0
        var q = 0.0
        val w = 2 * Math.PI * 1900 / K10AudioEngine.SAMPLE_RATE
        for (i in 8000 until 16000) { c += whole[i] * kotlin.math.cos(w * i); q += whole[i] * kotlin.math.sin(w * i) }
        c *= 2.0 / 8000; q *= 2.0 / 8000
        var e = 0.0
        for (i in 8000 until 16000) { val d = whole[i] - c * kotlin.math.cos(w * i) - q * kotlin.math.sin(w * i); e += d * d }
        assertTrue("level", kotlin.math.abs(kotlin.math.hypot(c, q) - 12000) < 60)
        assertTrue("clean", (c * c + q * q) / 2 / (e / 8000) > 1e4)
    }

    @Test
    fun testSstvRobot36VisDecode() {
        val sr = K10AudioEngine.SAMPLE_RATE
        val pcmList = ArrayList<Short>(200_000)
        var phase = 0.0
        fun emitTone(freqHz: Double, durationSec: Double) {
            val n = (durationSec * sr).roundToInt()
            val step = 2.0 * PI * freqHz / sr
            for (i in 0 until n) {
                pcmList.add((sin(phase) * 20000.0).roundToInt().toShort())
                phase += step
            }
        }
        emitTone(1500.0, 0.25)
        emitTone(1900.0, 0.300)
        emitTone(1200.0, 0.010)
        emitTone(1900.0, 0.300)
        emitTone(1200.0, 0.030)
        val vis = 8
        var ones = 0
        for (bit in 0 until 7) {
            val b = (vis ushr bit) and 1
            if (b == 1) ones++
            emitTone(if (b == 1) 1100.0 else 1300.0, 0.030)
        }
        emitTone(if ((ones and 1) == 1) 1100.0 else 1300.0, 0.030)
        emitTone(1200.0, 0.030)

        for (line in 0 until 40) {
            emitTone(1200.0, 0.009)
            emitTone(1500.0, 0.003)
            emitTone(1900.0, 0.088)
            emitTone(if ((line and 1) == 0) 1500.0 else 2300.0, 0.0045)
            emitTone(1900.0, 0.0015)
            emitTone(1900.0, 0.044)
        }
        emitTone(1500.0, 0.2)

        val pcm = ShortArray(pcmList.size) { pcmList[it] }
        val decoded = mutableListOf<SstvImage>()
        val dec = SstvDecoder(sr, SstvMode.all)
        dec.onFinish = { decoded.add(it) }
        dec.feed(pcm)
        dec.finish()

        assertEquals(1, decoded.size)
        assertEquals("Robot 36", decoded[0].mode.name)
        assertTrue(decoded[0].lines >= 30)
    }

    @Test
    fun testAmsatHtmlParser() {
        val sampleHtml = """
            <table>
              <tr><td align="right"><a href="#">ISS_[FM]</a></td><td bgcolor="#648fff">Heard</td></tr>
              <tr><td align="right"><a href="#">SO-50_[FM]</a></td><td bgcolor="#ffb000">Beacon</td></tr>
              <tr><td align="right"><a href="#">AO-91_[FM]</a></td><td bgcolor="#dc267f">Not heard</td></tr>
            </table>
        """.trimIndent()
        val rows = AmsatStatus.resolve(AmsatStatus.parse(sampleHtml))
        assertEquals(3, rows.size)
        assertEquals(25544, rows[0].norad)
        assertEquals(AmsatStatus.State.ACTIVE, rows[0].state)
        assertEquals(27607, rows[1].norad)
        assertEquals(AmsatStatus.State.BEACON, rows[1].state)
        assertEquals(43017, rows[2].norad)
        assertEquals(AmsatStatus.State.NOT_HEARD, rows[2].state)
    }

    @Test
    fun testSatelliteLookAngleAndPassQuality() {
        val iss = SatelliteEngine.defaultCatalog.first { it.noradId == 25544 }.copy(
            tle1 = "1 25544U 98067A   25120.50000000  .00016717  00000-0  29850-3 0  9995",
            tle2 = "2 25544  51.6416 247.4627 0006703 130.5360 325.0288 15.49815350450001"
        )
        val t0 = 1_745_971_200_000L
        val la = SatelliteEngine.lookAngle(iss, t0, 31.2304, 121.4737)
        assertNotNull(la)
        assertTrue(la!!.rangeKm > 300.0 && la.rangeKm < 20000.0)
        val dl = la.dopplerDownlinkMHz(iss.downlinkMHz)
        assertTrue(abs(dl - iss.downlinkMHz) < 0.01)

        val pass = SatellitePass(
            satellite = iss,
            aosMs = t0,
            tcaMs = t0 + 300_000L,
            losMs = t0 + 600_000L,
            maxElevationDeg = 55.0,
            aosAzimuthDeg = 210.0,
            losAzimuthDeg = 35.0,
            trackPoints = emptyList()
        )
        val q = PassQuality.rate(pass, 31.2304, 121.4737)
        assertNotNull(q.grade)
    }

    @Test
    fun testSixDigitSatellite() {
        val json = """[{"tle0":"0 OBJECT F","tle1":"1 A0470U 26195F   26365.44795188  .00005386  00000-0  32555-3 0  9997","tle2":"2 A0470  97.5312  77.2400 0012198 186.7525 173.3542 15.11024339 19379","norad_cat_id":100470}]"""
        val now = 1_798_768_800_000L // 2027-01-01 10:00 in Shanghai
        val t = SatelliteEngine.parseSatnogs(json, 100470, now)!!
        assertEquals(null, SatelliteEngine.parseSatnogs(json, 100471, now))
        assertEquals(null, SatelliteEngine.parseSatnogs(json, 100470, now + 40L * 86_400_000L))
        assertEquals(null, SatelliteEngine.parseSatnogs("[]", 100470, now))
        assertEquals(339_999, SatelliteEngine.tleNumber("Z9999"))
        assertEquals(null, SatelliteEngine.tleNumber("I0001"))
        val jam = AmateurSatellite("user-1", 100470, "JAMX01", "SSTV", 435.175, 0.0).copy(tle1 = t.first, tle2 = t.second)
        // the team's schedule: 11:11:55 to 11:25:15, 27.7 degrees at most
        val el = (0..800 step 10).map { SatelliteEngine.lookAngle(jam, 1_798_773_115_000L + it * 1000L, 31.23, 121.45)!!.elevationDeg }
        assertEquals(27.7, el.maxOrNull()!!, 2.0)
        assertEquals(0.0, el.first(), 3.0)
        // above the horizon for 668 s there (SGP4, the iOS app); the schedule leaves some time at the end
        assertEquals(668.0, el.count { it > 0 } * 10.0, 20.0)
    }

    @Test
    fun testCustomSatellites() {
        val sat = """[{"norad_cat_id":100470,"name":"JAMX01"}]"""
        val tx = """[{"description":"Mode U - BPSK9k6 Beacon","status":"active","mode":"BPSK","uplink_low":null,"downlink_low":435075000},{"description":"Mode U - SSTV","status":"active","mode":"SSTV","uplink_low":null,"downlink_low":435175000},{"description":"Mode V/U - FM Voice Repeater","status":"active","mode":"FM","uplink_low":145950000,"downlink_low":435500000},{"description":"Digipeater","status":"invalid","mode":"FM","uplink_low":145950000,"downlink_low":435175000},{"description":"Mode U - FM Voice Beacon","status":"active","mode":"FM","uplink_low":null,"downlink_low":435175000},{"description":"X","status":"active","mode":"FM","uplink_low":null,"downlink_low":8200000000}]"""
        val c = SatelliteEngine.channels(100470, sat, tx)
        assertEquals(listOf("SSTV (435.175)", "FM Voice (435.175)", "FM Voice (435.500)"), c.map { it.channelLabel })
        assertEquals(listOf(0.0, 0.0, 145.95), c.map { it.uplinkMHz })
        assertEquals(emptyList<AmateurSatellite>(), SatelliteEngine.channels(1, sat, tx))
        assertEquals(listOf(88.5, 67.0, 67.0, null, null), listOf("V/U FM Voice (PL 88.5Hz)", "V/U FM Transponder CTCSS 67.0 Hz", "Mode V/U FM 67.0 PL", "Mode V/U - FM Transceiver", "AFSK 1143 Beacon").map(SatelliteEngine::toneIn))
        assertEquals(c, SatelliteEngine.customFromJson(SatelliteEngine.customToJson(c)))
        assertEquals(emptyList<AmateurSatellite>(), SatelliteEngine.customFromJson("broken"))
        assertEquals(SatelliteEngine.defaultCatalog.size, SatelliteEngine.defaultCatalog.map { it.id }.toSet().size)
    }
}
