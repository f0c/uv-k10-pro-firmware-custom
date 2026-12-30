package io.github.f0c.k10bleplus.protocol

/** The radio's own APRS log: record seq at 0x0E1000 + (seq % 240) * 256, a sector is erased when the ring comes to it. */
object K10AprsLog {
    const val SECTOR = K10MemoryMap.APRS_LOG_SLOTS_PER_SECTOR * K10MemoryMap.APRS_LOG_SLOT_SIZE
    const val SECTORS = K10MemoryMap.APRS_LOG_SLOTS / K10MemoryMap.APRS_LOG_SLOTS_PER_SECTOR
    /** utc 0: received before the radio's clock was set. */
    class Record(val seq: Long, val utc: Long, val packet: AprsPacket)

    fun at(sector: Int) = K10MemoryMap.APRS_LOG_BASE + sector * SECTOR
    private fun holds(seq: Long, slot: Int) = seq != 0xFFFFFFFFL && (seq % K10MemoryMap.APRS_LOG_SLOTS).toInt() == slot

    /** The sectors with records, the newest first, from the number at the start of each. */
    fun order(first: List<Long>): List<Int> =
        first.indices.filter { holds(first[it], it * K10MemoryMap.APRS_LOG_SLOTS_PER_SECTOR) }.sortedByDescending { first[it] }

    fun decode(sector: Int, raw: ByteArray): List<Record> = (0 until K10MemoryMap.APRS_LOG_SLOTS_PER_SECTOR).mapNotNull { i ->
        val o = i * K10MemoryMap.APRS_LOG_SLOT_SIZE
        val seq = raw.readU32LE(o)
        if (!holds(seq, sector * K10MemoryMap.APRS_LOG_SLOTS_PER_SECTOR + i)) return@mapNotNull null
        var end = o + 24
        while (end < o + K10MemoryMap.APRS_LOG_SLOT_SIZE && raw[end].toInt() != 0) end++
        val utc = raw.readU32LE(o + 4).let { if (it > 1_500_000_000L) it else 0L }
        val p = Ax25Aprs.decodeAX25(raw.copyOfRange(o + 24, end), if (raw[o + 0x14].toInt() == 'T'.code) AprsDirection.TX else AprsDirection.RX) ?: return@mapNotNull null
        Record(seq, utc, p.copy(timestampMs = if (utc > 0) utc * 1000 else System.currentTimeMillis()))
    }

    /** The phone's clock and the radio's differ by a little; without a time only the frame itself tells. */
    fun isKnown(r: Record, have: List<AprsPacket>) = have.any { it.tnc2Line == r.packet.tnc2Line && (r.utc == 0L || kotlin.math.abs(it.timestampMs - r.packet.timestampMs) < 5000) }
}

/** A packet as a line of the file that keeps them: time, direction, path on the air, the frame in TNC2 with its bytes in hex. */
object AprsKept {
    fun line(p: AprsPacket): String =
        "${p.timestampMs}\t${p.direction.name}\t${p.source}\t${p.destination}\t${p.rfPath ?: p.path}\t" + (p.rawInfo ?: p.info.toByteArray()).joinToString("") { "%02x".format(it) }

    fun packet(s: String): AprsPacket? = try {
        val f = s.split('\t')
        val info = f[5].chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        Ax25Aprs.fromParts(f[2], f[3], f[4], info, AprsDirection.valueOf(f[1])).copy(timestampMs = f[0].toLong())
    } catch (_: Exception) { null }
}
