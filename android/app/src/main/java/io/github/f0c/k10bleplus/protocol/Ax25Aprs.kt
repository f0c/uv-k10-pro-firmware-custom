package io.github.f0c.k10bleplus.protocol

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import kotlin.math.pow

enum class AprsPacketType(val label: String) {
    POSITION("POS"),
    MESSAGE("MSG"),
    WEATHER("WX"),
    OBJECT("OBJ"),
    STATUS("STAT"),
    OTHER("RAW")
}

enum class AprsDirection(val label: String) {
    RX("RX"),
    TX("TX"),
    NET("IS")
}

data class AprsPacket(
    val id: String = UUID.randomUUID().toString(),
    val timestampMs: Long = System.currentTimeMillis(),
    val direction: AprsDirection,
    val source: String,
    val destination: String,
    val path: String,
    val info: String,
    val type: AprsPacketType,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val symbolTable: String? = null,
    val symbolCode: String? = null,
    val comment: String = "",
    val messageTo: String? = null,
    val messageText: String? = null,
    val messageId: String? = null,
    val objectName: String? = null,
    /** The information field as received over RF, for the iGate. */
    val rawInfo: ByteArray? = null,
    /** Path of the frame on the air; for a third-party packet [path] is the inner station's. */
    val rfPath: String? = null,
    val courseDeg: Int? = null,
    val speedKmh: Double? = null,
    val altitudeM: Double? = null,
    val weather: String? = null
) {
    /** "12 km/h 090° · 1559 m · 21 °C ...", empty without any of them. */
    val details: String
        get() = listOfNotNull(
            speedKmh?.takeIf { it >= 1 }?.let { v ->
                String.format(Locale.US, "%.0f km/h", v) + (courseDeg?.let { String.format(Locale.US, " %03d°", it) } ?: "")
            },
            altitudeM?.let { String.format(Locale.US, "%.0f m", it) },
            weather
        ).joinToString(" · ")

    /** [details] and the comment, for the map. */
    val mapText: String get() = listOf(details, comment).filter { it.isNotEmpty() }.joinToString(" · ")

    val mapDisplayName: String get() = objectName?.takeIf { it.isNotEmpty() } ?: source
    val tnc2Line: String
        get() = if (path.isEmpty()) "$source>$destination:$info" else "$source>$destination,$path:$info"
}

object Ax25Aprs {
    const val DEFAULT_DEST = "APK10A"

    fun decodeAX25(frame: ByteArray, direction: AprsDirection = AprsDirection.RX): AprsPacket? {
        if (frame.size < 16) return null
        val dst = decodeAddress(frame, 0)
        val src = decodeAddress(frame, 7)
        var pos = 14
        val digis = mutableListOf<String>()
        if ((frame[13].toInt() and 0x01) == 0) {
            while (pos + 7 <= frame.size) {
                val d = decodeAddress(frame, pos)
                val repeated = (frame[pos + 6].toInt() and 0x80) != 0
                digis.add(if (repeated) "$d*" else d)
                val isLast = (frame[pos + 6].toInt() and 0x01) != 0
                pos += 7
                if (isLast) break
            }
        }
        pos += 2 // Control (0x03) + PID (0xF0)
        if (pos > frame.size) return null
        val raw = frame.copyOfRange(pos, frame.size)
        return fromParts(src, dst, digis.joinToString(","), raw, direction)
    }

    fun fromParts(src: String, dst: String, path: String, raw: ByteArray, direction: AprsDirection): AprsPacket {
        // One char per byte for the parsers: Mic-E positions use unprintable bytes
        val pkt = parseAprsInfo(src, dst, path, String(raw, StandardCharsets.ISO_8859_1), direction)
        return pkt.copy(
            info = displayText(pkt.info),
            comment = displayText(pkt.comment),
            messageText = pkt.messageText?.let { displayText(it) },
            messageId = pkt.messageId?.let { displayText(it) },
            objectName = pkt.objectName?.let { displayText(it) },
            rawInfo = raw,
            rfPath = path
        )
    }

    /** Latin-1 "bytes" to text for the screen: UTF-8 if it is, no control characters. */
    private fun displayText(latin1: String): String =
        String(latin1.toByteArray(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8)
            .map { if (it.isISOControl()) '.' else it }
            .joinToString("")

    fun parseTnc2Line(line: String, direction: AprsDirection = AprsDirection.NET): AprsPacket? {
        if (line.startsWith("#")) return null
        val gt = line.indexOf('>')
        val colon = line.indexOf(':')
        if (gt <= 0 || colon <= gt) return null
        val src = line.substring(0, gt).trim()
        val header = line.substring(gt + 1, colon)
        val comma = header.indexOf(',')
        val dst = if (comma >= 0) header.substring(0, comma) else header
        val path = if (comma >= 0) header.substring(comma + 1) else ""
        val info = line.substring(colon + 1)
        if (info.isEmpty()) return null
        return parseAprsInfo(src, dst, path, info, direction)
    }

    fun encodeAX25(
        source: String,
        destination: String = DEFAULT_DEST,
        path: String = "WIDE1-1,WIDE2-1",
        info: String
    ): ByteArray {
        val digis = path.split(",")
            .map { it.trim().uppercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .take(4)
        val out = ByteArrayOutputStream()
        out.write(encodeAddress(destination, isLast = false))
        out.write(encodeAddress(source, isLast = digis.isEmpty()))
        digis.forEachIndexed { idx, digi ->
            out.write(encodeAddress(digi, isLast = idx == digis.lastIndex))
        }
        out.write(0x03)
        out.write(0xF0)
        out.write(info.toByteArray(StandardCharsets.UTF_8))
        return out.toByteArray()
    }

    fun buildPositionInfo(
        lat: Double,
        lon: Double,
        symbolTable: String = "/",
        symbolCode: String = "[",
        comment: String = ""
    ): String {
        val latStr = K10AprsConfig.formatLat(lat)
        val lonStr = K10AprsConfig.formatLon(lon)
        val tbl = symbolTable.take(1).ifEmpty { "/" }
        val code = symbolCode.take(1).ifEmpty { "[" }
        return "!$latStr$tbl$lonStr$code$comment"
    }

    fun buildMessageInfo(to: String, text: String, msgId: String? = null): String {
        val padded = to.uppercase(Locale.US).take(9).padEnd(9, ' ')
        val clean = String(text.replace('\n', ' ').utf8Prefix(AprsTx.MESSAGE), StandardCharsets.UTF_8).replace("{", "(").replace("|", "/").replace("~", "-")
        return if (!msgId.isNullOrEmpty()) ":$padded:$clean{${msgId.take(5)}" else ":$padded:$clean"
    }

    private data class ParsedPos(
        val lat: Double, val lon: Double, val tbl: String, val code: String, val rest: String,
        val course: Int? = null, val knots: Double? = null, val altFt: Double? = null
    )

    fun parseAprsInfo(
        source: String,
        destination: String,
        path: String,
        info: String,
        direction: AprsDirection = AprsDirection.RX
    ): AprsPacket {
        val body = info.trimEnd('\r', '\n', '\u0000')

        // Third party (an iGate, another network): the station inside is the one that sent it
        if (body.startsWith("}")) parseTnc2Line(body.substring(1), direction)?.let { return it }

        var type = AprsPacketType.OTHER
        var pos: ParsedPos? = null
        var comment = body
        var msgTo: String? = null
        var msgText: String? = null
        var msgId: String? = null
        var objName: String? = null
        var wx: String? = null
        val first = body.firstOrNull()

        when (first) {
            null -> Unit
            '!', '=' -> {
                type = AprsPacketType.POSITION
                pos = parsePos(body.drop(1))
            }
            '/', '@' -> {
                type = AprsPacketType.POSITION
                pos = parsePos(body.drop(8))
            }
            '`', '\'', '\u001C', '\u001D' -> {
                type = AprsPacketType.POSITION
                pos = parseMicE(destination, body)
            }
            ';' -> {
                type = AprsPacketType.OBJECT
                if (body.length > 18) {
                    objName = body.substring(1, 10).trim().ifEmpty { null }
                    comment = body.substring(18)
                    if (body[10] != '_') pos = parsePos(comment)        // '_' = killed: not on the map
                }
            }
            ')' -> {
                type = AprsPacketType.OBJECT                            // a name of 3 to 9, '!' live, '_' killed
                val sep = (4..minOf(10, body.length - 1)).firstOrNull { body[it] == '!' || body[it] == '_' }
                if (sep != null) {
                    objName = body.substring(1, sep).trim().ifEmpty { null }
                    comment = body.substring(sep + 1)
                    if (body[sep] == '!') pos = parsePos(comment)
                }
            }
            ':' -> {
                type = AprsPacketType.MESSAGE
                if (body.length >= 11 && body[10] == ':') {
                    msgTo = body.substring(1, 10).trim()
                    var text = body.substring(11)
                    val brace = text.lastIndexOf('{')                   // {id or {id}reply-ack
                    if (brace >= 0) {
                        val id = text.substring(brace + 1).substringBefore('}')
                        if (id.length in 1..5) {
                            msgId = id
                            text = text.substring(0, brace)
                        }
                    }
                    msgText = text
                    comment = text
                }
            }
            '>' -> {
                type = AprsPacketType.STATUS
                comment = body.substring(1)
                if (comment.length >= 7 && comment[6] == 'z' && comment.take(6).all { it in '0'..'9' }) comment = comment.substring(7)
            }
            '_' -> {
                type = AprsPacketType.WEATHER                           // no position: _MMDDhhmm, then the weather
                wx = parseWeather(body.drop(9))
            }
            '$' -> {
                pos = parseNmea(body)
                if (pos != null) type = AprsPacketType.POSITION
            }
            else -> if (!body.startsWith("T#")) {                       // some old TNCs put text before the '!'
                val k = body.take(40).indexOf('!')
                if (k >= 0) pos = parsePos(body.substring(k + 1))
                if (pos != null) type = AprsPacketType.POSITION
            }
        }

        pos?.let { found ->
            var q = takeExtensions(found, micE = first == '`' || first == '\'' || first == '\u001C' || first == '\u001D')
            if (q.code == "_") {
                if (type == AprsPacketType.POSITION) type = AprsPacketType.WEATHER
                val wind = q.course?.let { String.format(Locale.US, "%03d/%03.0f", it, q.knots ?: 0.0) } ?: ""
                wx = parseWeather(wind + q.rest)
                q = q.copy(course = null, knots = null)
            }
            comment = q.rest
            pos = q
        }

        val at = pos
        return AprsPacket(
            direction = direction,
            source = source,
            destination = destination,
            path = path,
            info = body,
            type = type,
            latitude = at?.lat,
            longitude = at?.lon,
            symbolTable = at?.tbl,
            symbolCode = at?.code,
            comment = comment.trim(' '),
            messageTo = msgTo,
            messageText = msgText,
            messageId = msgId,
            objectName = objName,
            courseDeg = at?.course,
            speedKmh = at?.knots?.let { it * 1.852 },
            altitudeM = at?.altFt?.let { it * 0.3048 },
            weather = wx
        )
    }

    private fun parsePos(s: String): ParsedPos? {
        parseUncompressedPos(s)?.let { return it }
        val p = parseCompressedPos(s) ?: return null
        // two bytes and a type: course and speed, or the altitude
        val c = s[10].code - 33
        val v = s[11].code - 33
        val t = s[12].code - 33
        if (c !in 0..90 || v !in 0..90 || t < 0) return p
        return when {
            (t and 0x18) == 0x10 -> p.copy(altFt = 1.002.pow(c * 91 + v))
            c < 90 -> p.copy(course = c * 4, knots = 1.08.pow(v) - 1)
            else -> p
        }
    }

    /** Course / speed, altitude and the extra digits (DAO) in the text after a position: taken out of the text. */
    private fun takeExtensions(p: ParsedPos, micE: Boolean): ParsedPos {
        var q = p
        if (!micE && q.course == null) {
            Regex("^(\\d{3})/(\\d{3})").find(q.rest)?.let { m ->
                val course = m.groupValues[1].toInt()
                if (course <= 360) q = q.copy(course = course, knots = m.groupValues[2].toDouble(), rest = q.rest.substring(7))
            }
        }
        Regex("/A=(-?\\d{5,6})").find(q.rest)?.takeIf { it.value.length == 9 }?.let { m ->
            q = q.copy(altFt = m.groupValues[1].toDouble(), rest = q.rest.removeRange(m.range))
        }
        for (i in q.rest.indices.reversed()) {
            if (i < 4 || q.rest[i] != '!' || q.rest[i - 4] != '!') continue
            val d = q.rest[i - 3]
            val y = q.rest[i - 2].code
            val x = q.rest[i - 1].code
            val add = when {
                d in 'A'..'Z' && y in 48..57 && x in 48..57 -> Pair((y - 48) / 1000.0, (x - 48) / 1000.0)
                d in 'a'..'z' && y in 33..123 && x in 33..123 -> Pair((y - 33) / 9100.0, (x - 33) / 9100.0)
                else -> null
            } ?: continue
            q = q.copy(
                lat = q.lat + (if (q.lat < 0) -add.first else add.first) / 60.0,
                lon = q.lon + (if (q.lon < 0) -add.second else add.second) / 60.0,
                rest = q.rest.removeRange(i - 4, i + 1)
            )
            break
        }
        return q
    }

    private val WX_LENGTH = mapOf('c' to 3, 's' to 3, 'g' to 3, 't' to 3, 'r' to 3, 'p' to 3, 'P' to 3, 'h' to 2, 'b' to 5, 'L' to 3, 'l' to 3)

    /** 220/004g005t077r000p000P000h50b09900 -> "25 °C · 50% · 990.0 hPa · 6 km/h 220°" */
    private fun parseWeather(s: String): String? {
        val v = HashMap<Char, Int>()
        var i = 0
        if (s.length >= 7 && s[3] == '/') {
            s.substring(0, 3).toIntOrNull()?.let { v['c'] = it }
            s.substring(4, 7).toIntOrNull()?.let { v['s'] = it }
            i = 7
        }
        while (i < s.length) {
            val n = WX_LENGTH[s[i]] ?: break
            if (i + 1 + n > s.length) break
            val f = s.substring(i + 1, i + 1 + n)
            if (!f.all { it in '0'..'9' || it == '-' || it == '.' || it == ' ' }) break
            f.toIntOrNull()?.let { v[s[i]] = it }
            i += 1 + n
        }
        val out = mutableListOf<String>()
        v['t']?.let { out.add(String.format(Locale.US, "%.0f °C", (it - 32) / 1.8)) }
        v['h']?.let { out.add("${if (it == 0) 100 else it}%") }
        v['b']?.let { out.add(String.format(Locale.US, "%.1f hPa", it / 10.0)) }
        v['s']?.let { w ->
            out.add(String.format(Locale.US, "%.0f km/h", w * 1.609) + (v['c']?.let { String.format(Locale.US, " %03d°", it) } ?: ""))
        }
        v['r']?.takeIf { it > 0 }?.let { out.add(String.format(Locale.US, "%.1f mm/h", it * 0.254)) }
        return if (out.isEmpty()) null else out.joinToString(" · ")
    }

    /** $GPRMC / $GPGGA / $GPGLL (GN and the others too). */
    private fun parseNmea(s: String): ParsedPos? {
        val f = s.substringBefore('*').split(",")
        if (f[0].length != 6) return null
        val at = when (f[0].takeLast(3)) {
            "RMC" -> if (f.size >= 9 && f[2] == "A") 3 else return null
            "GGA" -> if (f.size >= 10 && f[6] != "0") 2 else return null
            "GLL" -> if (f.size >= 5) 1 else return null
            else -> return null
        }
        fun deg(v: String, n: Int): Double? {
            if (v.length <= n) return null
            val d = v.take(n).toIntOrNull() ?: return null
            val m = v.drop(n).toDoubleOrNull() ?: return null
            return d + m / 60.0
        }
        val la = deg(f[at], 2) ?: return null
        val lo = deg(f[at + 2], 3) ?: return null
        if (la !in 0.0..90.0 || lo !in 0.0..180.0) return null
        return ParsedPos(
            if (f[at + 1] == "S") -la else la, if (f[at + 3] == "W") -lo else lo, "/", "/", "",
            course = if (at == 3) f[8].toDoubleOrNull()?.toInt() else null,
            knots = if (at == 3) f[7].toDoubleOrNull() else null,
            altFt = if (at == 2) f[9].toDoubleOrNull()?.let { it / 0.3048 } else null
        )
    }

    private fun decodeAddress(data: ByteArray, offset: Int): String {
        val sb = StringBuilder(6)
        for (i in 0 until 6) {
            val ch = ((data[offset + i].toInt() and 0xFF) ushr 1).toChar()
            if (ch != ' ') sb.append(ch)
        }
        val ssid = ((data[offset + 6].toInt() and 0xFF) ushr 1) and 0x0F
        return if (ssid > 0) "$sb-$ssid" else sb.toString()
    }

    private fun encodeAddress(text: String, isLast: Boolean): ByteArray {
        val parts = text.uppercase(Locale.US).split("-", limit = 2)
        val call = parts[0]
        val ssid = if (parts.size > 1) (parts[1].toIntOrNull() ?: 0) and 0x0F else 0
        val out = ByteArray(7)
        for (i in 0 until 6) {
            val c = if (i < call.length) call[i].code else 0x20
            out[i] = ((c shl 1) and 0xFE).toByte()
        }
        out[6] = (0x60 or (ssid shl 1) or (if (isLast) 0x01 else 0x00)).toByte()
        return out
    }

    private fun parseUncompressedPos(s: String): ParsedPos? {
        if (s.length < 19) return null
        if (s[4] != '.' || (s[7] != 'N' && s[7] != 'S') || s[14] != '.' || (s[17] != 'E' && s[17] != 'W')) return null
        val latStr = s.substring(0, 7).replace(' ', '0')
        val lonStr = s.substring(9, 17).replace(' ', '0')
        val latDeg = latStr.substring(0, 2).toDoubleOrNull() ?: return null
        val latMin = latStr.substring(2).toDoubleOrNull() ?: return null
        val lonDeg = lonStr.substring(0, 3).toDoubleOrNull() ?: return null
        val lonMin = lonStr.substring(3).toDoubleOrNull() ?: return null
        var lat = latDeg + latMin / 60.0
        var lon = lonDeg + lonMin / 60.0
        if (s[7] == 'S') lat = -lat
        if (s[17] == 'W') lon = -lon
        val rest = if (s.length > 19) s.substring(19) else ""
        return ParsedPos(lat, lon, s[8].toString(), s[18].toString(), rest)
    }

    private fun parseCompressedPos(s: String): ParsedPos? {
        val bytes = s.toByteArray(StandardCharsets.US_ASCII)
        if (bytes.size < 13) return null
        val t = bytes[0].toInt() and 0xFF
        val validTbl = (t == 47 || t == 92 || t in 65..90 || t in 97..106)
        if (!validTbl) return null
        for (i in 1..8) {
            val b = bytes[i].toInt() and 0xFF
            if (b < 33 || b > 123) return null
        }
        val y = (bytes[1] - 33) * 753571 + (bytes[2] - 33) * 8281 + (bytes[3] - 33) * 91 + (bytes[4] - 33)
        val x = (bytes[5] - 33) * 753571 + (bytes[6] - 33) * 8281 + (bytes[7] - 33) * 91 + (bytes[8] - 33)
        val lat = 90.0 - y / 380926.0
        val lon = -180.0 + x / 190463.0
        if (lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0) return null
        val tbl = if (t in 97..106) (t - 97 + 48).toChar().toString() else t.toChar().toString()
        val code = (bytes[9].toInt() and 0xFF).toChar().toString()
        val rest = if (s.length > 13) s.substring(13) else ""
        return ParsedPos(lat, lon, tbl, code, rest)
    }

    private fun parseMicE(destination: String, info: String): ParsedPos? {
        val dst = destination.uppercase(Locale.US).take(6)
        if (dst.length < 6 || info.length < 9) return null
        val d = IntArray(6)
        for (i in 0 until 6) {
            d[i] = when (val c = dst[i]) {
                in '0'..'9' -> c - '0'
                in 'A'..'J' -> c - 'A'
                in 'P'..'Y' -> c - 'P'
                'K', 'L', 'Z' -> 0                                      // a digit left out
                else -> return null
            }
        }
        val b = IntArray(6) { info[it + 1].code - 28 }                  // may be control characters
        if (b.any { it !in 0..99 }) return null
        val lat = d[0] * 10 + d[1] + (d[2] * 10 + d[3] + (d[4] * 10 + d[5]) / 100.0) / 60.0
        var deg = b[0] + (if (dst[4] >= 'P') 100 else 0)
        if (deg in 180..189) deg -= 80 else if (deg in 190..199) deg -= 190
        val min = if (b[1] >= 60) b[1] - 60 else b[1]
        val lon = deg + (min + b[2] / 100.0) / 60.0
        if (lat > 90.0 || lon > 180.0) return null
        var knots = b[3] * 10 + b[4] / 10
        var course = (b[4] % 10) * 100 + b[5]
        if (knots >= 800) knots -= 800
        if (course >= 400) course -= 400

        // then maybe a character for the kind of radio, "xxx}" the altitude (base 91, +10000 m), the text, the radio
        var t = info.substring(9)
        var altFt: Double? = null
        val lead = t.firstOrNull()
        if (lead != null && lead in ">]`'") t = t.substring(1)
        if (t.length >= 4 && t[3] == '}' && t.take(3).all { it.code in 33..123 }) {
            altFt = ((t[0].code - 33) * 8281 + (t[1].code - 33) * 91 + (t[2].code - 33) - 10000) / 0.3048
            t = t.substring(4)
        }
        if ((lead == '>' || lead == ']') && t.isNotEmpty() && t.last() in "=^&") {
            t = t.dropLast(1)                                           // Kenwood
        } else if ((lead == '`' || lead == '\'') && t.length >= 2 && t[t.length - 2] in "_\"#\$%)(|:^*~") {
            t = t.dropLast(2)                                           // Yaesu, Byonics and others
        }
        return ParsedPos(
            if (dst[3] >= 'P') lat else -lat, if (dst[5] >= 'P') -lon else lon, info[8].toString(), info[7].toString(), t,
            course = if (knots > 0) course % 360 else null, knots = knots.toDouble(), altFt = altFt
        )
    }
}
