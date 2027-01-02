package io.github.f0c.k10bleplus.protocol

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Locale
import kotlin.math.roundToInt

/** Files with channels and settings. The same files as those of K10 BLE Plus on the iPhone: either app reads the other's. */
object K10Backup {
    private val MARK = "K10N".toByteArray()

    /** Records, names, attributes, "K10N", number of channels (u16). */
    fun channels(list: List<K10Channel>): ByteArray {
        val by = list.associateBy { it.index }
        val n = (by.keys.maxOrNull() ?: -1) + 1
        val out = ByteArrayOutputStream(n * 34 + 6)
        val all = (0 until n).map { by[it] ?: K10Channel.empty(it) }
        all.forEach { out.write(it.encode()) }
        all.forEach { out.write(it.encodeName()) }
        all.forEach { out.write(it.attrWord and 0xFF); out.write(it.attrWord ushr 8) }
        out.write(MARK); out.write(n and 0xFF); out.write(n ushr 8)
        return out.toByteArray()
    }

    /** null: not such a file. One without the mark holds the records only, no names. */
    fun channelsFrom(d: ByteArray): List<K10Channel>? {
        if (d.size >= 6 && d.copyOfRange(d.size - 6, d.size - 2).contentEquals(MARK)) {
            val n = d.readU16LE(d.size - 2)
            if (n > K10MemoryMap.MAX_CHANNELS || d.size != n * 34 + 6) return null
            return (0 until n).map { i ->
                // whether it is empty is for the record to say, not for the band in the attribute
                K10Channel.decode(i, d.copyOfRange(i * 16, i * 16 + 16), d.copyOfRange((n + i) * 16, (n + i) * 16 + 16), d.readU16LE(n * 32 + i * 2) and 0xFFF8)
            }
        }
        if (d.isEmpty() || d.size % 16 != 0 || d.size > K10MemoryMap.MAX_CHANNELS * 16) return null
        return (0 until d.size / 16).map { K10Channel.decode(it, d.copyOfRange(it * 16, it * 16 + 16)) }
    }

    /** What a file has goes into the list, slot by slot; its empty slots say nothing, neither .bin nor table clears a channel. */
    fun merge(now: List<K10Channel>, new: List<K10Channel>): List<K10Channel> {
        val by = (now + new.filter { !it.isEmpty }).associateBy { it.index }
        return (0..(by.keys.maxOrNull() ?: -1)).map { by[it] ?: K10Channel.empty(it) }
    }

    private const val HEAD = "Index,Name,RxMHz,OffsetMHz,OffsetDir,RxCTCSS,TxCTCSS,Power,Bandwidth,Modulation"

    fun csv(list: List<K10Channel>): String = buildString {
        append(HEAD).append(",BCL,TxLock\n")
        fun tone(t: Int) = if (t > 0) String.format(Locale.US, "%.1f", t / 10.0) else ""
        for (c in list.sortedBy { it.index }) if (!c.isEmpty) append(String.format(Locale.US, "%d,%s,%.5f,%.5f,%s,%s,%s,%s,%s,%s,%d,%d\n",
            c.index + 1, c.name.replace(',', ' ').replace('"', ' '), c.rxFreqMHz, c.txOffsetMHz, when (c.offsetDir) { K10OffsetDirection.PLUS -> "+"; K10OffsetDirection.MINUS -> "-"; else -> "NONE" },
            tone(c.rxCtcssTenths), tone(c.txCtcssTenths), c.txPower.shortLabel, if (c.bandwidth == K10Bandwidth.WIDE) "25k" else "12.5k", c.modulation.label, if (c.busyLock) 1 else 0, if (c.txLock) 1 else 0))
    }

    /**
     * The channels a table lists. The columns go by their names; without a first line with names, as [csv] writes them.
     * What a table cannot say (DCS, step, scan lists) is kept from [now] where the frequency is the same.
     */
    fun fromCsv(text: String, now: List<K10Channel> = emptyList()): List<K10Channel> {
        val rows = text.removePrefix("\uFEFF").lines().filter { it.isNotBlank() }.map { l -> l.split(',').map { it.trim().trim('"').trim() } }
        if (rows.isEmpty()) return emptyList()
        val named = rows[0][0].lowercase(Locale.US) in listOf("index", "channel")
        val cols = (if (named) rows[0] else HEAD.split(',')).mapIndexed { i, n -> n.lowercase(Locale.US) to i }.toMap()
        val there = now.associateBy { it.index }
        val out = LinkedHashMap<Int, K10Channel>()
        for (r in if (named) rows.drop(1) else rows) {
            fun at(name: String) = cols[name]?.let { r.getOrNull(it) }?.uppercase(Locale.US) ?: ""
            fun tone(name: String) = ((at(name).toDoubleOrNull() ?: 0.0) * 10).roundToInt().takeIf { it in 600..2600 } ?: 0
            val i = (at("index").ifEmpty { at("channel") }.toIntOrNull() ?: continue) - 1
            val mhz = at("rxmhz").toDoubleOrNull() ?: continue
            if (i !in 0 until K10MemoryMap.MAX_CHANNELS || mhz !in 0.1..1300.0) continue
            val hz = K10Channel.fromMHz(mhz)
            val was = there[i]?.takeIf { it.rxFreq10Hz == hz } ?: K10Channel.empty(i)
            val rx = tone("rxctcss"); val tx = tone("txctcss")
            out[i] = was.copy(
                rxFreq10Hz = hz, name = K10Channel.clipName(cols["name"]?.let { r.getOrNull(it) } ?: ""),
                txOffset10Hz = K10Channel.fromMHz(at("offsetmhz").toDoubleOrNull() ?: 0.0),
                offsetDir = when (at("offsetdir")) { "+", "PLUS" -> K10OffsetDirection.PLUS; "-", "MINUS" -> K10OffsetDirection.MINUS; else -> K10OffsetDirection.NONE },
                rxCtcssTenths = rx, txCtcssTenths = tx,
                rxDcsType = if (rx > 0) 0 else was.rxDcsType, txDcsType = if (tx > 0) 0 else was.txDcsType,
                txPower = when (at("power")) { "L", "LOW" -> K10TxPower.LOW; "M", "MID", "MEDIUM" -> K10TxPower.MEDIUM; "U", "USER" -> K10TxPower.USER; else -> K10TxPower.HIGH },
                bandwidth = if (at("bandwidth").let { "12" in it || it.startsWith("N") }) K10Bandwidth.NARROW else K10Bandwidth.WIDE,
                modulation = when (at("modulation")) { "AM" -> K10Modulation.AM; "USB" -> K10Modulation.USB; else -> K10Modulation.FM },
                busyLock = if (at("bcl").isEmpty()) was.busyLock else at("bcl") == "1", txLock = if (at("txlock").isEmpty()) was.txLock else at("txlock") == "1"
            )
        }
        return out.values.toList()
    }

    fun settings(s: K10StockSettings, a: K10AprsConfig, firmware: String, nowMs: Long): String = JSONObject()
        .put("version", 2)
        .put("exportedAt", nowMs / 1000.0 - 978_307_200.0)          // as Swift counts: seconds since 2001
        .put("firmwareVersion", firmware.ifEmpty { "UV-K10 Pro" })
        .put("stockSettings", fields(s))
        .put("aprsConfig", JSONObject().put("callsign", a.callsign).put("ssid", a.ssid).put("pathIndex", a.pathIndex).put("intervalMin", a.intervalMin)
            .put("symTable", a.symTable).put("symCode", a.symCode).put("comment", a.comment).put("fixedLatStr", "").put("fixedLonStr", "")
            .put("fixedLat", a.fixedLat).put("fixedLon", a.fixedLon).put("fixedAlt", 0))
        .toString(2)

    /** Settings from such a file, or from the bare block of the radio; null: neither. */
    fun settingsFrom(d: ByteArray): K10StockSettings? {
        if (d.size == K10MemoryMap.SETTINGS_SIZE) return K10StockSettings.decode(d)
        val o = try { JSONObject(String(d, Charsets.UTF_8)).optJSONObject("stockSettings") } catch (_: Exception) { null } ?: return null
        if (!o.has("squelch")) return null
        val z = K10StockSettings()
        return K10StockSettings(
            squelch = o.optInt("squelch", z.squelch),
            txTotMinutes = o.optInt("txTotMinutes", z.txTotMinutes),
            keyLock = o.optBoolean("keyLock", z.keyLock),
            voxEnable = o.optBoolean("voxEnable", z.voxEnable),
            voxLevel = o.optInt("voxLevel", z.voxLevel),
            micGain = o.optInt("micGain", z.micGain),
            channelDisplayMode = o.optInt("channelDisplayMode", z.channelDisplayMode),
            crossBand = o.optBoolean("crossBand", z.crossBand),
            batterySave = o.optInt("batterySave", z.batterySave),
            dualWatch = o.optBoolean("dualWatch", z.dualWatch),
            backlightSec = o.optInt("backlightSec", z.backlightSec),
            tailEliminate = o.optBoolean("tailEliminate", z.tailEliminate),
            narrowFm = o.optBoolean("narrowFm", z.narrowFm),
            keyBeep = o.optBoolean("keyBeep", z.keyBeep),
            keyMLong = o.optInt("keyMLong", z.keyMLong),
            sideKey1Short = o.optInt("sideKey1Short", z.sideKey1Short),
            sideKey1Long = o.optInt("sideKey1Long", z.sideKey1Long),
            sideKey2Short = o.optInt("sideKey2Short", z.sideKey2Short),
            sideKey2Long = o.optInt("sideKey2Long", z.sideKey2Long),
            scanResumeRaw = o.optInt("scanResumeRaw", z.scanResumeRaw),
            autoKeyLockSteps = o.optInt("autoKeyLockSteps", z.autoKeyLockSteps),
            powerOnDisplay = o.optInt("powerOnDisplay", z.powerOnDisplay),
            rogerMode = o.optInt("rogerMode", z.rogerMode),
            rpSte = o.optInt("rpSte", z.rpSte),
            mainVfoB = o.optBoolean("mainVfoB", z.mainVfoB),
            bootMsgLine1 = o.optString("bootMsgLine1", z.bootMsgLine1),
            bootMsgLine2 = o.optString("bootMsgLine2", z.bootMsgLine2),
            sideTone = o.optBoolean("sideTone", z.sideTone),
            dtmfPreloadMs = o.optInt("dtmfPreloadMs", z.dtmfPreloadMs),
            dtmfFirstPersistMs = o.optInt("dtmfFirstPersistMs", z.dtmfFirstPersistMs),
            dtmfHashPersistMs = o.optInt("dtmfHashPersistMs", z.dtmfHashPersistMs),
            dtmfCodePersistMs = o.optInt("dtmfCodePersistMs", z.dtmfCodePersistMs),
            dtmfCodeIntervalMs = o.optInt("dtmfCodeIntervalMs", z.dtmfCodeIntervalMs),
            dtmfUpCode = o.optString("dtmfUpCode", z.dtmfUpCode),
            dtmfDownCode = o.optString("dtmfDownCode", z.dtmfDownCode),
            scanListDefault = o.optInt("scanListDefault", z.scanListDefault),
            scanListPriorityEnabled = o.optBoolean("scanListPriorityEnabled", z.scanListPriorityEnabled),
            scanPriorityCh1 = o.optInt("scanPriorityCh1", z.scanPriorityCh1),
            scanPriorityCh2 = o.optInt("scanPriorityCh2", z.scanPriorityCh2),
            oneCallChannel = o.optInt("oneCallChannel", z.oneCallChannel),
            fLock = o.optInt("fLock", z.fLock),
            liveDtmf = o.optBoolean("liveDtmf", z.liveDtmf),
            batteryText = o.optInt("batteryText", z.batteryText),
            micBar = o.optBoolean("micBar", z.micBar),
            backlightTxRx = o.optInt("backlightTxRx", z.backlightTxRx),
            sideKey3Short = o.optInt("sideKey3Short", z.sideKey3Short),
            sideKey3Long = o.optInt("sideKey3Long", z.sideKey3Long),
            bleEnable = o.optBoolean("bleEnable", z.bleEnable),
            lockScope = o.optInt("lockScope", z.lockScope),
            sleepMinutes = o.optInt("sleepMinutes", z.sleepMinutes),
            rxTimer = o.optBoolean("rxTimer", z.rxTimer),
            lcdContrast = o.optInt("lcdContrast", z.lcdContrast),
            lcdInvert = o.optBoolean("lcdInvert", z.lcdInvert),
            gpsEnable = o.optBoolean("gpsEnable", z.gpsEnable),
            sbarClassic = o.optBoolean("sbarClassic", z.sbarClassic),
            guiClassic = o.optBoolean("guiClassic", z.guiClassic),
            totAlert = o.optInt("totAlert", z.totAlert),
            eotAlert = o.optInt("eotAlert", z.eotAlert),
            pwrUser = o.optInt("pwrUser", z.pwrUser),
            pttOnePush = o.optBoolean("pttOnePush", z.pttOnePush),
            timeZoneIndex = o.optInt("timeZoneIndex", z.timeZoneIndex),
            rawBytes = try { Base64.getDecoder().decode(o.optString("rawBytes")) } catch (_: Exception) { z.rawBytes }.takeIf { it.size >= K10MemoryMap.SETTINGS_SIZE } ?: z.rawBytes
        )
    }

    private fun fields(s: K10StockSettings) = JSONObject()
        .put("squelch", s.squelch)
        .put("txTotMinutes", s.txTotMinutes)
        .put("keyLock", s.keyLock)
        .put("voxEnable", s.voxEnable)
        .put("voxLevel", s.voxLevel)
        .put("micGain", s.micGain)
        .put("channelDisplayMode", s.channelDisplayMode)
        .put("crossBand", s.crossBand)
        .put("batterySave", s.batterySave)
        .put("dualWatch", s.dualWatch)
        .put("backlightSec", s.backlightSec)
        .put("tailEliminate", s.tailEliminate)
        .put("narrowFm", s.narrowFm)
        .put("keyBeep", s.keyBeep)
        .put("keyMLong", s.keyMLong)
        .put("sideKey1Short", s.sideKey1Short)
        .put("sideKey1Long", s.sideKey1Long)
        .put("sideKey2Short", s.sideKey2Short)
        .put("sideKey2Long", s.sideKey2Long)
        .put("scanResumeRaw", s.scanResumeRaw)
        .put("autoKeyLockSteps", s.autoKeyLockSteps)
        .put("powerOnDisplay", s.powerOnDisplay)
        .put("rogerMode", s.rogerMode)
        .put("rpSte", s.rpSte)
        .put("mainVfoB", s.mainVfoB)
        .put("bootMsgLine1", s.bootMsgLine1)
        .put("bootMsgLine2", s.bootMsgLine2)
        .put("sideTone", s.sideTone)
        .put("dtmfPreloadMs", s.dtmfPreloadMs)
        .put("dtmfFirstPersistMs", s.dtmfFirstPersistMs)
        .put("dtmfHashPersistMs", s.dtmfHashPersistMs)
        .put("dtmfCodePersistMs", s.dtmfCodePersistMs)
        .put("dtmfCodeIntervalMs", s.dtmfCodeIntervalMs)
        .put("dtmfUpCode", s.dtmfUpCode)
        .put("dtmfDownCode", s.dtmfDownCode)
        .put("scanListDefault", s.scanListDefault)
        .put("scanListPriorityEnabled", s.scanListPriorityEnabled)
        .put("scanPriorityCh1", s.scanPriorityCh1)
        .put("scanPriorityCh2", s.scanPriorityCh2)
        .put("oneCallChannel", s.oneCallChannel)
        .put("fLock", s.fLock)
        .put("liveDtmf", s.liveDtmf)
        .put("batteryText", s.batteryText)
        .put("micBar", s.micBar)
        .put("backlightTxRx", s.backlightTxRx)
        .put("sideKey3Short", s.sideKey3Short)
        .put("sideKey3Long", s.sideKey3Long)
        .put("bleEnable", s.bleEnable)
        .put("lockScope", s.lockScope)
        .put("sleepMinutes", s.sleepMinutes)
        .put("rxTimer", s.rxTimer)
        .put("lcdContrast", s.lcdContrast)
        .put("lcdInvert", s.lcdInvert)
        .put("gpsEnable", s.gpsEnable)
        .put("sbarClassic", s.sbarClassic)
        .put("guiClassic", s.guiClassic)
        .put("totAlert", s.totAlert)
        .put("eotAlert", s.eotAlert)
        .put("pwrUser", s.pwrUser)
        .put("pttOnePush", s.pttOnePush)
        .put("timeZoneIndex", s.timeZoneIndex)
        .put("rawBytes", Base64.getEncoder().encodeToString(s.rawBytes))
}
