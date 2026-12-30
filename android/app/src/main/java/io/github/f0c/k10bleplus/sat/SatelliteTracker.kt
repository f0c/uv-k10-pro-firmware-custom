package io.github.f0c.k10bleplus.sat

import android.content.Context
import io.github.f0c.k10bleplus.protocol.K10Protocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Automatic satellite pass watcher, Doppler scheduler, AMSAT status filter, and pass quality rater.
 * Ported directly from iOS SatelliteTracker.swift.
 */
class SatelliteTracker(
    context: Context,
    private val isConnected: () -> Boolean,
    private val isBusy: () -> Boolean,
    private val getObserver: () -> Pair<Double, Double>,
    private val getAudioPrefs: () -> Triple<Boolean, Boolean, Boolean>, // wanted, record, sstv
    private val applyAudioPrefs: (wanted: Boolean, record: Boolean, sstv: Boolean) -> Unit,
    private val setAudioSatellite: (name: String?, freq10Hz: Long) -> Unit,
    private val onLiveTune: (rxMHz: Double, txMHz: Double?, txToneHz: Double?, noAck: Boolean, squelch: Int?) -> Unit,
    private val onSendSatPage: (ByteArray) -> Unit,
    private val onReloadConfig: suspend () -> Unit,
    private val onRecomputePasses: () -> Unit,
    private val audioFlows: () -> Boolean,         // audio frames came in the last 2 s
    private val satTakesTone: () -> Boolean,
    private val hasFix: () -> Boolean = { false }
) {
    enum class CapturePhase { ARMED, ACTIVE }

    data class Capture(
        val sat: AmateurSatellite,
        val aosMs: Long,
        val losMs: Long,
        val maxElDeg: Double,
        val phase: CapturePhase = CapturePhase.ARMED
    ) {
        val startMs: Long get() = aosMs - 30_000L
        val endMs: Long get() = losMs + 30_000L
    }

    private val prefs = context.getSharedPreferences("k10_sat_tracker", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _amsat = MutableStateFlow<List<AmsatStatus.Row>>(emptyList())
    val amsat: StateFlow<List<AmsatStatus.Row>> = _amsat.asStateFlow()

    private val _quality = MutableStateFlow<Map<String, PassQuality>>(emptyMap())
    val quality: StateFlow<Map<String, PassQuality>> = _quality.asStateFlow()

    private val _tracking = MutableStateFlow(false)
    val tracking: StateFlow<Boolean> = _tracking.asStateFlow()

    private val _capture = MutableStateFlow<Capture?>(null)
    val capture: StateFlow<Capture?> = _capture.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val _onlyRunning = MutableStateFlow(prefs.getBoolean("only_running", true))
    val onlyRunning: StateFlow<Boolean> = _onlyRunning.asStateFlow()

    private var target: AmateurSatellite? = null
    private var lastTuneRxHz: Long = 0L
    private var lastTuneTxHz: Long = 0L
    private var lastTuneAtMs: Long = 0L
    private var passesAtMs: Long = System.currentTimeMillis()
    private var beforePrefs = Triple(false, true, true)
    private var needsRestore = false
    private var tickerJob: Job? = null
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    init {
        tickerJob = scope.launch {
            while (isActive) {
                tick()
                delay(1000L)
            }
        }
    }

    fun setOnlyRunning(enabled: Boolean) {
        _onlyRunning.value = enabled
        prefs.edit().putBoolean("only_running", enabled).apply()
        onRecomputePasses()
    }

    suspend fun refreshAmsatStatus() {
        val rows = AmsatStatus.fetchLive()
        if (rows.isNotEmpty()) {
            _amsat.value = rows
        }
    }

    fun amsatRows(noradId: Int): List<AmsatStatus.Row> =
        _amsat.value.filter { it.norad == noradId }
            .sortedWith(compareByDescending<AmsatStatus.Row> { it.state.rank }.thenByDescending { it.atMs ?: 0L })

    fun isListed(noradId: Int): Boolean {
        if (!_onlyRunning.value) return true
        val rows = amsatRows(noradId)
        return rows.isEmpty() || rows.any { it.state.running }
    }

    fun ratePasses(passes: List<SatellitePass>) {
        passesAtMs = System.currentTimeMillis()
        val (lat, lon) = getObserver()
        scope.launch(Dispatchers.Default) {
            val map = HashMap<String, PassQuality>(passes.size)
            for (p in passes) {
                map[p.id] = PassQuality.rate(p, lat, lon)
            }
            _quality.value = map
            // again with the hills around: only for a real position, and only once that is known
            if (!hasFix()) return@launch
            val h = horizonAt(lat, lon) ?: return@launch
            _quality.value = passes.associate { it.id to PassQuality.rate(it, lat, lon, h) }
        }
    }

    private val terrain = TerrainStore(context.applicationContext)
    private var horizonFor: Pair<Double, Double>? = null
    private val _horizon = MutableStateFlow<Terrain.Horizon?>(null)
    /** What the hills hide where the phone is; null: not known. */
    val horizon: StateFlow<Terrain.Horizon?> = _horizon.asStateFlow()
    private suspend fun horizonAt(lat: Double, lon: Double): Terrain.Horizon? {
        horizonFor?.let { (a, o) -> if (abs(a - lat) < 0.003 && abs(o - lon) < 0.003) return _horizon.value }
        return try {
            val g = terrain.grid(lat, lon)
            g.elevation(lat, lon)?.let { Terrain.horizon(lat, lon, it, g::elevation) }?.also { _horizon.value = it; horizonFor = lat to lon }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }

    fun setTarget(sat: AmateurSatellite) {
        if (_capture.value?.phase == CapturePhase.ACTIVE || target == sat) return
        if (_tracking.value && target != null && target?.noradId != sat.noradId) return     // another one is tracked: only its page is looked at
        target = sat
        lastTuneRxHz = 0L
        lastTuneTxHz = 0L
        lastTuneAtMs = 0L
        _notice.value = null
        // another transponder of the tracked one: the radio goes on with the new pass table
        if (_tracking.value) trackedPass?.takeIf { it.satellite.noradId == sat.noradId }?.let { sendPage(it, sat) }
    }

    fun isTracking(sat: AmateurSatellite): Boolean = _tracking.value && target?.noradId == sat.noradId

    fun setTracking(on: Boolean, sat: AmateurSatellite, pass: SatellitePass) {
        if (_capture.value?.phase == CapturePhase.ACTIVE) return
        trackEndMs = 0L
        if (!on) {
            if (_tracking.value) leave(cancel = false)
            return
        }
        target = sat
        trackedPass = pass
        _tracking.value = true
        forgetTune()
        sendPage(pass, sat)
        if (!radioTunes(sat, System.currentTimeMillis())) tune(noAck = false)
    }

    private var trackedPass: SatellitePass? = null
    private fun forgetTune() {
        lastTuneRxHz = 0L
        lastTuneTxHz = 0L
        lastTuneAtMs = 0L
    }

    private var armedPass: SatellitePass? = null

    /** Connected again: the radio may not have the pass it is to open Sat for. */
    fun linkUp() {
        linkAtMs = System.currentTimeMillis()
        forgetTune()
        if (_capture.value?.phase == CapturePhase.ARMED) armedPass?.let { sendPage(it, _capture.value?.sat) }
    }

    /**
     * "Tune now". Usually one tuning; from a minute before AOS to LOS the radio also gets the pass (it opens
     * Sat then) and tracking goes on: with Sat open, a single tuning would leave the frequency where it is.
     */
    fun tuneNow(sat: AmateurSatellite, pass: SatellitePass) {
        val live = _capture.value?.phase == CapturePhase.ACTIVE
        if (live && target?.noradId != sat.noradId) return
        if (!live && target != sat) {
            if (_tracking.value && target?.noradId != sat.noradId) {
                _tracking.value = false
                trackEndMs = 0L
            }
            target = sat
            forgetTune()
        }
        val now = System.currentTimeMillis()
        if (now < pass.aosMs - 60_000L || now >= pass.losMs) { tune(noAck = false); return }
        if (live) {
            sendPage(pass, sat)
            if (!radioTunes(sat, now)) tune(noAck = false)
        } else {
            setTracking(true, sat, pass)
            trackEndMs = pass.losMs + 30_000L
        }
    }

    // Who tunes. The stock BLE module stops taking the phone's commands when they meet the audio, and only a new
    // connection helps. So during a pass the phone sends the pass table once and Sat, on the radio, works out the
    // Doppler by itself. While Sat is open the squelch is too: audio keeps coming, and as long as it does the phone
    // sends nothing. No audio (Sat not installed, older firmware, the radio left in a menu): the phone tunes.
    private class Page(val satId: String, val aosMs: Long, val losMs: Long, val atMs: Long)
    private var page: Page? = null
    private var linkAtMs = 0L
    private var phoneTunes = false

    private fun radioTunes(sat: AmateurSatellite, now: Long): Boolean {
        val p = page ?: return false
        if (p.satId != sat.id || phoneTunes || !getAudioPrefs().first) return false
        if (now < p.aosMs - 60_000L || now >= p.losMs + 30_000L) return false
        if (sat.toneHz != null && !sat.isReceiveOnly && !satTakesTone()) return false
        if (audioFlows()) return true
        if (now - maxOf(p.atMs, p.aosMs - 30_000L, linkAtMs) < PATIENCE_MS) return true
        phoneTunes = true
        return false
    }

    /** The radio tunes itself through a pass: other commands (reading the settings after connecting) wait too. */
    val hush: Boolean
        get() = _tracking.value && target?.let { radioTunes(it, System.currentTimeMillis()) } == true

    private var trackEndMs = 0L

    /**
     * Stop tracking, close Sat on the radio, and give the radio its own channel and squelch back. A pass armed for
     * later stays. cancel (the button): the one that is being received, or is about to be, is given up too.
     */
    fun leave(cancel: Boolean = true) {
        trackEndMs = 0L
        val c = _capture.value
        if (c?.phase == CapturePhase.ACTIVE && !cancel) return
        _tracking.value = false
        forgetTune()
        _notice.value = null
        needsRestore = true
        if (c != null && System.currentTimeMillis() >= c.aosMs - 60_000L) {
            if (cancel) disarm()            // else it goes on from here, and restores at its end
            return
        }
        release()
    }

    private var needsRelease = false
    private var needsClear = false
    private var releasing = false

    /** Take the pass back (Sat 2.2 closes then) and read the settings again when they were changed; later when not connected. */
    private fun release(clear: Boolean = true) {
        if (clear) needsClear = true
        needsRelease = true
        if (!isConnected() || releasing) return
        val clearNow = needsClear
        val reload = needsRestore
        needsRelease = false
        needsClear = false
        needsRestore = false
        releasing = true
        if (clearNow) onSendSatPage(K10Protocol.makeSatPage(flags = 0x80, aosMs = 0L, losMs = 0L, down10Hz = 0L, up10Hz = 0L, name = "", points = emptyList()))
        scope.launch {
            try {
                if (reload) onReloadConfig()
            } catch (_: Exception) {
                needsRestore = true
                needsRelease = true
            }
            releasing = false
            forgetTune()
            if (!clearNow || (armedPass == null && !_tracking.value)) return@launch
            delay(2500L)                    // Sat looks once a second: a page right behind it would hide that the pass was taken back
            val c = _capture.value
            val armed = armedPass
            if (c != null && armed != null) sendPage(armed, c.sat)
            else if (_tracking.value) trackedPass?.let { sendPage(it) }
        }
    }

    /** The transponder that is chosen: pass.satellite is only the first one of that satellite. */
    fun sendPage(pass: SatellitePass, chosen: AmateurSatellite? = target) {
        if (!isConnected()) return
        val sat = chosen?.takeIf { it.noradId == pass.satellite.noradId } ?: pass.satellite
        page = Page(sat.id, pass.aosMs, pass.losMs, System.currentTimeMillis())
        phoneTunes = false
        onSendSatPage(K10Protocol.packFrame(K10Protocol.CMD_SAT_PAGE, passPage(pass, sat)))
    }

    /** What the radio needs of a pass (0x07D4). */
    fun passPage(pass: SatellitePass, sat: AmateurSatellite): ByteArray {
        val (lat, lon) = getObserver()
        val span = (pass.losMs - pass.aosMs).toDouble()
        val pts = ArrayList<K10Protocol.SatTrackPoint>(24)
        for (i in 0 until 24) {
            val t = pass.aosMs + (span * i / 23.0).roundToLong()
            val la = SatelliteEngine.lookAngle(sat, t, lat, lon) ?: continue
            val r = max(0.0, min(120.0, (90.0 - la.elevationDeg) * 120.0 / 90.0))
            val azRad = la.azimuthDeg * PI / 180.0
            val east = (r * sin(azRad)).roundToInt().coerceIn(-127, 127).toByte()
            val north = (r * cos(azRad)).roundToInt().coerceIn(-127, 127).toByte()
            val km = la.rangeKm.roundToInt().coerceIn(0, 65535)
            pts.add(K10Protocol.SatTrackPoint(east, north, km))
        }
        val m = sat.mode.uppercase(Locale.US)
        var flags = 0
        if (m.contains("APRS")) flags = flags or 2
        if (sat.isReceiveOnly) flags = flags or 4
        if (sat.isSstv) flags = flags or 16
        if (m.contains("USB") || m.contains("SSB") || m.contains("CW") || m.contains("LIN")) flags = flags or 8
        return K10Protocol.satPage(
            flags = flags,
            aosMs = pass.aosMs,
            losMs = pass.losMs,
            down10Hz = (sat.downlinkMHz * 100_000.0).roundToLong(),
            up10Hz = if (sat.isReceiveOnly) 0L else (sat.uplinkMHz * 100_000.0).roundToLong(),
            name = sat.shortName,
            points = pts,
            toneTenths = if (sat.isReceiveOnly) 0 else ((sat.toneHz ?: 0.0) * 10.0).roundToInt()
        )
    }

    fun tune(noAck: Boolean) {
        val sat = target ?: return
        val (lat, lon) = getObserver()
        val la = SatelliteEngine.lookAngle(sat, System.currentTimeMillis(), lat, lon) ?: return
        val rx = la.dopplerDownlinkMHz(sat.downlinkMHz)
        val tx = if (sat.isReceiveOnly) null else la.dopplerUplinkMHz(sat.uplinkMHz)
        lastTuneRxHz = (rx * 1_000_000.0).roundToLong()
        lastTuneTxHz = ((tx ?: 0.0) * 1_000_000.0).roundToLong()
        lastTuneAtMs = System.currentTimeMillis()
        val openSquelch = _capture.value?.phase == CapturePhase.ACTIVE
        if (openSquelch) needsRestore = true
        val txPart = tx?.let { String.format(Locale.US, " / TX %.5f", it) } ?: ""
        _notice.value = "${timeFmt.format(Date())}  RX ${String.format(Locale.US, "%.5f", rx)}$txPart MHz"
        onLiveTune(
            rx,
            tx,
            if (sat.isReceiveOnly) 0.0 else (sat.toneHz ?: 0.0),
            noAck,
            if (openSquelch) 0 else null
        )
    }

    /**
     * Arm automatic satellite pass watch & recording (identical to iOS SatelliteTracker.arm).
     * Enables BLE audio + recording (+ SSTV if SSTV sat), sends 0x07D4 pass page, and waits for AOS - 30s.
     */
    fun arm(pass: SatellitePass, sat: AmateurSatellite = pass.satellite) {
        if (pass.losMs <= System.currentTimeMillis()) return
        if (_capture.value == null) {
            beforePrefs = getAudioPrefs()
        }
        _capture.value = Capture(sat, pass.aosMs, pass.losMs, pass.maxElevationDeg, CapturePhase.ARMED)
        armedPass = pass
        sendPage(pass, sat)
        applyAudioPrefs(true, true, if (sat.isSstv) true else beforePrefs.third)
        tick()
    }

    fun disarm() {
        val c = _capture.value ?: return
        _capture.value = null
        setAudioSatellite(null, 0L)
        applyAudioPrefs(beforePrefs.first, beforePrefs.second, beforePrefs.third)
        armedPass = null
        trackEndMs = 0L
        if (c.phase == CapturePhase.ACTIVE) _tracking.value = false
        release()
    }

    fun tick() {
        val now = System.currentTimeMillis()
        val c = _capture.value
        if (c != null) {
            if (now >= c.endMs) {
                disarm()
            } else if (c.phase == CapturePhase.ARMED && now >= c.startMs && isConnected()) {
                _capture.value = c.copy(phase = CapturePhase.ACTIVE)
                target = c.sat
                setAudioSatellite(c.sat.shortName, (c.sat.downlinkMHz * 100_000.0).roundToLong())
                _tracking.value = true
                trackedPass = armedPass
                lastTuneRxHz = 0L
                lastTuneTxHz = 0L
                lastTuneAtMs = 0L
            }
        }
        if (needsRelease && !_tracking.value && isConnected()) release(clear = false)
        if (trackEndMs != 0L && now >= trackEndMs) leave(cancel = false)
        if (now - passesAtMs > 1_800_000L) {
            passesAtMs = now
            onRecomputePasses()
        }

        // after a break the radio may have been restarted, or have closed the squelch: tune at once
        if (!isConnected()) {
            lastTuneRxHz = 0L
            lastTuneAtMs = 0L
        }
        if (!_tracking.value || !isConnected() || isBusy() || now - lastTuneAtMs < 2000L) return
        val sat = target ?: return
        val (lat, lon) = getObserver()
        val la = SatelliteEngine.lookAngle(sat, now, lat, lon) ?: return
        if (la.elevationDeg <= -3.0) return
        if (radioTunes(sat, now)) {
            _notice.value = RADIO_TUNES
            return
        }

        val rxHz = (la.dopplerDownlinkMHz(sat.downlinkMHz) * 1_000_000.0).roundToLong()
        val txHz = if (sat.isReceiveOnly) 0L else (la.dopplerUplinkMHz(sat.uplinkMHz) * 1_000_000.0).roundToLong()
        val stepHz = if (sat.isReceiveOnly) 500L else 250L
        // Sat tunes by itself when it opens, without the tone: a transponder with one is set again every 20 s
        val tone = sat.toneHz != null && !sat.isReceiveOnly && now - lastTuneAtMs >= 20_000L
        if (tone || lastTuneRxHz == 0L || abs(rxHz - lastTuneRxHz) >= stepHz || abs(txHz - lastTuneTxHz) >= stepHz) {
            tune(noAck = lastTuneRxHz != 0L)
        }
    }

    private companion object {
        const val PATIENCE_MS = 8_000L          // Sat opens, and its audio starts
        const val RADIO_TUNES = "The radio tunes by itself from the pass table"
    }

    fun close() {
        tickerJob?.cancel()
        tickerJob = null
    }
}
