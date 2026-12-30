package io.github.f0c.k10bleplus

import io.github.f0c.k10bleplus.protocol.AprsDirection
import io.github.f0c.k10bleplus.protocol.AprsPacketType
import io.github.f0c.k10bleplus.protocol.AprsTx
import io.github.f0c.k10bleplus.protocol.Ax25Aprs
import io.github.f0c.k10bleplus.protocol.K10Protocol
import io.github.f0c.k10bleplus.sat.ArProjector
import io.github.f0c.k10bleplus.sat.PassQuality
import io.github.f0c.k10bleplus.sat.Terrain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class AprsTxTerrainTest {
    @Test
    fun framesForTheRadio() {
        assertEquals("!3000.00N/12100.00W>x", Ax25Aprs.buildPositionInfo(29.99999, -120.999999, "/", ">", "x"))
        assertEquals("!1220.74S/04507.41E[", Ax25Aprs.buildPositionInfo(-12.34567, 45.12345))
        val m = Ax25Aprs.buildMessageInfo("q9abc-9", "字".repeat(30) + "{|~\n", "42")
        assertTrue(m.startsWith(":Q9ABC-9  :") && m.endsWith("{42")); assertEquals(11 + 66 + 3, m.toByteArray().size)
        val f = Ax25Aprs.encodeAX25("Q0TEST-7", path = "WIDE1-1,WIDE2-2", info = "x".repeat(128))
        assertEquals(AprsTx.LONGEST, f.size)
        val p = K10Protocol.makeSendAprs(f)
        assertEquals("the whole frame, not 128 bytes of it", 4 + 4 + 4 + 158 + 4, p.size); assertEquals(158, p[8].toInt() and 0xFF)

        val o = AprsTx.objectInfo(" CAMP;01 long", 30.5, -100.25, "\\P", "see 你 me", true, 1_798_600_000_000)
        assertEquals(";CAMP01 lo*300306z3030.00N\\10015.00WPsee  me", o)
        val back = Ax25Aprs.decodeAX25(Ax25Aprs.encodeAX25("Q0TEST", path = "", info = o), AprsDirection.TX)!!
        assertEquals(AprsPacketType.OBJECT, back.type); assertEquals("CAMP01 lo", back.objectName); assertEquals(30.5, back.latitude!!, 1e-4); assertEquals(-100.25, back.longitude!!, 1e-4)
        assertEquals('_', AprsTx.objectInfo("A", 0.0, 0.0, "/;", "", false)[10])
    }

    @Test
    fun answersAndAcknowledgements() {
        fun r(vararg b: Int) = AprsTx.Reply.decode(ByteArray(b.size) { b[it].toByte() })
        assertEquals(AprsTx.Reply(0, AprsTx.State.WAITING), r(0, 1, 0, 0)); assertEquals(AprsTx.State.SENT, r(0, 2)!!.state); assertEquals(AprsTx.State.NONE, r(3, 9)!!.state); assertNull(r(0))
        fun rx(i: String, d: AprsDirection = AprsDirection.RX) = Ax25Aprs.decodeAX25(Ax25Aprs.encodeAX25("Q9ABC-9", path = "", info = i), d)!!
        assertEquals(setOf("Q9ABC-9|42", "Q9ABC-9|7"), AprsTx.acknowledged(listOf(rx(":Q0TEST-7 :ack42"), rx(":Q0TEST-7 :ack7}AB"), rx(":Q0TEST-7 :hello{9"), rx(":Q0TEST-7 :ack1", AprsDirection.TX))))
    }

    private val lat = 36.0; private val lon = 103.0
    private val east = 111_320 * cos(Math.toRadians(lat))

    @Test
    fun hillsAndHouses() {
        // a plain at 1500 m with a ridge 2 km east, 300 m high
        val ground = { _: Double, o: Double -> if ((o - lon) * east in 1950.0..2050.0) 1800.0 else 1500.0 }
        val h = Terrain.horizon(lat, lon, 1500.0, ground)
        assertEquals(Math.toDegrees(atan2(298.0, 2000.0)), h.at(90.0), 0.4); assertEquals(2000.0, h.dist[90], 60.0)
        assertTrue(abs(h.at(270.0)) < 1.0); assertEquals(h.at(0.0), h.at(360.0), 0.0); assertEquals(h.at(359.5), h.at(-.5), 1e-9)
        // a house 30 m high from 40 to 60 m north, 40 m wide; one without a height to the south
        fun at(e: Double, n: Double) = lat + n / 111_320 to lon + e / east
        fun box(a: Double, b: Double, height: Double?) = Terrain.House(listOf(at(-20.0, a), at(20.0, a), at(20.0, b), at(-20.0, b)), height)
        val l = listOf(box(40.0, 60.0, 30.0), box(-60.0, -40.0, null)); val flat = { _: Double, _: Double -> 1500.0 }
        val b = Terrain.houseHorizon(lat, lon, 1500.0, l, 0.0, flat)
        assertEquals(Math.toDegrees(atan2(28.0, 40.0)), b.at(0.0), 0.1); assertEquals(40.0, b.dist[0], 0.1); assertEquals(-90.0, b.at(90.0), 0.0); assertEquals("unknown and not counted", -90.0, b.at(180.0), 0.0)
        assertEquals(Math.toDegrees(atan2(16.0, 40.0)), Terrain.houseHorizon(lat, lon, 1500.0, l, 18.0, flat).at(180.0), 0.1)
        val both = h.with(b); assertEquals(b.el[0], both.el[0], 0.0); assertEquals(h.el[90], both.el[90], 0.0); assertEquals(-90.0, b.el[90], 0.0)
        at(0.0, 50.0).let { assertTrue(Terrain.inside(it.first, it.second, l[0])); assertFalse(Terrain.inside(lat, lon, l[0])) }

        // a pass from west to east through 60 degrees: the ridge takes its end
        val look = { t: Long -> (if (t < 300_000) 270.0 else 90.0) to 60.0 - abs(t - 300_000) / 5000.0 }
        val v = Terrain.visibility(0, 600_000, h, 5, look); val free = Terrain.visibility(0, 600_000, null, 5, look)
        assertEquals(595.0, free.visibleSec, 5.0); assertEquals(free.aboveSec, v.aboveSec, 0.0); assertEquals(42.0, (free.visibleSec - v.visibleSec), 6.0); assertEquals(v.visibleSec, v.longestSec, 6.0)
        assertEquals(PassQuality.Grade.EXCELLENT, PassQuality.rate(v).grade); assertEquals(60.0, PassQuality.rate(v).peakElDeg, 0.1)
        assertEquals(PassQuality.Grade.POOR, PassQuality.rate(Terrain.visibility(0, 600_000, Terrain.Horizon(DoubleArray(360) { 70.0 }), 5, look)).grade)
    }

    @Test
    fun heightsAndOpenStreetMap() {
        assertEquals(1500.5f, Terrain.terrarium((-0x1000000) or ((32768 + 1500) shl 8) or 128), 0.001f)
        val k = Terrain.tiles(lat, lon); assertTrue(k.size in 9..25)
        val g = Terrain.Grid(k.associateWith { t -> FloatArray(65536) { (t.x * 256 + it % 256).toFloat() } })
        val x = Terrain.tileXY(lat, lon, Terrain.ZOOM).first * 256 - .5
        assertEquals(x, g.elevation(lat, lon)!!, 0.05); assertNull(g.elevation(lat + 10, lon)); assertNotNull(g.elevation(lat + .2, lon - .25))
        val l = Terrain.houses("""{"elements":[{"type":"way","tags":{"building":"yes","height":"12.5 m"},"geometry":[{"lat":1,"lon":2},{"lat":1,"lon":3},{"lat":2,"lon":3}]},{"type":"way","tags":{"building:levels":"4;5"},"geometry":[{"lat":1,"lon":2},{"lat":1,"lon":3},{"lat":2,"lon":3}]},
            {"type":"relation","tags":{"building":"yes"},"members":[{"role":"outer","geometry":[{"lat":1,"lon":2},{"lat":1,"lon":3},{"lat":2,"lon":3}]},{"role":"inner","geometry":[{"lat":1,"lon":2},{"lat":1,"lon":3},{"lat":2,"lon":3}]}]},{"type":"way","geometry":[{"lat":1,"lon":2}]}]}""")
        assertEquals(listOf(12.5, 12.0, null), l.map { it.height })
        assertTrue(Terrain.query(1.5, -2.25).contains("around:800,1.500000,-2.250000"))
    }

    /** Android's matrix for a phone held upright, its camera towards [az] and [el]: columns are the phone's axes in the world. */
    private fun held(az: Double, el: Double): FloatArray {
        val a = Math.toRadians(az); val e = Math.toRadians(el)
        val f = doubleArrayOf(cos(e) * sin(a), cos(e) * cos(a), sin(e)); val r = doubleArrayOf(cos(a), -sin(a), 0.0)
        val u = doubleArrayOf(r[1] * f[2] - r[2] * f[1], r[2] * f[0] - r[0] * f[2], r[0] * f[1] - r[1] * f[0])
        return FloatArray(9) { val row = it / 3; when (it % 3) { 0 -> r[row]; 1 -> u[row]; else -> -f[row] }.toFloat() }
    }

    @Test
    fun cameraView() {
        val p = ArProjector(held(100.0, 30.0), 0.0, 0, 1000f, 2000f, 1500f)
        p.point(100.0, 30.0)!!.let { assertEquals(500f, it.first, 0.5f); assertEquals(1000f, it.second, 0.5f) }
        assertEquals(0.0, p.off(100.0, 30.0), 0.1)
        p.point(100.0, 40.0)!!.let { assertEquals("higher in the sky is higher on the screen", 1000 - 1500 * Math.tan(Math.toRadians(10.0)), it.second.toDouble(), 1.0) }
        assertTrue("to the right of it", p.point(110.0, 30.0)!!.first > 600)
        assertNull("behind", p.point(280.0, 30.0)); p.way(190.0, 30.0).let { assertTrue(it.first > 0) }; p.way(10.0, 30.0).let { assertTrue(it.first < 0) }
        // magnetic north 5 degrees west of true: the compass says 105 for a true 100
        ArProjector(held(105.0, 30.0), -5.0, 0, 1000f, 2000f, 1500f).point(100.0, 30.0)!!.let { assertEquals(500f, it.first, 0.5f) }
        // on its side, top to the left: the phone's right edge is up
        val r = held(100.0, 0.0); val side = FloatArray(9) { val row = it / 3; when (it % 3) { 0 -> r[row * 3 + 1]; 1 -> -r[row * 3]; else -> r[it] } }
        ArProjector(side, 0.0, 1, 2000f, 1000f, 1500f).let { q -> assertTrue(q.point(100.0, 10.0)!!.second < 400); assertTrue(q.point(110.0, 0.0)!!.first > 1200); assertTrue(hypot(q.point(100.0, 0.0)!!.first - 1000, q.point(100.0, 0.0)!!.second - 500) < 1) }
    }
}
