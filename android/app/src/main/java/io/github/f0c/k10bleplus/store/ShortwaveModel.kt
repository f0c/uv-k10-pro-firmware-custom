package io.github.f0c.k10bleplus.store

import android.content.Context
import androidx.lifecycle.viewModelScope
import io.github.f0c.k10bleplus.R
import io.github.f0c.k10bleplus.protocol.Eibi
import io.github.f0c.k10bleplus.protocol.SiMode
import io.github.f0c.k10bleplus.protocol.SiProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** The Si4732 worked from the phone: the radio's app SW Radio does what 0x07D6 asks. */
class ShortwaveModel(private val vm: RadioViewModel, private val context: Context) {
    data class Sample(val ms: Long, val rssi: Int, val snr: Int)
    data class State(
        val mode: SiMode = SiMode.AM, val hz: Long = 7_200_000L, val bfo: Int = 0, val bw: Int = 1, val step: Int = 5000,
        val volume: Int = 63, val muted: Boolean = false, val attenuation: Int = 0,      // 0: AGC, else dB + 1
        val active: Boolean = false, val present: Boolean = true, val busy: Boolean = false,
        val rssi: Int = 0, val snr: Int = 0, val error: UiText? = null,
        val history: List<Sample> = emptyList(),
        val scanning: Boolean = false, val band: SiProtocol.Band = SiProtocol.BANDS[4], val scanned: SiProtocol.Band? = null, val points: List<SiProtocol.Point> = emptyList(),
        val offsets: List<Int>? = null
    )
    private val prefs = context.getSharedPreferences("k10_shortwave", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(recall(SiMode.of(prefs.getInt("mode", 1)), State()))
    val state: StateFlow<State> = _state.asStateFlow()
    private val s get() = _state.value

    private val _table = MutableStateFlow<Eibi.Table?>(null)
    val table: StateFlow<Eibi.Table?> = _table.asStateFlow()
    private val _tableInfo = MutableStateFlow("")
    val tableInfo: StateFlow<String> = _tableInfo.asStateFlow()
    private val _tableBusy = MutableStateFlow(false)
    val tableBusy: StateFlow<Boolean> = _tableBusy.asStateFlow()
    private val _tableStale = MutableStateFlow(true)
    val tableStale: StateFlow<Boolean> = _tableStale.asStateFlow()

    private var shown = false
    private var poll: Job? = null
    private var tuning: Job? = null
    private var scan: Job? = null
    private var stopDue = false
    private val one = Mutex()

    private fun recall(m: SiMode, x: State): State {
        val k = m.name
        val bws = m.bandwidths.map { it.first }
        return x.copy(
            mode = m, hz = prefs.getLong("hz_$k", m.defaultHz).coerceIn(m.minHz, m.maxHz), bfo = if (m.isSsb) prefs.getInt("bfo_$k", 0) else 0,
            bw = prefs.getInt("bw_$k", if (m.isSsb) 2 else 1).let { b -> if (b in bws) b else bws.firstOrNull() ?: 0 },
            step = prefs.getInt("step_$k", m.defaultStep).let { t -> if (t in m.steps) t else m.defaultStep }, history = emptyList()
        )
    }
    private fun keep() = prefs.edit().putInt("mode", s.mode.ordinal).putLong("hz_${s.mode.name}", s.hz).putInt("bfo_${s.mode.name}", s.bfo)
        .putInt("bw_${s.mode.name}", s.bw).putInt("step_${s.mode.name}", s.step).apply()

    fun linkDown() { _state.update { it.copy(active = false, offsets = null, scanning = false) } }

    /** The page is opened: the receiver starts, what is audible goes to the phone if receive audio is on. */
    fun open() {
        if (shown) return
        shown = true; stopDue = false
        vm.stopAutoPolling()
        openTable()
        poll = vm.viewModelScope.launch {
            var up = false
            while (isActive) {
                val now = vm.ble.state.value.isConnected
                if (now && !up) {
                    for (i in 0 until 20) { if (vm.ble.firmwareVersion.value.isNotEmpty()) break; delay(200) }     // which firmware it is comes with the handshake
                    if (vm.ble.radioIs2.value) one.withLock { readOffsets() }
                    tuneNow()
                }
                up = now
                delay(2000)
                if (!now || !s.active || s.busy || s.scanning) continue
                if (vm.ble.hasRecentAudioTraffic) {             // a command meanwhile costs audio, and can deafen the stock module
                    val (r, n) = vm.ble.frameSignal
                    if (r in 1..89) note(r, n)
                } else try {
                    val st = one.withLock { vm.ble.siQuery() }
                    _state.update { it.copy(active = st.active, present = st.present) }
                    if (st.active) note(st.rssi, st.snr)
                } catch (e: CancellationException) { throw e } catch (_: Exception) { }
            }
        }
    }
    fun close() {
        if (!shown) return
        shown = false; stopDue = true
        poll?.cancel(); tuning?.cancel(); scan?.cancel()
        _state.update { it.copy(active = false, scanning = false, busy = false, history = emptyList()) }
        vm.viewModelScope.launch {
            repeat(4) {
                if (!stopDue || !vm.ble.state.value.isConnected) return@launch
                try { one.withLock { vm.ble.siStop() }; stopDue = false } catch (e: CancellationException) { throw e } catch (_: Exception) { delay(300) }
            }
        }
    }
    private fun note(r: Int, n: Int) = _state.update {
        val t = System.currentTimeMillis()
        it.copy(rssi = r, snr = n, history = (it.history + Sample(t, r, n)).filter { x -> t - x.ms < 300_000 })
    }

    fun set(mode: SiMode = s.mode, hz: Long = s.hz, bfo: Int = if (hz == s.hz && mode == s.mode) s.bfo else 0) {
        if (mode != s.mode) { keep(); _state.update { recall(mode, it) } }
        val f = if (mode != s.mode || hz != s.hz) hz else s.hz
        val moved = f != s.hz
        _state.update { it.copy(hz = f.coerceIn(it.mode.minHz, it.mode.maxHz), bfo = if (it.mode.isSsb) bfo.coerceIn(-1000, 1000) else 0, history = if (moved) emptyList() else it.history) }
        later()
    }
    fun mode(m: SiMode) { if (m != s.mode) { keep(); _state.update { recall(m, it) }; later() } }
    fun step(d: Int) = set(hz = s.hz + d * s.step.toLong())
    fun stepSize(v: Int) { _state.update { it.copy(step = v) }; keep() }
    fun bandwidth(v: Int) { _state.update { it.copy(bw = v) }; later() }
    fun volume(v: Int) { _state.update { it.copy(volume = v.coerceIn(0, 63)) }; later() }
    fun muted(v: Boolean) { _state.update { it.copy(muted = v) }; later() }
    fun attenuation(v: Int) { _state.update { it.copy(attenuation = v) }; later() }
    fun band(b: SiProtocol.Band) = _state.update { it.copy(band = b) }

    private fun later() {
        keep()
        tuning?.cancel()
        tuning = vm.viewModelScope.launch { delay(if (vm.ble.hasRecentAudioTraffic) 350 else 120); tuneNow() }
    }
    private suspend fun tuneNow() {
        if (!shown || !vm.ble.state.value.isConnected) return
        _state.update { it.copy(busy = true, error = null) }
        try {
            val x = s
            val st = one.withLock { vm.ble.siTune(x.mode, x.hz, x.bfo, if (x.mode == SiMode.FM) 0xFF else x.bw, x.attenuation, x.volume, if (x.muted) 1 else 0) }
            _state.update {
                it.copy(active = st.active, present = st.present, rssi = st.rssi, snr = st.snr, error = when (st.status) {
                    0 -> null
                    1 -> uiError(R.string.sw_no_chip); 2 -> uiError(R.string.sw_range); 3 -> uiError(R.string.sw_tx)
                    else -> uiError(R.string.sw_no_app)
                })
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            _state.update { it.copy(error = uiError(R.string.st_failed, e.message ?: "")) }
        } finally { _state.update { it.copy(busy = false) } }
    }

    // ---- band scan

    fun scan() {
        scan?.let { if (it.isActive) { it.cancel(); return } }
        val b = s.band
        scan = vm.viewModelScope.launch {
            if (!vm.beginTransfer()) return@launch
            _state.update { it.copy(scanning = true, scanned = b, points = emptyList(), error = null) }
            try {
                if (s.mode != b.mode) { keep(); _state.update { recall(b.mode, it) }; tuneNow() }
                if (!s.active) return@launch
                var i = 0
                while (i < b.count) {
                    val n = minOf(SiProtocol.SCAN_MOST, b.count - i)
                    val p = one.withLock { vm.ble.siScan(b.mode, (b.from + i * b.step) * 1000L, b.step, n) }
                    if (p == null) { _state.update { it.copy(error = uiError(R.string.sw_scan_old)) }; return@launch }
                    _state.update { it.copy(points = it.points + p) }
                    if (p.size < n) return@launch               // a key was pressed on the radio
                    i += n
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _state.update { it.copy(error = uiError(R.string.st_failed, e.message ?: "")) }
            } finally {
                _state.update { it.copy(scanning = false) }
                vm.endTransfer()
            }
        }
    }

    // ---- SSB offsets: the radio keeps them, not while its app runs

    /** After its app has been left; a lost answer does not count. */
    private suspend fun stopApp() {
        for (i in 0 until 4) {
            try { vm.ble.siStop(); break } catch (e: CancellationException) { throw e } catch (e: Exception) { if (i == 3 || !vm.ble.isUp) throw e; delay(300) }
        }
        for (i in 0 until 10) {
            delay(300)
            try { vm.ble.readRssi() } catch (e: CancellationException) { throw e } catch (e: Exception) { if (!vm.ble.isUp) throw e }
            if (!vm.ble.radioInApp) break
        }
    }
    private suspend fun readOffsets() {
        try {
            if (vm.ble.radioInApp) {                    // SW Radio runs already; another app is left alone
                if (!vm.ble.siQuery().active) return
                stopApp()
            }
            val o = vm.storage.siCalibration(); _state.update { it.copy(offsets = o) }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }
    /** [add] to the offset of this band; null: none any more. */
    fun saveOffset(add: Int?) {
        if (s.busy || s.scanning) return
        vm.viewModelScope.launch {
            if (!vm.beginTransfer()) return@launch
            _state.update { it.copy(busy = true, error = null) }
            var failed: UiText? = null
            tuning?.cancel()                        // one still waiting would start the app again
            val b = SiProtocol.calBand(s.hz)
            try {
                one.withLock {
                    stopApp()
                    val o = s.offsets ?: vm.storage.siCalibration() ?: throw StorageException(StorageException.Kind.APP, 2)
                    val hz = if (add == null) 0 else o[b] + add
                    val w = vm.storage.siCalibration(o.mapIndexed { i, v -> if (i == b) hz.coerceIn(-2000, 2000) else v })
                    _state.update { it.copy(offsets = w, bfo = 0) }
                    keep()                          // else the BFO now in the offset would come back on top of it
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { failed = uiError(R.string.st_failed, e.message ?: "") } finally { _state.update { it.copy(busy = false) }; vm.endTransfer() }
            tuneNow()
            if (failed != null) _state.update { it.copy(error = failed) }
        }
    }

    // ---- schedule

    private fun file(season: String) = File(context.filesDir, "eibi-$season.csv")
    private fun seasons(): List<String> { val t = System.currentTimeMillis(); return listOf(Eibi.season(t), Eibi.season(t - 200L * 86_400_000)).distinct() }
    private fun openTable() {
        if (_table.value != null) return
        vm.viewModelScope.launch {
            for (x in seasons()) {
                val f = file(x)
                if (!f.exists()) continue
                val r = withContext(Dispatchers.IO) { Eibi.parse(f.readText()) }
                if (r.isEmpty()) continue
                _table.value = Eibi.Table(r); _tableInfo.value = "EiBi ${x.uppercase()}"
                _tableStale.value = x != seasons().first() || System.currentTimeMillis() - f.lastModified() > 30L * 86_400_000
                break
            }
        }
    }
    fun downloadTable() {
        if (_tableBusy.value) return
        _tableBusy.value = true
        vm.viewModelScope.launch {
            try {
                for (x in seasons()) {                          // the first days of a season its file may not be there yet
                    val text = withContext(Dispatchers.IO) {
                        try {
                            val c = URL(Eibi.url(x)).openConnection() as HttpURLConnection
                            c.connectTimeout = 15_000; c.readTimeout = 30_000
                            try { if (c.responseCode == 200) c.inputStream.use { String(it.readBytes(), Charsets.ISO_8859_1) } else null } finally { c.disconnect() }
                        } catch (_: java.io.IOException) { null }
                    } ?: continue
                    val r = withContext(Dispatchers.Default) { Eibi.parse(text) }
                    if (r.size < 1000) continue
                    withContext(Dispatchers.IO) { file(x).writeText(text) }
                    _table.value = Eibi.Table(r); _tableInfo.value = "EiBi ${x.uppercase()}"; _tableStale.value = false
                    return@launch
                }
                _state.update { it.copy(error = uiError(R.string.sw_table_failed)) }
            } finally { _tableBusy.value = false }
        }
    }
}
