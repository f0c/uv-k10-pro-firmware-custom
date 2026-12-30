package io.github.f0c.k10bleplus

import io.github.f0c.k10bleplus.protocol.K10AppConfig
import io.github.f0c.k10bleplus.protocol.K10Bandwidth
import io.github.f0c.k10bleplus.protocol.K10Channel
import io.github.f0c.k10bleplus.protocol.K10Modulation
import io.github.f0c.k10bleplus.protocol.K10OffsetDirection
import io.github.f0c.k10bleplus.protocol.K10Protocol
import io.github.f0c.k10bleplus.protocol.K10RfLog
import io.github.f0c.k10bleplus.protocol.K10TxPower
import io.github.f0c.k10bleplus.protocol.SiMode
import io.github.f0c.k10bleplus.protocol.SiProtocol
import io.github.f0c.k10bleplus.protocol.SiStatus
import io.github.f0c.k10bleplus.protocol.TrackPoint
import io.github.f0c.k10bleplus.protocol.Waypoint
import io.github.f0c.k10bleplus.protocol.readU16LE
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** tools/k10-vectors-test/protocol.json: the bytes the firmware's own code makes and reads, the same for the iPhone app. */
class VectorsTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun bytes(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    /** AB CD, length, command, length ... CRC, DC BA */
    private fun body(f: ByteArray) = hex(f.copyOfRange(8, f.size - 4))

    @Test
    fun sameAsTheFirmware() {
        val f = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "tools/k10-vectors-test/protocol.json") }.first { it.exists() }
        val cases = JSONObject(f.readText()).getJSONArray("cases")
        assertTrue(cases.length() > 20)
        val left = mutableSetOf<String>()
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val g = c.getJSONObject("given")
            val name = c.getString("kind") + " " + c.getString("name")
            fun n(k: String) = g.getInt(k)
            fun l(k: String) = g.getLong(k)
            when (c.getString("kind")) {
                "frame" -> assertEquals(name, c.getString("frame"), hex(K10Protocol.packFrame(n("cmd"), bytes(g.getString("body")))))
                "liveTune" -> assertEquals(name, c.getString("body"), body(K10Protocol.makeLiveTune(l("rx"), l("tx"), n("txTone"), n("rxTone"), n("noAck") == 1, n("vfo"), n("mod"), n("bw"), if (g.isNull("squelch")) null else n("squelch"))))
                "satPass" -> {
                    val p = g.getJSONArray("points")
                    val pts = (0 until p.length()).map { p.getJSONArray(it) }.map { K10Protocol.SatTrackPoint(it.getInt(0).toByte(), it.getInt(1).toByte(), it.getInt(2)) }
                    assertEquals(name, c.getString("body"), body(K10Protocol.makeSatPage(n("flags"), l("aos") * 1000, l("los") * 1000, l("down"), l("up"), g.getString("name"), pts, n("tone"))))
                }
                "siTune" -> assertEquals(name, c.getString("body"), hex(SiProtocol.tune(SiMode.of(n("mode")), l("hz"), n("bfo"), n("bw"), n("agc"), n("vol"), n("flags"))))
                "siScan" -> assertEquals(name, c.getString("body"), hex(SiProtocol.scan(SiMode.of(n("mode")), l("hz"), n("step"), n("count"))))
                "siScanReply" -> {
                    val p = g.getJSONArray("points")
                    assertEquals(name, (0 until p.length()).map { p.getJSONArray(it).getInt(0) to p.getJSONArray(it).getInt(1) }, SiProtocol.points(bytes(c.getString("body")), l("hz"), n("step"))!!.map { it.rssi to it.snr })
                }
                "siStatus" -> assertEquals(name, SiStatus(n("status"), n("active") == 1, SiMode.of(n("mode")), n("bw"), l("hz"), n("bfo"), n("agc"), n("vol"), n("rssi"), n("snr"), n("present") == 1, n("muted") == 1), SiStatus.decode(bytes(c.getString("body"))))
                "channel" -> {
                    val x = K10Channel(
                        index = 3, rxFreq10Hz = l("rx"), txOffset10Hz = l("offset"), offsetDir = K10OffsetDirection.fromCode(n("dir")), txPower = listOf(K10TxPower.LOW, K10TxPower.MEDIUM, K10TxPower.HIGH)[n("power")],
                        bandwidth = if (n("wide") == 1) K10Bandwidth.WIDE else K10Bandwidth.NARROW, modulation = K10Modulation.fromCode(n("mod")), stepIndex = n("step"), rxCtcssTenths = n("rxTone"), txCtcssTenths = n("txTone"),
                        busyLock = n("busyLock") == 1, txLock = n("txLock") == 1, compander = n("compander"), scanlistMask = n("scanlist"), name = g.getString("name")
                    )
                    val attribute = bytes(c.getString("attribute")).readU16LE(0)
                    assertEquals(name, c.getString("record"), hex(x.encode()))
                    assertEquals(name, c.getString("nameBytes"), hex(x.encodeName()))
                    assertEquals(name, attribute, x.attrWord)
                    assertEquals(name, x, K10Channel.decode(3, bytes(c.getString("record")), bytes(c.getString("nameBytes")), attribute))
                }
                "trackPoint" -> assertEquals(name, TrackPoint(l("utc"), n("lat") / 1e6, n("lon") / 1e6, n("alt"), n("kmh"), n("first") == 1), TrackPoint.decode(bytes(c.getString("record"))))
                "waypoint" -> {
                    val w = Waypoint(g.getString("name"), n("lat") / 1e6, n("lon") / 1e6, l("utc"))
                    assertEquals(name, c.getString("record"), hex(Waypoint.encode(listOf(w)).copyOf(32)))
                    assertEquals(name, listOf(w), Waypoint.decode(bytes(c.getString("record"))))
                }
                "appConfig" -> assertEquals(name, c.getString("body"), hex(K10AppConfig.request(l("session"), g.getString("app"), n("offset"), n("length"), l("magic"), null)))
                "rfLog" -> {
                    val e = K10RfLog.decode(bytes(c.getString("record")))!!
                    assertEquals(name, listOf<Any?>(l("freq"), l("utc").takeIf { it != 0L }, n("seconds"), n("channel").takeIf { it != 0xFFFF }, l("seq"), n("flags") and 1 == 1, (n("flags") shr 5) - 1),
                        listOf<Any?>(e.freq10Hz, e.utc, e.seconds, e.channel, e.sequence, e.tx, e.bank))
                    assertEquals(name, n("level"), if (e.tx) e.meter else -e.dbm!!)
                }
                else -> left += c.getString("kind")
            }
        }
        assertEquals("only what this app does not read may be left out", emptySet<String>(), left)
    }
}
