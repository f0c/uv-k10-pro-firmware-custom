package io.github.f0c.k10bleplus.store

import android.content.Context
import android.net.Uri
import androidx.lifecycle.viewModelScope
import io.github.f0c.k10bleplus.R
import io.github.f0c.k10bleplus.protocol.K10CwMessages
import io.github.f0c.k10bleplus.protocol.K10PassEntry
import io.github.f0c.k10bleplus.protocol.K10Picture
import io.github.f0c.k10bleplus.protocol.K10Pool
import io.github.f0c.k10bleplus.protocol.K10RadioOptions
import io.github.f0c.k10bleplus.protocol.K10Release
import io.github.f0c.k10bleplus.protocol.K10RfLog
import io.github.f0c.k10bleplus.protocol.K10Slot
import io.github.f0c.k10bleplus.protocol.K10Station
import io.github.f0c.k10bleplus.protocol.TrackPoint
import io.github.f0c.k10bleplus.protocol.Trip
import io.github.f0c.k10bleplus.protocol.Waypoint
import io.github.f0c.k10bleplus.sat.AmateurSatellite
import io.github.f0c.k10bleplus.sat.SatellitePass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs

/** The radio's storage (firmware 2.0): its apps, its options, the track and the waypoints. One job at a time. */
class StorageModel(private val vm: RadioViewModel, private val context: Context) {
    private val radio by lazy { RadioStorage(vm.ble) }

    private val _items = MutableStateFlow<List<K10Pool.Item>?>(null)
    /** null: not read yet. */
    val items: StateFlow<List<K10Pool.Item>?> = _items.asStateFlow()
    private val _release = MutableStateFlow<K10Release?>(null)
    val release: StateFlow<K10Release?> = _release.asStateFlow()
    private val _releaseFailed = MutableStateFlow(false)
    val releaseFailed: StateFlow<Boolean> = _releaseFailed.asStateFlow()
    private val _job = MutableStateFlow<UiText?>(null)
    val job: StateFlow<UiText?> = _job.asStateFlow()
    private val _progress = MutableStateFlow(0f)
    val progress: StateFlow<Float> = _progress.asStateFlow()
    private val _message = MutableStateFlow<UiText?>(null)
    val message: StateFlow<UiText?> = _message.asStateFlow()
    private val _options = MutableStateFlow<K10RadioOptions?>(null)
    val options: StateFlow<K10RadioOptions?> = _options.asStateFlow()
    private val _trips = MutableStateFlow<List<Trip>>(emptyList())
    val trips: StateFlow<List<Trip>> = _trips.asStateFlow()
    private val _waypoints = MutableStateFlow<List<Waypoint>?>(null)
    val waypoints: StateFlow<List<Waypoint>?> = _waypoints.asStateFlow()

    /** What the radio had when it was read last; [aprs] or [cw] null: that app is not there. */
    class Station(val call: String, val aprs: K10Station?, val cw: K10CwMessages?)
    private val _station = MutableStateFlow<Station?>(null)
    val station: StateFlow<Station?> = _station.asStateFlow()
    private val _log = MutableStateFlow<List<K10RfLog>?>(null)
    /** The newest first; null: not read yet. */
    val log: StateFlow<List<K10RfLog>?> = _log.asStateFlow()
    private val _logOlder = MutableStateFlow<List<Int>>(emptyList())
    /** Sectors not read yet, the next one first. */
    val logOlder: StateFlow<List<Int>> = _logOlder.asStateFlow()

    private val _pictures = MutableStateFlow<Map<Int, K10Picture>?>(null)
    /** By slot; an empty place is not in it. null: not read yet. */
    val pictures: StateFlow<Map<Int, K10Picture>?> = _pictures.asStateFlow()
    private val _slots = MutableStateFlow<List<K10Slot>>(emptyList())
    val slots: StateFlow<List<K10Slot>> = _slots.asStateFlow()
    private val _running = MutableStateFlow<Int?>(null)
    val running: StateFlow<Int?> = _running.asStateFlow()
    private val _passes = MutableStateFlow<List<K10PassEntry>?>(null)
    val passes: StateFlow<List<K10PassEntry>?> = _passes.asStateFlow()

    private var task: Job? = null
    private var points: List<TrackPoint> = emptyList()
    private val trackFile = File(context.filesDir, "k10-track.bin")

    fun linkDown() { _items.value = null; _options.value = null; _waypoints.value = null; _station.value = null; _log.value = null; _logOlder.value = emptyList(); _pictures.value = null; _slots.value = emptyList(); _running.value = null; _passes.value = null }
    fun cancel() { task?.cancel() }
    private fun step(from: Float, span: Float): (Float) -> Unit = { _progress.value = from + span * it }

    private fun start(title: UiText, work: suspend () -> UiText?) {
        if (_job.value != null || vm.isBusy.value) return
        _job.value = title; _progress.value = 0f; _message.value = null
        task = vm.viewModelScope.launch {
            var held = false
            try {
                if (!vm.ble.radioIs2.value) throw StorageException(StorageException.Kind.NOT2)
                if (!vm.beginTransfer()) { _message.value = uiError(R.string.st_later); return@launch }
                held = true
                try { vm.ble.readRssi() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                if (vm.ble.radioInApp) throw StorageException(StorageException.Kind.IN_APP)
                _message.value = work()
            } catch (e: CancellationException) {
                _message.value = ui(R.string.st_cancelled)
                throw e
            } catch (e: Exception) {
                _message.value = explain(e)
                vm.appendLog("Storage: ${title.get(context)}: $e")
            } finally {
                if (held) vm.endTransfer()
                _job.value = null; task = null
            }
        }
    }
    private fun explain(e: Exception): UiText = when (e) {
        is StorageException -> when (e.kind) {
            StorageException.Kind.NOT2 -> uiError(R.string.st_not2)
            StorageException.Kind.IN_APP -> uiError(R.string.st_in_app)
            StorageException.Kind.READ_BACK -> uiError(R.string.st_read_back)
            StorageException.Kind.GONE -> uiError(R.string.st_gone)
            StorageException.Kind.NO_RELEASE -> uiError(R.string.st_no_release)
            StorageException.Kind.NOT_MAIN -> uiError(R.string.slot_not_main)
            StorageException.Kind.WRONG_MAIN -> uiError(R.string.slot_wrong_main)
            StorageException.Kind.SLOT -> when (e.code) {
                1 -> uiError(R.string.slot_e_empty); 5 -> uiError(R.string.st_read_back); 11 -> uiError(R.string.slot_e_firmware)
                12 -> uiError(R.string.slot_e_busy); 13 -> uiError(R.string.slot_e_battery); else -> uiError(R.string.st_app_error, e.code)
            }
            StorageException.Kind.APP -> uiError(R.string.st_app_error, e.code)
        }
        is K10Slot.NotFirmware -> uiError(R.string.slot_e_firmware)
        is K10Pool.Full -> uiError(R.string.st_full, e.needKb, e.freeKb)
        is K10Pool.FileException -> uiError(when (e.problem) {
            K10Pool.Problem.OLD -> R.string.st_file_old
            K10Pool.Problem.ZIP -> R.string.st_file_zip
            else -> R.string.st_file_bad
        })
        else -> uiError(R.string.st_failed, e.message ?: "")
    }

    // ---- apps

    val apps: List<K10Pool.Item> get() = (_items.value ?: emptyList()).filter { !it.header.isPicture }.sortedBy { it.header.name.lowercase() }
    fun update(i: K10Pool.Item): K10Release.App? =
        _release.value?.apps?.firstOrNull { it.name == i.header.name && K10Release.newer(it.version, i.header.version) }

    fun refreshApps() = start(ui(R.string.st_reading_apps)) { _items.value = radio.items(step(0f, 1f)); null }

    fun remove(i: K10Pool.Item) = start(ui(R.string.st_removing, i.header.name)) {
        radio.remove(i)
        _items.value = _items.value?.filter { it.slot != i.slot }
        _pictures.value = _pictures.value?.minus(i.slot)
        ui(R.string.st_removed, i.header.name)
    }

    fun install(list: List<K10Release.App>) = start(ui(R.string.st_installing)) { installAll(list.map { a -> a.name to { K10Pool.App(fetch(a)) } }) }
    fun installFiles(list: List<Uri>) = start(ui(R.string.st_installing)) {
        installAll(list.map { u -> (u.lastPathSegment ?: "app") to {
            withContext(Dispatchers.IO) { K10Pool.App(context.contentResolver.openInputStream(u)!!.use { it.readBytes() }) }
        } })
    }
    private suspend fun installAll(list: List<Pair<String, suspend () -> K10Pool.App>>): UiText {
        _items.value = radio.items(step(0f, 0.1f))
        val bad = mutableListOf<String>()
        for ((k, x) in list.withIndex()) {
            _job.value = ui(R.string.st_installing_one, x.first, k + 1, list.size)
            val at = 0.1f + 0.9f * k / list.size
            try {
                _items.value = radio.install(x.second(), _items.value!!, step(at, 0.9f / list.size))
            } catch (e: CancellationException) {
                _items.value = null                         // the one it was at may be gone already
                throw e
            } catch (e: Exception) {
                if (list.size == 1 || !vm.ble.isUp) { _items.value = null; throw e }
                bad += x.first
                _items.value = radio.items()
            }
        }
        return if (bad.isEmpty()) ui(R.string.st_installed, list.size) else uiError(R.string.st_installed_not, list.size - bad.size, bad.joinToString())
    }

    private suspend fun get(url: String): ByteArray = withContext(Dispatchers.IO) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 20_000
        try {
            if (c.responseCode != 200) throw StorageException(StorageException.Kind.NO_RELEASE)
            c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }
    private suspend fun fetch(a: K10Release.App) = K10Release.check(get(URL(URL(K10Release.URL), a.file).toString()), a)
    fun loadRelease() {
        if (_release.value != null) return
        _releaseFailed.value = false
        vm.viewModelScope.launch {
            try { _release.value = K10Release.parse(String(get(K10Release.URL))) } catch (e: CancellationException) { throw e } catch (_: Exception) { _releaseFailed.value = true }
        }
    }

    // ---- pictures

    /** The list of the apps page will do, if it was read there. */
    fun loadPictures(again: Boolean) = start(ui(R.string.pic_reading)) {
        if (again || _items.value == null) _items.value = radio.items(step(0f, 0.9f))
        val out = HashMap<Int, K10Picture>()
        for (i in _items.value!!) if (i.header.isPicture) radio.picture(i)?.let { out[i.slot] = it }
        _pictures.value = out
        null
    }
    fun addPlace(receive: Boolean) = start(ui(R.string.pic_adding)) { _items.value = radio.addPlace(receive, _items.value ?: radio.items(step(0f, 0.8f))); null }
    fun savePictures(l: List<K10Pool.Item>) = start(ui(R.string.pic_fetching)) {
        for ((k, i) in l.withIndex()) {
            val (p, d) = radio.readPicture(i, step(k.toFloat() / l.size, 1f / l.size))
            _pictures.value = _pictures.value?.plus(i.slot to p)
            withContext(Dispatchers.IO) { vm.audio.addPicture(p, d) }
        }
        ui(R.string.pic_fetched, l.size)
    }
    fun sendPicture(px: IntArray, title: String, i: K10Pool.Item) = start(ui(R.string.pic_writing, i.header.name)) {
        val d = withContext(Dispatchers.Default) { K10Picture.fromPixels(px) }
        _pictures.value = _pictures.value?.minus(i.slot)            // it is gone as soon as the writing begins
        val p = radio.writePicture(i, d, title.trim(), step(0f, 1f))
        _pictures.value = _pictures.value?.plus(i.slot to p)
        ui(R.string.pic_written, i.header.name)
    }
    fun clearPicture(i: K10Pool.Item) = start(ui(R.string.pic_clearing, i.header.name)) { radio.clearPicture(i); _pictures.value = _pictures.value?.minus(i.slot); null }

    // ---- passes taken along

    fun loadPasses() = start(ui(R.string.take_reading)) { _passes.value = K10PassEntry.decode(vm.ble.readFlash(K10PassEntry.AT, K10PassEntry.MOST * K10PassEntry.SIZE, step(0f, 1f))); null }
    fun sendPasses(l: List<Pair<SatellitePass, AmateurSatellite>>) = start(ui(R.string.take_sending)) {
        val d = K10PassEntry.encode(l.sortedBy { it.first.aosMs }.map { vm.tracker.passPage(it.first, it.second) })
        vm.ble.writeFlash(K10PassEntry.AT, d, onProgress = step(0f, 0.6f))
        if (!vm.ble.readFlash(K10PassEntry.AT, d.size, step(0.6f, 0.4f)).contentEquals(d)) throw StorageException(StorageException.Kind.READ_BACK)
        _passes.value = K10PassEntry.decode(d)
        if (l.isEmpty()) ui(R.string.take_cleared) else ui(R.string.take_sent, l.size)
    }

    // ---- firmware slots

    private suspend fun readSlots() { _running.value = radio.running(); _slots.value = radio.firmwareSlots() }
    fun loadSlots() = start(ui(R.string.slot_reading)) { readSlots(); null }
    fun writeRelease(slot: Int) = writeSlot(slot, "K10") {
        val f = _release.value?.firmware ?: throw StorageException(StorageException.Kind.NO_RELEASE)
        K10Release.check(get(URL(URL(K10Release.URL), f.file).toString()), f)
    }
    fun writeFirmware(u: Uri, slot: Int) = writeSlot(slot, (u.lastPathSegment ?: "").substringAfterLast('/').substringBeforeLast('.')) {
        withContext(Dispatchers.IO) { context.contentResolver.openInputStream(u)!!.use { it.readBytes() } }
    }
    private fun writeSlot(slot: Int, name: String, get: suspend () -> ByteArray) = start(ui(R.string.slot_writing, slot)) {
        val image = K10Slot.Image(get())
        try {
            radio.writeFirmware(image, name, slot, step(0f, 1f))
        } catch (e: Exception) {
            _slots.value = emptyList()                              // what is in it now has to be read again
            throw e
        }
        readSlots()
        ui(R.string.slot_written, slot)
    }
    fun runFirmware(slot: Int) = start(ui(R.string.slot_starting, slot)) { radio.runFirmware(slot); ui(R.string.slot_started) }

    // ---- options of 2.0

    private suspend fun readOptions() = K10RadioOptions.decode(vm.ble.readFlash(K10RadioOptions.AT, 2))
    fun loadOptions() = start(ui(R.string.st_options)) { _options.value = readOptions(); null }
    fun setOptions(o: K10RadioOptions) {
        val was = _options.value ?: return
        start(ui(R.string.st_options)) {
            val now = o.onto(readOptions(), was)
            vm.ble.writeFlash(K10RadioOptions.AT, now.encode())
            vm.ble.reloadConfig()
            _options.value = readOptions()
            null
        }
    }

    // ---- the station: callsign, APRS, CW

    fun loadStation() = start(ui(R.string.sta_reading)) { _station.value = Station(radio.myCall(), radio.station(), radio.cwMessages()); null }
    fun saveStation(s: Station) = start(ui(R.string.sta_writing)) {
        _station.value = Station(
            radio.myCall(s.call.ifEmpty { null }),
            s.aprs?.let { radio.station(it) }, s.cw?.let { radio.cwMessages(it) }
        )
        vm.forgetAprsOwn()
        ui(R.string.sta_written)
    }

    // ---- RX/TX log

    fun refreshLog() = start(ui(R.string.log_reading)) {
        val heads = (0 until K10RfLog.SECTORS).map { vm.ble.readFlash(K10RfLog.AT + it * K10RfLog.SECTOR, 2 * K10RfLog.SIZE, step(0.02f * it, 0.02f)) }
        _logOlder.value = K10RfLog.order(heads); _log.value = emptyList()
        logSector(0.16f, 0.84f)
        null
    }
    fun olderLog(all: Boolean = false) = start(ui(R.string.log_reading)) {
        val n = if (all) _logOlder.value.size else 1
        for (k in 0 until n) logSector(k.toFloat() / n, 1f / n)
        null
    }
    private suspend fun logSector(from: Float, span: Float) {
        val s = _logOlder.value.firstOrNull() ?: return
        val d = vm.ble.readFlash(K10RfLog.AT + s * K10RfLog.SECTOR, K10RfLog.SECTOR, step(from, span))
        _log.value = K10RfLog.merge(_log.value ?: emptyList(), K10RfLog.decodeAll(d))
        _logOlder.value = _logOlder.value.drop(1)
    }

    // ---- track and waypoints

    fun openTrack() {
        if (points.isNotEmpty() || !trackFile.exists()) return
        vm.viewModelScope.launch {
            val p = withContext(Dispatchers.IO) { try { load() } catch (_: Exception) { emptyList() } }
            points = TrackPoint.merge(p, points); _trips.value = Trip.split(points)
        }
    }
    private fun load(): List<TrackPoint> = DataInputStream(trackFile.inputStream().buffered()).use { d ->
        List(d.readInt()) { TrackPoint(d.readLong(), d.readDouble(), d.readDouble(), d.readInt(), d.readInt(), d.readBoolean()) }
    }
    private val writing = Mutex()
    private suspend fun keep() {
        _trips.value = Trip.split(points)
        writing.withLock {
          val now = points                              // the list itself never changes; the last one written is the newest
          withContext(Dispatchers.IO) {
            val t = File(trackFile.path + ".new")
            DataOutputStream(t.outputStream().buffered()).use { d ->
                d.writeInt(now.size)
                for (p in now) { d.writeLong(p.utc); d.writeDouble(p.lat); d.writeDouble(p.lon); d.writeInt(p.alt); d.writeInt(p.kmh); d.writeBoolean(p.first) }
            }
            t.renameTo(trackFile)
          }
        }
    }
    private suspend fun readWaypoints(from: Float, span: Float) =
        Waypoint.decode(vm.ble.readFlash(Waypoint.AT, Waypoint.MOST * Waypoint.SIZE, step(from, span)))

    /** Only the sectors the phone has not got, then the waypoints. */
    fun syncTrack() = start(ui(R.string.st_track)) {
        if (points.isEmpty() && trackFile.exists()) points = withContext(Dispatchers.IO) { try { load() } catch (_: Exception) { emptyList() } }
        _waypoints.value = readWaypoints(0f, 0.1f)
        val heads = (0 until TrackPoint.SECTORS).map { TrackPoint.decode(vm.ble.readFlash(TrackPoint.AT + it * TrackPoint.SECTOR, TrackPoint.SIZE)) }
        val had = points.size
        val list = TrackPoint.order(heads, points.lastOrNull()?.utc)
        for ((k, s) in list.withIndex()) {
            val d = vm.ble.readFlash(TrackPoint.AT + s * TrackPoint.SECTOR, TrackPoint.SECTOR, step(0.15f + 0.85f * k / list.size, 0.85f / list.size))
            points = TrackPoint.merge(points, TrackPoint.decodeAll(d))
        }
        keep()
        ui(R.string.st_track_done, points.size - had, _waypoints.value!!.size)
    }
    fun removeTrip(t: Trip) {
        val gone = t.points.mapTo(HashSet()) { it.utc }
        points = points.filter { it.utc !in gone }
        vm.viewModelScope.launch { keep() }
    }
    /** The sector is written whole. Read again first: the radio may have marked more since. */
    fun writeWaypoints(w: List<Waypoint>) = start(ui(R.string.st_waypoints)) {
        val known = _waypoints.value ?: emptyList()
        fun same(a: Waypoint, b: Waypoint) = a.utc == b.utc && abs(a.lat - b.lat) < 2e-6 && abs(a.lon - b.lon) < 2e-6
        val all = (w + readWaypoints(0f, 0.3f).filter { n -> known.none { same(it, n) } }).take(Waypoint.MOST)
        val d = Waypoint.encode(all)
        vm.ble.writeFlash(Waypoint.AT, d, onProgress = step(0.3f, 0.4f))
        if (!vm.ble.readFlash(Waypoint.AT, d.size, step(0.7f, 0.3f)).contentEquals(d)) throw StorageException(StorageException.Kind.READ_BACK)
        _waypoints.value = Waypoint.decode(d)
        ui(R.string.st_waypoints_done, all.size)
    }

    internal suspend fun siCalibration(write: List<Int>? = null) = radio.siCalibration(write)
}
