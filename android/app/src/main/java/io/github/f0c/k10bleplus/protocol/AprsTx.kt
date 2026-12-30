package io.github.f0c.k10bleplus.protocol

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Frames written here and sent by the radio (0x02DD, firmware 2.0.0x24): AX.25 without FCS, at most 158 bytes. */
object AprsTx {
    const val LONGEST = 158
    const val MESSAGE = 67
    enum class State { NONE, WAITING, SENT, DROPPED }
    /** [code] 0: taken, or only asked. */
    data class Reply(val code: Int, val state: State) {
        companion object {
            fun decode(b: ByteArray): Reply? = if (b.size < 2) null else Reply(b[0].toInt() and 0xFF, State.entries.getOrElse(b[1].toInt()) { State.NONE })
        }
    }

    /** ;NAME     *DDHHMMzLAT/LON;comment */
    fun objectInfo(name: String, lat: Double, lon: Double, symbol: String, comment: String, alive: Boolean, nowMs: Long = System.currentTimeMillis()): String {
        val n = name.trim().filter { it.code in 32..126 && it !in ";*_" }.take(9).ifEmpty { "OBJECT" }.padEnd(9)
        val t = SimpleDateFormat("ddHHmm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(nowMs))
        return ";$n${if (alive) '*' else '_'}${t}z${K10AprsConfig.formatLat(lat)}${symbol[0]}${K10AprsConfig.formatLon(lon)}${symbol[1]}" + comment.filter { it.code in 32..126 }
    }

    /** "WHO|ID" of every message another station has acknowledged. */
    fun acknowledged(packets: List<AprsPacket>): Set<String> = packets.mapNotNullTo(HashSet()) { p ->
        p.messageText?.takeIf { p.type == AprsPacketType.MESSAGE && p.direction != AprsDirection.TX && it.startsWith("ack") }
            ?.let { p.source.uppercase(Locale.US) + "|" + it.drop(3).substringBefore('}').trim() }
    }
}
