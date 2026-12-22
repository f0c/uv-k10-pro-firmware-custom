package io.github.f0c.k10bleplus

import io.github.f0c.k10bleplus.aprs.AprsIsClient
import io.github.f0c.k10bleplus.protocol.AprsDirection
import io.github.f0c.k10bleplus.protocol.AprsPacket
import io.github.f0c.k10bleplus.protocol.AprsPacketType
import io.github.f0c.k10bleplus.protocol.Ax25Aprs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The examples of APRS 1.0.1 and what is common on the air, as AX.25 frames like the radio sends them. */
class AprsFormatsTest {
    private fun rf(info: ByteArray, dst: String = "APRS", path: String = "WIDE1-1"): AprsPacket =
        Ax25Aprs.decodeAX25(Ax25Aprs.encodeAX25("N0CALL-9", dst, path, "") + info, AprsDirection.RX)!!

    private fun rf(info: String, dst: String = "APRS"): AprsPacket = rf(info.toByteArray(Charsets.UTF_8), dst)

    private fun at(p: AprsPacket, lat: Double, lon: Double) {
        assertEquals(lat, p.latitude!!, 0.00005)
        assertEquals(lon, p.longitude!!, 0.00005)
    }

    private val la = 49 + 3.5 / 60
    private val lo = -(72 + 1.75 / 60)

    @Test
    fun positions() {
        var p = rf("!4903.50N/07201.75W-Test 001234")
        at(p, la, lo)
        assertEquals(AprsPacketType.POSITION, p.type)
        assertEquals("-", p.symbolCode)
        assertEquals("Test 001234", p.comment)

        p = rf("=4903.50N\\07201.75W#PHG5132/A=001234 hi")
        at(p, la, lo)
        assertEquals("\\", p.symbolTable)
        assertEquals(376.1, p.altitudeM!!, 0.1)
        assertEquals("PHG5132 hi", p.comment)

        p = rf("/092345z4903.50N/07201.75W>088/036Moving")
        at(p, la, lo)
        assertEquals(88, p.courseDeg)
        assertEquals(66.7, p.speedKmh!!, 0.1)
        assertEquals("Moving", p.comment)
        assertEquals("67 km/h 088° · Moving", p.mapText)
        at(rf("@092345/4903.50N/07201.75W>Test1234"), la, lo)

        p = rf("=/5L!!<*e7>7P[")
        at(p, 49.5, -72.75)
        assertEquals(88, p.courseDeg)
        assertEquals(67.1, p.speedKmh!!, 0.2)
        p = rf("=/5L!!<*e7OS]S")
        assertEquals(10004.0, p.altitudeM!! / 0.3048, 5.0)

        p = rf("!4903.50S/07201.75E-abc!W36!")
        at(p, -(49 + 3.503 / 60), 72 + 1.756 / 60)
        assertEquals("abc", p.comment)
        at(rf("X1J4 test !4903.50N/07201.75W#digi"), la, lo)
        assertEquals("兰州 你好", rf("!3603.36N/10343.03E[兰州 你好\r\n").comment)
    }

    @Test
    fun micE() {
        var p = rf("`(_fn\"Oj/", "S32U6T")
        at(p, 33 + 25.64 / 60, -(12 + 7.74 / 60))
        assertEquals(251, p.courseDeg)
        assertEquals(37.04, p.speedKmh!!, 0.1)
        p = rf("`(_fn\"Oj/`\"4T}Hello_%", "S32U6T")
        assertEquals(61.0, p.altitudeM!!, 0.5)
        assertEquals("Hello", p.comment)

        val rnd = Random(1)
        repeat(5000) {                          // any position, also with control characters, and byte for byte to APRS-IS
            val a = rnd.nextInt(90 * 6000)
            val o = rnd.nextInt(180 * 6000)
            val north = rnd.nextBoolean()
            val west = rnd.nextBoolean()
            val deg = o / 6000
            val m = o % 6000 / 100
            val digits = listOf(a / 60000, a / 6000 % 10, a % 6000 / 1000, a % 6000 / 100 % 10, a % 100 / 10, a % 10)
            val high = listOf(rnd.nextBoolean(), rnd.nextBoolean(), rnd.nextBoolean(), north, deg >= 100 || deg < 10, west)
            val dst = digits.indices.joinToString("") { (digits[it] + if (high[it]) 80 else 48).toChar().toString() }
            val d28 = if (deg < 10) deg + 118 else if (deg < 100) deg + 28 else if (deg < 110) deg + 8 else deg - 72
            val kn = rnd.nextInt(200)
            val course = rnd.nextInt(360)
            val info = listOf(
                96, d28, if (m < 10) m + 88 else m + 28, o % 100 + 28,
                kn / 10 + 28, kn % 10 * 10 + course / 100 + 28, course % 100 + 28, 62, 47
            ).map { it.toByte() }.toByteArray()
            val q = rf(info, dst)
            at(q, a / 6000.0 * (if (north) 1 else -1), o / 6000.0 * (if (west) -1 else 1))
            assertEquals(kn * 1.852, q.speedKmh!!, 0.01)
            assertArrayEquals(
                "N0CALL-9>$dst,WIDE1-1,qAO,BG0XXX-10:".toByteArray(Charsets.ISO_8859_1) + info + byteArrayOf(13, 10),
                AprsIsClient.buildGateLine(q, "BG0XXX-10")
            )
        }
    }

    @Test
    fun objectsMessagesStatus() {
        var p = rf(";LEADER   *092345z4903.50N/07201.75W>088/036")
        at(p, la, lo)
        assertEquals(AprsPacketType.OBJECT, p.type)
        assertEquals("LEADER", p.objectName)
        assertEquals(88, p.courseDeg)
        assertNull(rf(";LEADER   _092345z4903.50N/07201.75W>").latitude)
        p = rf(")AID #2!4903.50N/07201.75WA")
        at(p, la, lo)
        assertEquals("AID #2", p.objectName)

        p = rf(":WU2Z     :Testing{003")
        assertEquals("WU2Z", p.messageTo)
        assertEquals("Testing", p.messageText)
        assertEquals("003", p.messageId)
        p = rf(":WU2Z     :Hi {x{MM}AA")
        assertEquals("Hi {x", p.messageText)
        assertEquals("MM", p.messageId)
        assertEquals("ack003", rf(":KB2ICI-14:ack003").messageText)
        assertEquals("Net Control", rf(">092345zNet Control").comment)
        assertEquals("Hello", rf(">Hello").comment)
    }

    @Test
    fun weatherAndNmea() {
        var p = rf("_10090556c220s004g005t077r000p000P000h50b09900wRSW")
        assertEquals(AprsPacketType.WEATHER, p.type)
        assertEquals("25 °C · 50% · 990.0 hPa · 6 km/h 220°", p.weather)
        p = rf("@092345z4903.50N/07201.75W_220/004g005t-07r000p000P000h00b09900wRSW")
        at(p, la, lo)
        assertEquals("-22 °C · 100% · 990.0 hPa · 6 km/h 220°", p.weather)
        assertNull(p.courseDeg)

        p = rf("\$GPRMC,063909,A,3349.4302,N,11700.3721,W,43.022,89.3,291099,13.6,E*52")
        at(p, 33 + 49.4302 / 60, -(117 + 0.3721 / 60))
        assertEquals(89, p.courseDeg)
        p = rf("\$GPGGA,102705,5157.9762,N,00029.3256,W,1,04,2.0,75.7,M,47.6,M,,*62")
        at(p, 51 + 57.9762 / 60, -29.3256 / 60)
        assertEquals(75.7, p.altitudeM!!, 0.1)
        assertEquals(AprsPacketType.OTHER, rf("T#005,199,000,255,073,123,01101001").type)
        assertNull(rf("T#005,199!").latitude)
    }

    @Test
    fun thirdPartyAndBroken() {
        var p = rf("}W1AW>APRS,TCPIP,N0CALL*:!4903.50N/07201.75W-hi")
        at(p, la, lo)
        assertEquals("W1AW", p.source)
        assertNull(AprsIsClient.buildGateLine(p, "X"))
        p = rf("}W1AW>APRS,WIDE1:!4903.50N/07201.75W-hi")
        assertEquals(
            "W1AW>APRS,WIDE1,qAO,X:!4903.50N/07201.75W-hi\r\n",
            String(AprsIsClient.buildGateLine(p, "X")!!, Charsets.ISO_8859_1)
        )
        // the outer frame asks not to be gated
        assertNull(AprsIsClient.buildGateLine(rf("}W1AW>APRS:>x".toByteArray(), path = "RFONLY"), "X"))
        listOf(
            "", "!", "`", ";", ")", ":", "_", "$", "}", "@123", ")ab!", ":WU2Z", "`(_fn", "!4903.50N/072", "}}}}", "=/5L!!<*",
            "\$GPRMC", "\$GPGGA,,,,,,,,,", "!4903.50N/07201.75W_", "`(_fn\"Oj/`"
        ).forEach { assertTrue(rf(it).source == "N0CALL-9") }
    }
}
