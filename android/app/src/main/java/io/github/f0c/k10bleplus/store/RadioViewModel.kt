package io.github.f0c.k10bleplus.store

import android.annotation.SuppressLint
import io.github.f0c.k10bleplus.RadioService
import io.github.f0c.k10bleplus.protocol.K10Backup
import io.github.f0c.k10bleplus.protocol.AprsKept
import java.io.File
import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.TimeoutCancellationException
import io.github.f0c.k10bleplus.protocol.K10Station
import io.github.f0c.k10bleplus.protocol.AprsPacketType
import io.github.f0c.k10bleplus.protocol.AprsTx
import io.github.f0c.k10bleplus.R
import io.github.f0c.k10bleplus.aprs.AprsIsClient
import io.github.f0c.k10bleplus.aprs.AprsIsState
import io.github.f0c.k10bleplus.audio.ActiveSatelliteTag
import io.github.f0c.k10bleplus.audio.AudioStreamState
import io.github.f0c.k10bleplus.audio.K10AudioEngine
import io.github.f0c.k10bleplus.ble.K10BleManager
import io.github.f0c.k10bleplus.protocol.AprsDirection
import io.github.f0c.k10bleplus.protocol.AprsPacket
import io.github.f0c.k10bleplus.protocol.Ax25Aprs
import io.github.f0c.k10bleplus.protocol.GeoExport
import io.github.f0c.k10bleplus.protocol.K10AprsConfig
import io.github.f0c.k10bleplus.protocol.K10Channel
import io.github.f0c.k10bleplus.protocol.K10AprsLog
import io.github.f0c.k10bleplus.protocol.K10MemoryMap
import io.github.f0c.k10bleplus.protocol.K10StockSettings
import io.github.f0c.k10bleplus.protocol.readU16LE
import io.github.f0c.k10bleplus.protocol.readU32LE
import io.github.f0c.k10bleplus.sat.AmateurSatellite
import io.github.f0c.k10bleplus.sat.SatelliteEngine
import io.github.f0c.k10bleplus.sat.SatellitePass
import io.github.f0c.k10bleplus.sat.SatelliteTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

data class VfoLiveState(
    val isVfoMode: Boolean = true,
    val channel: K10Channel? = null
)

/** Neighbouring slots in one piece each, for block writes. */
fun consecutiveRuns(list: List<K10Channel>): List<List<K10Channel>> {
    val runs = mutableListOf<MutableList<K10Channel>>()
    for (ch in list.sortedBy { it.index }) {
        val run = runs.lastOrNull()
        if (run != null && run.last().index + 1 == ch.index) run.add(ch) else runs.add(mutableListOf(ch))
    }
    return runs
}

enum class SettingsSource { DEFAULTS, SAVED, RADIO, FILE }

class RadioViewModel(application: Application) : AndroidViewModel(application) {
    val ble = K10BleManager(application)
    val audio = K10AudioEngine(application)
    val aprsIs = AprsIsClient()

    private val prefs = application.getSharedPreferences("k10_store_prefs", Context.MODE_PRIVATE)
    private var loading: Job? = null                // what is kept on the phone comes in
    private val tlePrefs = application.getSharedPreferences("k10_tle_cache", Context.MODE_PRIVATE)

    // UI state
    private val _showBleSheet = MutableStateFlow(false)
    val showBleSheet: StateFlow<Boolean> = _showBleSheet.asStateFlow()

    private val _statusBanner = MutableStateFlow<UiText?>(null)
    val statusBanner: StateFlow<UiText?> = _statusBanner.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _progress = MutableStateFlow(0f)
    val progress: StateFlow<Float> = _progress.asStateFlow()

    // Radio live telemetry
    private val _vfoA = MutableStateFlow<VfoLiveState?>(null)
    val vfoA: StateFlow<VfoLiveState?> = _vfoA.asStateFlow()

    private val _vfoB = MutableStateFlow<VfoLiveState?>(null)
    val vfoB: StateFlow<VfoLiveState?> = _vfoB.asStateFlow()

    private val _rssiDbmA = MutableStateFlow<Int?>(null)
    val rssiDbmA: StateFlow<Int?> = _rssiDbmA.asStateFlow()

    private val _rssiDbmB = MutableStateFlow<Int?>(null)
    val rssiDbmB: StateFlow<Int?> = _rssiDbmB.asStateFlow()

    private val _noiseLevel = MutableStateFlow(0)
    val noiseLevel: StateFlow<Int> = _noiseLevel.asStateFlow()

    private val _glitchLevel = MutableStateFlow(0)
    val glitchLevel: StateFlow<Int> = _glitchLevel.asStateFlow()

    private val _batteryVoltage = MutableStateFlow(0.0)
    val batteryVoltage: StateFlow<Double> = _batteryVoltage.asStateFlow()
    private var batteryCal = 2500                   // see readBatteryCalibration

    private val _batteryPercent = MutableStateFlow(0)
    val batteryPercent: StateFlow<Int> = _batteryPercent.asStateFlow()

    private val _currentTuneMHz = MutableStateFlow(144.64000)
    val currentTuneMHz: StateFlow<Double> = _currentTuneMHz.asStateFlow()

    // Channels & Settings
    private val _channels = MutableStateFlow<List<K10Channel>>(emptyList())
    val channels: StateFlow<List<K10Channel>> = _channels.asStateFlow()

    private var readSlots = HashSet<Int>()              // as on the radio when last read
    private val editedSlots = HashSet<Int>()            // changed here since

    private val _channelScanLimit = MutableStateFlow(128)
    val channelScanLimit: StateFlow<Int> = _channelScanLimit.asStateFlow()

    private val _stockSettings = MutableStateFlow(K10StockSettings())
    val stockSettings: StateFlow<K10StockSettings> = _stockSettings.asStateFlow()
    /** As the radio had them when they were last read or written. */
    private var syncedSettings: K10StockSettings? = null

    private val _settingsSource = MutableStateFlow(SettingsSource.DEFAULTS)
    val settingsSource: StateFlow<SettingsSource> = _settingsSource.asStateFlow()

    private val _settingsDirty = MutableStateFlow(false)
    val settingsDirty: StateFlow<Boolean> = _settingsDirty.asStateFlow()

    // APRS
    private val _aprsConfig = MutableStateFlow(K10AprsConfig())
    val aprsConfig: StateFlow<K10AprsConfig> = _aprsConfig.asStateFlow()

    private val _packets = MutableStateFlow<List<AprsPacket>>(emptyList())
    val packets: StateFlow<List<AprsPacket>> = _packets.asStateFlow()

    private val _isStations = MutableStateFlow<Map<String, AprsPacket>>(emptyMap())
    val isStations: StateFlow<Map<String, AprsPacket>> = _isStations.asStateFlow()

    private val _tncRxCount = MutableStateFlow(0)
    val tncRxCount: StateFlow<Int> = _tncRxCount.asStateFlow()

    private val _tncTxCount = MutableStateFlow(0)
    val tncTxCount: StateFlow<Int> = _tncTxCount.asStateFlow()

    private val _igateEnabled = MutableStateFlow(prefs.getBoolean("igate_enabled", false))
    val igateEnabled: StateFlow<Boolean> = _igateEnabled.asStateFlow()

    private val _igateCallsign = MutableStateFlow(prefs.getString("igate_call", "") ?: "")
    val igateCallsign: StateFlow<String> = _igateCallsign.asStateFlow()

    private val _igateServer = MutableStateFlow(prefs.getString("igate_server", "auto") ?: "auto")
    val igateServer: StateFlow<String> = _igateServer.asStateFlow()

    private val _aprsIsRadiusKm = MutableStateFlow(prefs.getInt("aprs_radius_km", 150))
    val aprsIsRadiusKm: StateFlow<Int> = _aprsIsRadiusKm.asStateFlow()

    private val _mapMaxAgeMinutes = MutableStateFlow(prefs.getInt("map_max_age_min", 180))
    val mapMaxAgeMinutes: StateFlow<Int> = _mapMaxAgeMinutes.asStateFlow()

    // Satellites
    private val _satellites = MutableStateFlow(SatelliteEngine.defaultCatalog + SatelliteEngine.customFromJson(prefs.getString("sat_custom", null)))
    val satellites: StateFlow<List<AmateurSatellite>> = _satellites.asStateFlow()

    private val _upcomingPasses = MutableStateFlow<List<SatellitePass>>(emptyList())
    val upcomingPasses: StateFlow<List<SatellitePass>> = _upcomingPasses.asStateFlow()

    private val _tleUpdating = MutableStateFlow(false)
    val tleUpdating: StateFlow<Boolean> = _tleUpdating.asStateFlow()

    private val _satForecastHours = MutableStateFlow(prefs.getInt("sat_hours", 24))
    val satForecastHours: StateFlow<Int> = _satForecastHours.asStateFlow()

    private val _satMinElevationDeg = MutableStateFlow(prefs.getFloat("sat_min_el", 10f).toDouble())
    val satMinElevationDeg: StateFlow<Double> = _satMinElevationDeg.asStateFlow()

    /** NORAD numbers of the satellites the user does not want to see. */
    private val _satHidden = MutableStateFlow((prefs.getStringSet("sat_hidden", null) ?: emptySet()).mapNotNull { it.toIntOrNull() }.toSet())
    val satHidden: StateFlow<Set<Int>> = _satHidden.asStateFlow()

    // Calibration & Logs
    private val _calibrationBackup = MutableStateFlow<ByteArray?>(null)
    val calibrationBackup: StateFlow<ByteArray?> = _calibrationBackup.asStateFlow()

    private val _calibrationSha256 = MutableStateFlow("")
    val calibrationSha256: StateFlow<String> = _calibrationSha256.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    // Phone location. Shanghai only centres the map until there is a fix: hasPhoneFix says whether
    // the position is real, nothing else may leave the phone.
    var hasPhoneFix = false
        private set
    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) = takeLocation(location)
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Called below API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }
    private val _phoneLat = MutableStateFlow(31.2304)
    val phoneLat: StateFlow<Double> = _phoneLat.asStateFlow()

    private val _phoneLon = MutableStateFlow(121.4737)
    val phoneLon: StateFlow<Double> = _phoneLon.asStateFlow()

    private val _phoneAlt = MutableStateFlow(20.0)
    val phoneAlt: StateFlow<Double> = _phoneAlt.asStateFlow()

    val storage = StorageModel(this, application)
    val shortwave = ShortwaveModel(this, application)

    private var pollingJob: Job? = null
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    val tracker = SatelliteTracker(
        context = application,
        isConnected = { ble.state.value.isConnected },
        isBusy = { _isBusy.value },
        getObserver = { _phoneLat.value to _phoneLon.value },
        getAudioPrefs = { Triple(audio.wanted.value, audio.record.value, audio.sstv.value) },
        applyAudioPrefs = { want, rec, sstv ->
            audio.setRecord(rec)
            audio.setSstv(sstv)
            if (want != audio.wanted.value) toggleAudioStream(want)
        },
        setAudioSatellite = { name, freq10Hz ->
            audio.activeSatellite = if (name != null) ActiveSatelliteTag(name, freq10Hz) else null
        },
        onLiveTune = { rx, tx, tone, noAck, sq ->
            // FM wide and no receive tone, whatever the VFO was on: else no audio, or a distorted one
            liveTune(rx, tx, tone, noAck = noAck, squelch = sq, rxToneHz = 0.0, modulation = 0, bandwidth = 0)
        },
        onSendSatPage = { frame ->
            viewModelScope.launch {
                try { ble.sendSatPage(frame) } catch (_: Exception) {}
            }
        },
        onReloadConfig = { ble.reloadConfig() },
        onRecomputePasses = {
            recomputePasses()
            refreshTlesIfOld()
        },
        audioFlows = { ble.hasRecentAudioTraffic },
        satTakesTone = { ble.satTakesTone },
        hasFix = { hasPhoneFix }
    )

    init {
        ble.onLog = { appendLog(it) }
        ble.onAudioStatus = { audio.onStatusPacket(it) }
        ble.onRadioAudioFrame = { cmd, body, ts -> audio.onRadioFrame(cmd, body, ts) }
        ble.onAudioFrame = { data, ts -> audio.onLegacy12BitFrame(data, ts) }
        audio.place = { if (hasPhoneFix) _phoneLat.value to _phoneLon.value else null }
        audio.onStatusCallback = { viewModelScope.launch { tracker.tick() } }
        ble.onAprsFrameReceived = { ax25 ->
            val pkt = Ax25Aprs.decodeAX25(ax25, AprsDirection.RX)
            if (pkt != null) {
                _tncRxCount.value += 1
                addPacket(pkt)
                if (_igateEnabled.value) {
                    aprsIs.gateRfPacket(pkt, effectiveIgateCallsign())
                }
            }
        }
        ble.onConnectedReady = {
            viewModelScope.launch { onRadioConnected() }
        }
        ble.onDisconnected = {
            aprsOwn = null; _aprsTx.value = null
            storage.linkDown()
            shortwave.linkDown()
            audio.resetSession()
            if (audio.wanted.value) audio.setStreamState(AudioStreamState.Waiting)
            else audio.setStreamState(AudioStreamState.Off)
        }

        aprsIs.onPacketReceived = { pkt ->
            if (pkt.latitude != null && pkt.longitude != null) {
                val next = _isStations.value.toMutableMap()
                next[pkt.mapDisplayName] = pkt
                if (next.size > 800) {
                    val oldest = next.entries.minByOrNull { it.value.timestampMs }?.key
                    if (oldest != null) next.remove(oldest)
                }
                _isStations.value = next
            }
            addPacket(pkt)
        }

        loading = viewModelScope.launch { loadKept() }
        refreshPhoneLocation()
        loadCachedTles()
        RadioService.onStop = {
            val armed = tracker.capture.value != null
            tracker.disarm()
            viewModelScope.launch { if (armed) delay(1500L); ble.disconnect(); background() }       // the radio is told first
        }
        RadioService.onWake = { background(); tracker.tick() }
        viewModelScope.launch {
            while (true) { delay(2000L); background() }
        }
        viewModelScope.launch {
            tracker.refreshAmsatStatus()
            recomputePasses()
        }
    }

    private var upAt = 0L
    /** What the app has to go on with when it is not on the screen. */
    private fun background() {
        val app = getApplication<Application>()
        val up = ble.state.value.isConnected
        val c = tracker.capture.value
        val now = System.currentTimeMillis()
        if (up) upAt = now
        // a link that broke may come back by itself: ten minutes, then the radio is taken for switched off
        val back = !up && now - upAt < 10 * 60_000L && !ble.leftByUser && ble.autoReconnect.value && audio.wanted.value
        if (!up && c == null && !back) { RadioService.update(app, null); return }
        // in the app's language: before Android 13 the application itself does not have it
        val l = androidx.appcompat.app.AppCompatDelegate.getApplicationLocales()
        val t = if (l.isEmpty) app else app.createConfigurationContext(android.content.res.Configuration(app.resources.configuration).apply { setLocale(l[0]) })
        val near = c != null && now > c.startMs - 20 * 60_000L
        val text = when {
            c == null -> if (audio.wanted.value) t.getString(R.string.audio_receive_title) else ""
            c.phase == SatelliteTracker.CapturePhase.ACTIVE -> t.getString(R.string.sat_watch_recording, c.sat.shortName)
            else -> c.sat.shortName + " · AOS " + SimpleDateFormat("HH:mm", Locale.US).format(Date(c.aosMs))
        }
        RadioService.update(app, RadioService.Need(
            t.getString(if (up) R.string.bg_connected else R.string.bg_waiting), text,
            wake = near || back || (up && audio.wanted.value),
            wakeAt = if (c != null && !near) c.startMs - 15 * 60_000L else 0L,
            stop = t.getString(R.string.bg_stop), channel = t.getString(R.string.tab_radio)
        ))
    }

    fun setShowBleSheet(show: Boolean) { _showBleSheet.value = show }
    fun setChannelScanLimit(limit: Int) { _channelScanLimit.value = limit }
    fun clearLogs() { _logs.value = emptyList() }
    private fun fail(e: Exception) = uiError(R.string.st_failed, e.message ?: "")
    fun clearBanner() { _statusBanner.value = null }

    fun appendLog(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg"
        _logs.value = (_logs.value + line).takeLast(300)
    }

    fun effectiveIgateCallsign(): String =
        _igateCallsign.value.trim().uppercase(Locale.US).ifEmpty { _aprsConfig.value.fullCallsign }

    fun setIgateEnabled(enabled: Boolean) {
        _igateEnabled.value = enabled
        prefs.edit().putBoolean("igate_enabled", enabled).apply()
    }

    fun setIgateCallsign(call: String) {
        _igateCallsign.value = call.uppercase(Locale.US)
        prefs.edit().putString("igate_call", _igateCallsign.value).apply()
    }

    fun setIgateServer(server: String) {
        _igateServer.value = server
        prefs.edit().putString("igate_server", server).apply()
    }

    fun setAprsIsRadiusKm(km: Int) {
        _aprsIsRadiusKm.value = km
        prefs.edit().putInt("aprs_radius_km", km).apply()
    }

    fun setMapMaxAgeMinutes(mins: Int) {
        _mapMaxAgeMinutes.value = mins
        prefs.edit().putInt("map_max_age_min", mins).apply()
    }

    private fun addPacket(pkt: AprsPacket) {
        _packets.value = (listOf(pkt) + _packets.value).take(300)
        if (pkt.direction != AprsDirection.NET) keepPackets()
    }

    /** What was heard on the air and sent stays on the phone. */
    private val keptPackets get() = File(getApplication<Application>().filesDir, "aprs-packets.txt")
    private var keeping: Job? = null
    private fun keepPackets() {
        keeping?.cancel()
        keeping = viewModelScope.launch {
            delay(1000)
            loading?.join()                             // else what was kept would be written over
            val l = _packets.value.filter { it.direction != AprsDirection.NET }.map { AprsKept.line(it) }
            withContext(Dispatchers.IO) { try { keptPackets.writeText(l.joinToString("\n")) } catch (_: Exception) { } }
        }
    }

    @SuppressLint("MissingPermission")
    fun refreshPhoneLocation() {
        try {
            val lm = getApplication<Application>().getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            var best: Location? = null
            for (p in providers) {
                if (p != LocationManager.PASSIVE_PROVIDER) {
                    // again for the same listener and provider: replaces the earlier request
                    try { lm.requestLocationUpdates(p, 60_000L, 50f, locationListener, Looper.getMainLooper()) } catch (_: Exception) { }
                }
                val loc = try { lm.getLastKnownLocation(p) } catch (_: Exception) { null }
                if (loc != null && (best == null || loc.time > best.time)) best = loc
            }
            // An old position may be from another town: wait for a new one
            if (best != null && System.currentTimeMillis() - best.time < 30 * 60_000L) takeLocation(best)
        } catch (_: Exception) {
        }
    }

    private fun takeLocation(loc: Location) {
        val first = !hasPhoneFix
        _phoneLat.value = loc.latitude
        _phoneLon.value = loc.longitude
        _phoneAlt.value = loc.altitude
        hasPhoneFix = true
        if (!first) return
        recomputePasses()
        if (ble.state.value.isConnected) {      // connected before the first fix: the radio got the time only
            viewModelScope.launch { try { shakeHands() } catch (_: Exception) { } }
        }
    }

    private suspend fun shakeHands(): String =
        if (hasPhoneFix) ble.handshake(_phoneLat.value, _phoneLon.value, _phoneAlt.value) else ble.handshake()

    // MARK: - Radio Lifecycle & Boost

    private suspend fun onRadioConnected() {
        refreshPhoneLocation()
        try {
            shakeHands()
        } catch (e: Exception) {
            appendLog("Handshake warning: ${e.message}")
        }
        // before anything is read: every firmware slot of 2.0 may have settings of its own
        K10MemoryMap.bank = K10MemoryMap.BANK_BASES[0]
        if (ble.radioIs2.value) {
            try {
                K10MemoryMap.BANK_BASES.getOrNull(RadioStorage(ble).bank())?.let { K10MemoryMap.bank = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                appendLog("Settings bank: ${e.message}")
            }
        }

        // Request high-priority BLE connection interval (11.25–15 ms) directly from Android
        // instead of injecting the 0x07E4 RAM patch into the BLE module.
        audio.setBoosting(false)
        if (audio.boost.value) {
            val ok = ble.requestConnectionPriority(high = true)
            audio.setHooked(ok)
        } else {
            audio.setHooked(false)
        }

        // An armed pass the radio has not got: armed without a link, or the radio was restarted since
        tracker.linkUp()

        // Start audio stream immediately after handshake + boost check so the first APRS packet isn't missed during Flash reads
        if (audio.wanted.value) {
            startAudioStreamNow()
        }

        // The settings take a dozen commands: not while a signal comes in. A write from the phone that meets
        // the start of the audio can leave the stock BLE module deaf to the phone.
        waitForQuietLink()
        readBatteryCalibration()
        waitForQuietLink()
        // Initial read of settings & telemetry (this firmware has no APRS config command: APRS is in the apps)
        readRadioSettingsInternal(silent = true)
        refreshTelemetryOnce(includeVfo = true)
        if (ble.radioIs2.value) try { readAprsOwn() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }

    // MARK: - APRS written here, sent by the radio

    /** How the frame given to the radio is getting on; null: none yet. */
    data class AprsTxNote(val text: UiText, val busy: Boolean = false)
    private val _aprsTx = MutableStateFlow<AprsTxNote?>(null)
    val aprsTx: StateFlow<AprsTxNote?> = _aprsTx.asStateFlow()
    private var nextMessage = 1
    /** The radio's callsign and station data. With the app APRS open it does not tell: read when it connects. */
    private var aprsOwn: Pair<String, K10Station?>? = null
    fun forgetAprsOwn() { aprsOwn = null }
    private suspend fun readAprsOwn(): Pair<String, K10Station?> {
        aprsOwn?.let { return it }
        val r = RadioStorage(ble)
        val own = r.myCall() to r.station()
        aprsOwn = own
        if (own.first.isNotEmpty()) _aprsConfig.value = _aprsConfig.value.copy(callsign = own.first, ssid = own.second?.ssid ?: 0)
        return own
    }
    private class NotSent(val text: UiText) : Exception()

    fun sendAprsMessage(to: String, text: String, done: (Boolean) -> Unit) {
        val id = nextMessage; nextMessage = id % 999 + 1
        sendAprs(done) { Ax25Aprs.buildMessageInfo(to.trim(), text.trim(), "$id") }
    }
    fun sendAprsBeacon() = sendAprs { s ->
        val a = if (hasPhoneFix) _phoneLat.value to _phoneLon.value else s?.let { it.lat to it.lon }?.takeIf { it.first != 0.0 || it.second != 0.0 } ?: throw NotSent(uiError(R.string.atx_no_position))
        val sym = s?.let { K10Station.SYMBOLS[it.symbol] } ?: "/["
        Ax25Aprs.buildPositionInfo(a.first, a.second, sym.take(1), sym.drop(1), s?.comment ?: "")
    }
    fun sendAprsObject(name: String, lat: Double, lon: Double, symbol: String, comment: String, alive: Boolean) = sendAprs { AprsTx.objectInfo(name, lat, lon, symbol, comment, alive) }

    fun sendAprsInfo(info: String) = sendAprs { info }

    /** To the radio, then until it says that it was sent, or given up. */
    private fun sendAprs(done: (Boolean) -> Unit = {}, info: (K10Station?) -> String) {
        if (_aprsTx.value?.busy == true) return
        _aprsTx.value = AprsTxNote(ui(R.string.atx_giving), true)
        viewModelScope.launch {
            var ok = false
            try {
                val (call, station) = readAprsOwn()
                if (call.isEmpty()) { aprsOwn = null; throw NotSent(uiError(R.string.atx_no_call)) }
                val ssid = station?.ssid ?: 0
                val f = Ax25Aprs.encodeAX25(if (ssid > 0) "$call-$ssid" else call, path = station?.let { K10Station.PATHS[it.path] } ?: "", info = info(station))
                if (f.size > AprsTx.LONGEST) throw NotSent(uiError(R.string.atx_too_long, f.size, AprsTx.LONGEST))
                when (ble.aprsFrame(f).code) {
                    0 -> Unit
                    2 -> throw NotSent(uiError(R.string.atx_busy))
                    3 -> throw NotSent(uiError(R.string.atx_off))
                    4 -> throw NotSent(uiError(R.string.sta_no_app, K10Station.APP))
                    5 -> { aprsOwn = null; throw NotSent(uiError(R.string.atx_call)) }
                    6 -> throw NotSent(uiError(R.string.atx_no_tx))
                    7 -> throw NotSent(uiError(R.string.st_in_app))
                    8 -> throw NotSent(uiError(R.string.atx_frame))
                    else -> throw NotSent(uiError(R.string.atx_old))
                }
                _aprsTx.value = AprsTxNote(ui(R.string.atx_waiting), true)
                var state = AprsTx.State.WAITING
                for (i in 0 until 40) {
                    delay(1000)
                    if (!ble.isUp) throw NotSent(uiError(R.string.st_connect))
                    // no answer in the second in which it transmits
                    try { state = ble.aprsFrame().state } catch (e: TimeoutCancellationException) { } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                    if (state != AprsTx.State.WAITING) break
                }
                if (state != AprsTx.State.SENT) throw NotSent(uiError(R.string.atx_dropped))
                Ax25Aprs.decodeAX25(f, AprsDirection.TX)?.let { p ->
                    _tncTxCount.value += 1
                    addPacket(p)
                    if (p.type == AprsPacketType.OBJECT && p.latitude != null) _isStations.value = _isStations.value + (p.mapDisplayName to p)
                }
                _aprsTx.value = AprsTxNote(ui(R.string.atx_sent)); ok = true
            } catch (e: NotSent) {
                _aprsTx.value = AprsTxNote(e.text)
            } catch (e: Exception) {
                _aprsTx.value = AprsTxNote(uiError(R.string.st_failed, e.message ?: ""))
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
            } finally { done(ok) }
        }
    }

    private suspend fun waitForQuietLink() {
        // right after connecting the audio has not started yet: 3 s of silence, and not in the middle of a pass
        var quiet = 0
        while (ble.state.value.isConnected && quiet < 6) {
            quiet = if (ble.hasRecentAudioTraffic || tracker.hush) 0 else quiet + 1
            delay(500L)
        }
    }

    /** ADC reading of this radio at 7.60 V, from the factory calibration. */
    private suspend fun readBatteryCalibration() {
        try {
            val cal = ble.readFlash(K10MemoryMap.CALIBRATION_BASE + K10MemoryMap.BATTERY_CAL_OFFSET, 12).readU16LE(6)
            if (cal in 1500..3500) batteryCal = cal
        } catch (_: Exception) {
        }
    }

    private suspend fun startAudioStreamNow() {
        if (!ble.state.value.isConnected) {
            audio.setStreamState(AudioStreamState.Waiting)
            return
        }
        audio.setStreamState(AudioStreamState.Starting)
        try {
            val rep = ble.startAudio(audio.fourBit.value)
            if (rep.hooked) audio.setHooked(true)
            if (rep.status == 0) {
                audio.setStreamState(AudioStreamState.On)
            } else {
                audio.setStreamState(AudioStreamState.Failed("Radio status=${rep.status}"))
            }
        } catch (e: Exception) {
            audio.setStreamState(AudioStreamState.Failed(e.message ?: "Audio error"))
        }
    }

    fun syncTimeAndLocationToRadio() {
        viewModelScope.launch {
            refreshPhoneLocation()
            try {
                val fw = shakeHands()
                _statusBanner.value = ui(if (hasPhoneFix) R.string.bn_synced else R.string.bn_synced_time, fw)
            } catch (e: Exception) {
                _statusBanner.value = fail(e)
            }
        }
    }

    fun rebootRadio() {
        viewModelScope.launch {
            try {
                ble.rebootRadio()
                _statusBanner.value = ui(R.string.bn_reboot)
            } catch (e: Exception) {
                _statusBanner.value = fail(e)
            }
        }
    }

    fun toggleAudioStream(on: Boolean) {
        audio.setWanted(on)
        viewModelScope.launch {
            if (!on) {
                audio.resetSession()
                audio.setStreamState(AudioStreamState.Off)
                if (ble.state.value.isConnected) {
                    try { ble.audio(0) } catch (_: Exception) {}
                }
                return@launch
            }
            if (!ble.state.value.isConnected) {
                audio.setStreamState(AudioStreamState.Waiting)
                return@launch
            }
            audio.setStreamState(AudioStreamState.Starting)
            try {
                val rep = ble.startAudio(audio.fourBit.value)
                if (rep.hooked) audio.setHooked(true)
                if (rep.status == 0) {
                    audio.setStreamState(AudioStreamState.On)
                } else {
                    audio.setStreamState(AudioStreamState.Failed("Radio status=${rep.status}"))
                }
            } catch (e: Exception) {
                audio.setStreamState(AudioStreamState.Failed(e.message ?: "Audio error"))
            }
        }
    }

    /** Changed while it runs: the radio goes on in the new form, no need to stop. */
    fun setAudioFourBit(on: Boolean) {
        if (on == audio.fourBit.value) return
        audio.setFourBit(on)
        if (audio.streamState.value == AudioStreamState.On) viewModelScope.launch { startAudioStreamNow() }
    }

    fun setAudioBoost(enabled: Boolean) {
        audio.setBoost(enabled)
        audio.setBoosting(false)
        if (ble.state.value.isConnected) {
            val ok = ble.requestConnectionPriority(high = enabled)
            audio.setHooked(enabled && ok)
        } else if (!enabled) {
            audio.setHooked(false)
        }
    }

    // MARK: - Telemetry Polling (traffic-aware)

    fun startAutoPolling() {
        pollingJob?.cancel()
        pollingJob = viewModelScope.launch {
            var tick = 0
            while (isActive) {
                if (ble.state.value.isConnected && !_isBusy.value && !ble.hasRecentAudioTraffic) {
                    if (audio.wanted.value) {
                        // waiting for a signal: the level every 3 s, the VFOs every 30 s, the battery every 60 s,
                        // so that a packet seldom starts during a command
                        refreshTelemetryOnce(includeVfo = tick % 10 == 0, battery = tick % 20 == 0, background = true)
                    } else {
                        refreshTelemetryOnce(includeVfo = tick % 4 == 0)
                    }
                    tick++
                }
                delay(3000L)
            }
        }
    }

    fun stopAutoPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    fun refreshTelemetry(includeVfo: Boolean = true) {
        viewModelScope.launch { refreshTelemetryOnce(includeVfo) }
    }

    /** [background]: stop as soon as audio comes. */
    private suspend fun refreshTelemetryOnce(includeVfo: Boolean, battery: Boolean = true, background: Boolean = false) {
        if (!ble.state.value.isConnected) return
        try {
            val r = ble.readRssi()
            _noiseLevel.value = r.noise
            _glitchLevel.value = r.glitch
            if (r.vfoADbm != null) _rssiDbmA.value = r.vfoADbm
            if (r.vfoBDbm != null) _rssiDbmB.value = r.vfoBDbm
            if (r.vfoADbm == null && r.vfoBDbm == null && r.rssi > 0) {
                val dbm = (r.rssi / 2) - 160
                if (_stockSettings.value.mainVfoB) _rssiDbmB.value = dbm else _rssiDbmA.value = dbm
            }
        } catch (_: Exception) {
        }

        if (background && ble.hasRecentAudioTraffic) return
        if (battery) try {
            val raw = ble.readBatteryRaw()
            if (raw > 100) {
                val v = (raw * 7.60 / batteryCal).coerceIn(5.5, 8.6)
                _batteryVoltage.value = v
                _batteryPercent.value = (((v - 6.6) / (8.35 - 6.6)) * 100.0).roundToInt().coerceIn(0, 100)
            }
        } catch (_: Exception) {
        }

        if (background && ble.hasRecentAudioTraffic) return
        if (includeVfo) {
            try {
                val stateBytes = ble.readFlash(K10MemoryMap.VFO_STATE_BASE, K10MemoryMap.VFO_STATE_SIZE)
                val screenA = stateBytes.readU16LE(0)
                val screenB = stateBytes.readU16LE(6)
                val isVfoA = screenA >= K10MemoryMap.MAX_CHANNELS
                val isVfoB = screenB >= K10MemoryMap.MAX_CHANNELS
                val chA = readVfoOrMrChannel(screenA, isB = false)
                val chB = readVfoOrMrChannel(screenB, isB = true)
                _vfoA.value = VfoLiveState(isVfoA, chA)
                _vfoB.value = VfoLiveState(isVfoB, chB)
                val activeCh = if (_stockSettings.value.mainVfoB) chB else chA
                if (activeCh != null && activeCh.rxFreqMHz > 18.0) {
                    _currentTuneMHz.value = activeCh.rxFreqMHz
                }
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun readVfoOrMrChannel(slot: Int, isB: Boolean): K10Channel? {
        return try {
            if (slot < K10MemoryMap.MAX_CHANNELS) {
                val raw = ble.readFlash(K10MemoryMap.CHANNELS_BASE + slot * 16L, 16)
                val nameRaw = ble.readFlash(K10MemoryMap.CHANNEL_NAMES_BASE + slot * 16L, 16)
                val attrRaw = ble.readFlash(K10MemoryMap.CHANNEL_ATTR_BASE + slot * 2L, 2)
                K10Channel.decode(slot, raw, nameRaw, attrRaw.readU16LE(0))
            } else {
                val band = (slot - K10MemoryMap.MAX_CHANNELS).coerceIn(0, 6)
                val vfoIdx = band * 2 + if (isB) 1 else 0
                val raw = ble.readFlash(K10MemoryMap.VFO_RECORDS_BASE + vfoIdx * 16L, 16)
                K10Channel.decode(slot, raw)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun sMeterFromDbm(dbm: Int?): Int {
        if (dbm == null) return 0
        return ((dbm + 127) / 6).coerceIn(0, 9)
    }

    fun liveTune(rxMHz: Double, txMHz: Double? = null, txToneHz: Double? = null, noAck: Boolean = false, squelch: Int? = null,
                 rxToneHz: Double? = null, modulation: Int = 0xFF, bandwidth: Int = 0xFF) {
        viewModelScope.launch {
            try {
                val rxHz = (rxMHz * 1_000_000.0).roundToLong()
                val txHz = if (txMHz != null && txMHz > 18.0) (txMHz * 1_000_000.0).roundToLong() else 0L
                // null = leave the tone as it is, 0 = switch it off
                val txCt = if (txToneHz != null) (txToneHz * 10.0).roundToInt() else 0xFFFF
                val rxCt = if (rxToneHz != null) (rxToneHz * 10.0).roundToInt() else 0xFFFF
                ble.liveTune(rxHz = rxHz, txHz = txHz, txCtcssTenths = txCt, rxCtcssTenths = rxCt, noAck = noAck,
                    modulation = modulation, bandwidth = bandwidth, squelch = squelch)
                _currentTuneMHz.value = rxMHz
                if (!noAck) _statusBanner.value = ui(R.string.bn_tuned, String.format(Locale.US, "%.5f", rxMHz))
            } catch (e: Exception) {
                _statusBanner.value = fail(e)
            }
        }
    }

    // A long run of commands: not while audio comes. The stock BLE module takes no more of them when the two
    // meet, and only a new connection helps. Nor during a pass: that would interrupt it.
    private var audioHeld = false

    internal suspend fun beginTransfer(): Boolean {
        if (tracker.hush) {
            _statusBanner.value = uiError(R.string.st_later)
            return false
        }
        _isBusy.value = true
        if (!audioHeld && audio.wanted.value && ble.state.value.isConnected) {
            audioHeld = true
            try { ble.audio(0) } catch (_: Exception) {}
            audio.setStreamState(AudioStreamState.Waiting)
        }
        return true
    }

    internal fun endTransfer() {
        _isBusy.value = false
        if (!audioHeld) return
        audioHeld = false
        if (audio.wanted.value) viewModelScope.launch { startAudioStreamNow() }
    }

    // MARK: - Channels Read / Write / CSV / BIN

    fun readChannels() {
        if (!ble.state.value.isConnected || _isBusy.value) return
        viewModelScope.launch {
            if (!beginTransfer()) return@launch
            _progress.value = 0f
            _statusBanner.value = ui(R.string.bn_ch_reading)
            try {
                val count = _channelScanLimit.value
                val recData = ble.readFlash(K10MemoryMap.CHANNELS_BASE, count * 16) { _progress.value = it * 0.45f }
                val nameData = ble.readFlash(K10MemoryMap.CHANNEL_NAMES_BASE, count * 16) { _progress.value = 0.45f + it * 0.45f }
                val attrData = ble.readFlash(K10MemoryMap.CHANNEL_ATTR_BASE, count * 2) { _progress.value = 0.90f + it * 0.10f }

                val list = (0 until count).map { i ->
                    val raw = recData.copyOfRange(i * 16, i * 16 + 16)
                    val name = nameData.copyOfRange(i * 16, i * 16 + 16)
                    val attr = attrData.readU16LE(i * 2)
                    K10Channel.decode(i, raw, name, attr)
                }
                _channels.value = list
                readSlots = list.indices.toHashSet()
                editedSlots.clear()
                keepChannels()
                val used = list.count { !it.isEmpty }
                _statusBanner.value = ui(R.string.bn_ch_read, used, count)
                appendLog("Read $used/$count channels from radio")
            } catch (e: Exception) {
                _statusBanner.value = fail(e)
                appendLog("Read channels error: ${e.message}")
            } finally {
                endTransfer()
            }
        }
    }

    fun writeAllChannels() {
        if (!ble.state.value.isConnected || _isBusy.value || _channels.value.isEmpty()) return
        viewModelScope.launch {
            if (!beginTransfer()) return@launch
            _progress.value = 0f
            _statusBanner.value = ui(R.string.bn_ch_writing)
            try {
                // Only slots read from the radio or edited here; the ones between are placeholders
                val list = _channels.value.filter { it.index in readSlots || it.index in editedSlots }
                if (list.isEmpty()) throw NotSent(uiError(R.string.ch_read_first))
                for (ch in list.filter { it.index !in readSlots }) {
                    val there = ble.readFlash(K10MemoryMap.CHANNELS_BASE + ch.index * 16L, 16)
                    val attr = ble.readFlash(K10MemoryMap.CHANNEL_ATTR_BASE + ch.index * 2L, 2).readU16LE(0)
                    if (!K10Channel.decode(ch.index, there, null, attr).isEmpty) throw NotSent(uiError(R.string.ch_in_use, ch.index + 1))
                }
                val runs = consecutiveRuns(list)
                var done = 0
                for (run in runs) {
                    val first = run.first().index
                    val recOut = ByteArrayOutputStream(run.size * 16)
                    val nameOut = ByteArrayOutputStream(run.size * 16)
                    val attrOut = ByteArrayOutputStream(run.size * 2)
                    for (ch in run) {
                        recOut.write(ch.encode())
                        nameOut.write(ch.encodeName())
                        val aw = ch.attrWord
                        attrOut.write(aw and 0xFF)
                        attrOut.write((aw ushr 8) and 0xFF)
                    }
                    val from = 0.98f * done / list.size
                    val share = 0.98f * run.size / list.size
                    ble.writeFlash(K10MemoryMap.CHANNELS_BASE + first * 16L, recOut.toByteArray()) { _progress.value = from + share * it * 0.45f }
                    ble.writeFlash(K10MemoryMap.CHANNEL_NAMES_BASE + first * 16L, nameOut.toByteArray()) { _progress.value = from + share * (0.45f + it * 0.45f) }
                    ble.writeFlash(K10MemoryMap.CHANNEL_ATTR_BASE + first * 2L, attrOut.toByteArray()) { _progress.value = from + share * (0.90f + it * 0.10f) }
                    done += run.size
                }
                ble.reloadConfig()
                readSlots.addAll(list.map { it.index })
                editedSlots.clear()
                keepChannels()
                _progress.value = 1f
                _statusBanner.value = ui(R.string.bn_ch_written, list.size)
            } catch (e: Exception) {
                _statusBanner.value = (e as? NotSent)?.text ?: fail(e)
                appendLog("Write channels error: ${e.message}")
            } finally {
                endTransfer()
            }
        }
    }

    fun saveChannelLocally(updated: K10Channel) {
        val list = _channels.value.toMutableList()
        while (list.size <= updated.index) {
            list.add(K10Channel.empty(list.size))
        }
        list[updated.index] = updated
        editedSlots.add(updated.index)
        _channels.value = list
        keepChannels()
    }

    // MARK: - Kept on the phone, and files

    private val keptChannels get() = File(getApplication<Application>().filesDir, "channels.bin")
    private val keptSettings get() = File(getApplication<Application>().filesDir, "settings.json")

    /** With which slots are the radio's and which were changed here: after a restart it goes on as before. */
    private fun keepChannels() {
        try { keptChannels.writeBytes(K10Backup.channels(_channels.value)) } catch (_: Exception) { return }
        prefs.edit().putString("ch_read", readSlots.joinToString(",")).putString("ch_edited", editedSlots.joinToString(",")).apply()
    }
    private fun keepSettings(s: K10StockSettings) {
        try { keptSettings.writeText(K10Backup.settings(s, _aprsConfig.value, ble.firmwareVersion.value, System.currentTimeMillis())) } catch (_: Exception) { }
    }
    private suspend fun loadKept() {
        val (ch, set, heard) = withContext(Dispatchers.IO) {
            Triple(
                try { K10Backup.channelsFrom(keptChannels.readBytes()) } catch (_: Exception) { null },
                try { K10Backup.settingsFrom(keptSettings.readBytes()) } catch (_: Exception) { null },
                try { keptPackets.readLines().mapNotNull { AprsKept.packet(it) } } catch (_: Exception) { emptyList() }
            )
        }
        // the radio itself, or the user, may have been quicker
        if (ch != null && _channels.value.isEmpty()) {
            fun slots(k: String) = (prefs.getString(k, "") ?: "").split(',').mapNotNull { it.toIntOrNull() }
            _channels.value = ch; readSlots = slots("ch_read").toHashSet(); editedSlots.addAll(slots("ch_edited"))
        }
        // as the radio had them when it was last read: only what is changed from here on is written
        if (set != null && _settingsSource.value == SettingsSource.DEFAULTS && !_settingsDirty.value) {
            _stockSettings.value = set; syncedSettings = set; _settingsSource.value = SettingsSource.SAVED
        }
        _packets.value = (_packets.value + heard).take(300)
    }

    fun channelsFile(): ByteArray = K10Backup.channels(_channels.value)
    fun settingsFile(): ByteArray = K10Backup.settings(_stockSettings.value, _aprsConfig.value, ble.firmwareVersion.value, System.currentTimeMillis()).toByteArray()
    fun wrote(ok: Boolean) { _statusBanner.value = if (ok) ui(R.string.file_saved) else uiError(R.string.file_not_saved) }
    fun unreadable() { _statusBanner.value = uiError(R.string.file_unreadable) }

    /** Into the list here; "Write to the radio" then takes them over. */
    fun importChannels(name: String, d: ByteArray) {
        val head = String(d, 0, minOf(d.size, 12), Charsets.UTF_8).removePrefix("\uFEFF").trimStart('"').lowercase(Locale.US)
        val table = name.lowercase(Locale.US).let { it.endsWith(".csv") || it.endsWith(".txt") } || head.startsWith("index") || head.startsWith("channel")
        val new = (if (table) null else K10Backup.channelsFrom(d)) ?: K10Backup.fromCsv(String(d, Charsets.UTF_8), _channels.value)
        if (new.none { !it.isEmpty }) { _statusBanner.value = uiError(R.string.ch_file_bad); return }
        _channels.value = K10Backup.merge(_channels.value, new)
        editedSlots.addAll(new.filter { !it.isEmpty }.map { it.index })
        keepChannels()
        _statusBanner.value = ui(R.string.ch_imported, new.count { !it.isEmpty })
    }

    fun importSettings(d: ByteArray) {
        val s = K10Backup.settingsFrom(d)
        if (s == null) { _statusBanner.value = uiError(R.string.set_file_bad); return }
        // where it may transmit is for the radio's own hidden menu to say, not for a file
        _stockSettings.value = s.copy(fLock = _stockSettings.value.fLock)
        syncedSettings = null
        _settingsSource.value = SettingsSource.FILE
        _settingsDirty.value = true
        _statusBanner.value = ui(R.string.set_imported)
    }

    fun exportChannelsCsv(): String = K10Backup.csv(_channels.value)

    // MARK: - Settings Read / Write / Calibration Backup

    fun updateStockSettings(transform: (K10StockSettings) -> K10StockSettings) {
        _stockSettings.value = transform(_stockSettings.value)
        _settingsDirty.value = true
    }

    fun readRadioSettings() {
        if (!ble.state.value.isConnected || _isBusy.value) return
        viewModelScope.launch { readRadioSettingsInternal(silent = false) }
    }

    private suspend fun readRadioSettingsInternal(silent: Boolean) {
        if (!silent) {
            if (!beginTransfer()) return
            _progress.value = 0f
            _statusBanner.value = ui(R.string.bn_set_reading)
        }
        try {
            val raw = ble.readFlash(K10MemoryMap.SETTINGS_BASE, K10MemoryMap.SETTINGS_SIZE) {
                if (!silent) _progress.value = it * 0.9f
            }
            var tz = 40
            try {
                K10MemoryMap.decodeTimeZone(ble.readFlash(K10MemoryMap.TZ_FLASH_ADDR, 3))?.let { tz = it }
            } catch (_: Exception) {
            }
            val read = K10StockSettings.decode(raw, tz)
            if (silent && _settingsDirty.value) return          // changed here or from a file, and not written yet
            _stockSettings.value = read
            syncedSettings = read
            keepSettings(read)
            _settingsSource.value = SettingsSource.RADIO
            _settingsDirty.value = false
            if (!silent) _statusBanner.value = ui(R.string.bn_set_read)
        } catch (e: Exception) {
            if (!silent) _statusBanner.value = fail(e)
        } finally {
            if (!silent) endTransfer()
        }
    }

    fun writeRadioSettings() {
        if (!ble.state.value.isConnected || _isBusy.value) return
        viewModelScope.launch {
            if (!beginTransfer()) return@launch
            _progress.value = 0f
            _statusBanner.value = ui(R.string.bn_set_writing)
            try {
                // Onto the sector as it is now: the radio keeps other things there too (VFO state)
                val now = ble.readFlash(K10MemoryMap.SETTINGS_BASE, K10MemoryMap.SETTINGS_SIZE)
                val mine = _stockSettings.value
                val data = mine.copy(fLock = K10StockSettings.decode(now).fLock).merged(now, syncedSettings)
                ble.writeFlash(K10MemoryMap.SETTINGS_BASE, data) { _progress.value = it * 0.85f }
                if (mine.timeZoneIndex != syncedSettings?.timeZoneIndex) ble.writeFlash(K10MemoryMap.TZ_FLASH_ADDR, K10MemoryMap.encodeTimeZone(mine.timeZoneIndex))
                ble.reloadConfig()
                _progress.value = 1f
                val saved = K10StockSettings.decode(data, mine.timeZoneIndex)
                syncedSettings = saved
                keepSettings(saved)
                _settingsSource.value = SettingsSource.RADIO
                if (_stockSettings.compareAndSet(mine, saved)) _settingsDirty.value = false      // else changed here meanwhile
                _statusBanner.value = ui(R.string.bn_set_written)
            } catch (e: Exception) {
                _statusBanner.value = fail(e)
            } finally {
                endTransfer()
            }
        }
    }

    /** The factory calibration from a file, in place of what is there. Read again after it: written wrong, the radio is off frequency. */
    fun restoreCalibration(d: ByteArray) {
        if (d.size != K10MemoryMap.CALIBRATION_SIZE || d.all { it == d[0] }) { _statusBanner.value = uiError(R.string.cal_file_bad, K10MemoryMap.CALIBRATION_SIZE, d.size); return }
        if (!ble.state.value.isConnected || _isBusy.value) return
        viewModelScope.launch {
            if (!beginTransfer()) return@launch
            _progress.value = 0f
            _statusBanner.value = ui(R.string.bn_cal_writing)
            try {
                ble.writeFlash(K10MemoryMap.CALIBRATION_BASE, d, allowCalibration = true) { _progress.value = it * 0.6f }
                val back = ble.readFlash(K10MemoryMap.CALIBRATION_BASE, d.size) { _progress.value = 0.6f + it * 0.4f }
                if (!back.contentEquals(d)) throw NotSent(uiError(R.string.st_read_back))
                _calibrationBackup.value = d
                _calibrationSha256.value = MessageDigest.getInstance("SHA-256").digest(d).joinToString("") { "%02x".format(it) }
                try { ble.reloadConfig() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                readBatteryCalibration()
                _statusBanner.value = ui(R.string.bn_cal_written)
                appendLog("Calibration restored from a file, SHA-256=${_calibrationSha256.value.take(16)}...")
            } catch (e: Exception) {
                _statusBanner.value = (e as? NotSent)?.text ?: fail(e)
            } finally {
                endTransfer()
            }
        }
    }

    fun backupCalibrationSector() {
        if (!ble.state.value.isConnected || _isBusy.value) return
        viewModelScope.launch {
            if (!beginTransfer()) return@launch
            _progress.value = 0f
            _statusBanner.value = ui(R.string.bn_cal_reading)
            try {
                val raw = ble.readFlash(K10MemoryMap.CALIBRATION_BASE, K10MemoryMap.CALIBRATION_SIZE) {
                    _progress.value = it
                }
                _calibrationBackup.value = raw
                val digest = MessageDigest.getInstance("SHA-256").digest(raw)
                val sha = digest.joinToString("") { "%02x".format(it) }
                _calibrationSha256.value = sha
                _statusBanner.value = ui(R.string.bn_cal_read)
                appendLog("Calibration 0x020000 backed up, SHA-256=${sha.take(16)}...")
            } catch (e: Exception) {
                _statusBanner.value = fail(e)
            } finally {
                endTransfer()
            }
        }
    }

    // MARK: - APRS Actions

    /** Where stations that moved have been, oldest first, from the packets at hand. */
    fun aprsWays(): Map<String, List<AprsPacket>> = _packets.value.filter { it.latitude != null && it.longitude != null }
        .groupBy { it.mapDisplayName }.mapValues { (_, p) -> p.sortedBy { it.timestampMs }.distinctBy { it.latitude to it.longitude } }.filterValues { it.size > 1 }
    fun aprsExport(): GeoExport {
        fun at(p: AprsPacket) = GeoExport.Point(p.latitude!!, p.longitude!!, p.timestampMs / 1000)
        val cut = System.currentTimeMillis() - _mapMaxAgeMinutes.value * 60_000L
        val last = LinkedHashMap<String, AprsPacket>()
        (_isStations.value.values + _packets.value.reversed()).filter { it.timestampMs >= cut && it.latitude != null && it.longitude != null }.forEach { last[it.mapDisplayName] = it }
        return GeoExport("APRS", aprsWays().map { (n, p) -> GeoExport.Track(n, listOf(p.map { at(it) })) }, last.map { (n, p) -> GeoExport.Mark(n, at(p), p.mapText) })
    }

    private var isCenter: Pair<Double, Double>? = null
    /** With another server or radius, around the same place; not when it is off. */
    fun renewAprsIs() {
        if (aprsIs.state.value == AprsIsState.OFF) return
        isCenter?.let { connectAprsIs(it.first, it.second) } ?: connectAprsIs()
    }

    fun connectAprsIs(centerLat: Double = _phoneLat.value, centerLon: Double = _phoneLon.value) {
        isCenter = centerLat to centerLon
        val call = effectiveIgateCallsign()
        val readOnly = call.startsWith("N0CALL")
        aprsIs.connect(_igateServer.value, call, centerLat, centerLon, _aprsIsRadiusKm.value, readOnly)
    }

    fun syncRadioAprsLog() {
        if (!ble.state.value.isConnected || _isBusy.value) return
        viewModelScope.launch {
            if (!beginTransfer()) return@launch
            _progress.value = 0f
            _statusBanner.value = ui(R.string.bn_log_reading)
            try {
                val first = (0 until K10AprsLog.SECTORS).map {
                    _progress.value = 0.2f * it / K10AprsLog.SECTORS
                    ble.readFlash(K10AprsLog.at(it), 4).readU32LE(0)
                }
                val order = K10AprsLog.order(first)
                val synced = mutableListOf<Pair<Long, AprsPacket>>()
                for ((k, sector) in order.withIndex()) {        // the newest first, until one has nothing new
                    val raw = ble.readFlash(K10AprsLog.at(sector), K10AprsLog.SECTOR) { _progress.value = 0.2f + 0.8f * (k + it) / order.size }
                    val records = K10AprsLog.decode(sector, raw)
                    val new = records.filter { !K10AprsLog.isKnown(it, _packets.value) }
                    synced += new.map { it.seq to it.packet }
                    if (records.isNotEmpty() && new.isEmpty()) break
                }
                if (synced.isNotEmpty()) {
                    synced.sortByDescending { it.first }
                    val merged = (synced.map { it.second } + _packets.value)
                        .sortedByDescending { it.timestampMs }
                        .take(300)
                    _packets.value = merged
                    keepPackets()
                }
                _statusBanner.value = ui(R.string.bn_log_read, synced.size)
                appendLog("Synced ${synced.size} APRS log entries from radio flash")
            } catch (e: Exception) {
                _statusBanner.value = fail(e)
                appendLog("APRS log sync error: ${e.message}")
            } finally {
                endTransfer()
            }
        }
    }

    // MARK: - Satellites

    private fun loadCachedTles() {
        val updated = _satellites.value.map { sat ->
            val l1 = tlePrefs.getString("tle1_${sat.noradId}", "") ?: ""
            val l2 = tlePrefs.getString("tle2_${sat.noradId}", "") ?: ""
            if (l1.isNotEmpty() && l2.isNotEmpty()) sat.copy(tle1 = l1, tle2 = l2) else sat
        }
        _satellites.value = updated
        if (updated.any { it.tle1.isNotEmpty() }) recomputePasses()
        refreshTlesIfOld()
    }

    /** The orbits drift by the day: elements older than one are fetched again. */
    private fun refreshTlesIfOld() {
        val asked = tlePrefs.getStringSet("asked", null).orEmpty()          // one new in the list does not wait for it
        if (System.currentTimeMillis() - tlePrefs.getLong("fetched_at", 0L) > 24 * 3_600_000L || _satellites.value.any { "${it.noradId}" !in asked }) refreshSatelliteTles()
    }

    /** A channel the user added: a new one, or one that was changed. */
    fun saveCustomSatellite(s: AmateurSatellite) {
        val l = _satellites.value
        setCustom(if (l.any { it.id == s.id }) l.map { if (it.id == s.id) s else it } else l + s)
        setSatFilter(_satForecastHours.value, _satMinElevationDeg.value, _satHidden.value - s.noradId)
    }
    fun removeCustomSatellite(id: String) {
        setCustom(_satellites.value.filter { it.id != id })
        recomputePasses()
    }
    private fun setCustom(all: List<AmateurSatellite>) {
        _satellites.value = all
        prefs.edit().putString("sat_custom", SatelliteEngine.customToJson(all.filter(SatelliteEngine::isCustom))).apply()
        loadCachedTles()
    }

    fun refreshSatelliteTles() {
        if (_tleUpdating.value) return
        viewModelScope.launch {
            _tleUpdating.value = true
            var more = false
            try {
                val norads = _satellites.value.map { it.noradId }.toSet()
                val fetched = SatelliteEngine.fetchTles(norads)
                tracker.refreshAmsatStatus()
                if (fetched.isNotEmpty()) {
                    val editor = tlePrefs.edit()
                    fetched.forEach { (id, pair) ->
                        editor.putString("tle1_$id", pair.first)
                        editor.putString("tle2_$id", pair.second)
                    }
                    editor.putLong("fetched_at", System.currentTimeMillis())
                    editor.putStringSet("asked", norads.map { "$it" }.toSet())
                    editor.apply()
                    _satellites.value = _satellites.value.map { sat ->
                        val pair = fetched[sat.noradId]
                        if (pair != null) sat.copy(tle1 = pair.first, tle2 = pair.second) else sat
                    }
                    appendLog("Updated TLEs for ${fetched.size} satellites")
                }
                recomputePasses()
                more = fetched.isNotEmpty() && _satellites.value.any { it.noradId !in norads }
            } finally {
                _tleUpdating.value = false
            }
            if (more) refreshSatelliteTles()          // one was added meanwhile
        }
    }

    fun setSatFilter(hours: Int, minElDeg: Double, hidden: Set<Int>) {
        _satHidden.value = hidden
        prefs.edit().putInt("sat_hours", hours).putFloat("sat_min_el", minElDeg.toFloat()).putStringSet("sat_hidden", hidden.map { "$it" }.toSet()).apply()
        _satForecastHours.value = hours
        _satMinElevationDeg.value = minElDeg
        recomputePasses()
    }

    fun recomputePasses() {
        viewModelScope.launch {
            val custom = _satellites.value.filter(SatelliteEngine::isCustom)        // always listed
            val filteredSats = _satellites.value.filter { s -> (tracker.isListed(s.noradId) || custom.any { it.noradId == s.noradId }) && s.noradId !in _satHidden.value }
            val passes = withContext(Dispatchers.Default) {
                SatelliteEngine.predictPasses(
                    satellites = filteredSats,
                    obsLat = _phoneLat.value,
                    obsLon = _phoneLon.value,
                    hours = _satForecastHours.value,
                    minElDeg = _satMinElevationDeg.value
                )
            }
            _upcomingPasses.value = passes
            tracker.ratePasses(passes)
        }
    }

    override fun onCleared() {
        super.onCleared()
        RadioService.onStop = null; RadioService.onWake = null
        RadioService.update(getApplication(), null)
        stopAutoPolling()
        tracker.close()
        audio.stopPlaying()
        audio.resetSession()
        aprsIs.disconnect()
        ble.close()
        try {
            (getApplication<Application>().getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(locationListener)
        } catch (_: Exception) {
        }
    }
}
