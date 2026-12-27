package io.github.f0c.k10bleplus.store

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.f0c.k10bleplus.aprs.AprsIsClient
import io.github.f0c.k10bleplus.audio.ActiveSatelliteTag
import io.github.f0c.k10bleplus.audio.AudioStreamState
import io.github.f0c.k10bleplus.audio.K10AudioEngine
import io.github.f0c.k10bleplus.ble.K10BleManager
import io.github.f0c.k10bleplus.protocol.AprsDirection
import io.github.f0c.k10bleplus.protocol.AprsPacket
import io.github.f0c.k10bleplus.protocol.Ax25Aprs
import io.github.f0c.k10bleplus.protocol.K10AprsConfig
import io.github.f0c.k10bleplus.protocol.K10Channel
import io.github.f0c.k10bleplus.protocol.K10MemoryMap
import io.github.f0c.k10bleplus.protocol.K10StockSettings
import io.github.f0c.k10bleplus.protocol.readU16LE
import io.github.f0c.k10bleplus.protocol.readU32LE
import io.github.f0c.k10bleplus.sat.AmateurSatellite
import io.github.f0c.k10bleplus.sat.SatelliteEngine
import io.github.f0c.k10bleplus.sat.SatellitePass
import io.github.f0c.k10bleplus.sat.SatelliteTracker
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

enum class SettingsSource { DEFAULTS, RADIO, FILE }

class RadioViewModel(application: Application) : AndroidViewModel(application) {
    val ble = K10BleManager(application)
    val audio = K10AudioEngine(application)
    val aprsIs = AprsIsClient()

    private val prefs = application.getSharedPreferences("k10_store_prefs", Context.MODE_PRIVATE)
    private val tlePrefs = application.getSharedPreferences("k10_tle_cache", Context.MODE_PRIVATE)

    // UI state
    private val _showBleSheet = MutableStateFlow(false)
    val showBleSheet: StateFlow<Boolean> = _showBleSheet.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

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
    private val _satellites = MutableStateFlow(SatelliteEngine.defaultCatalog)
    val satellites: StateFlow<List<AmateurSatellite>> = _satellites.asStateFlow()

    private val _upcomingPasses = MutableStateFlow<List<SatellitePass>>(emptyList())
    val upcomingPasses: StateFlow<List<SatellitePass>> = _upcomingPasses.asStateFlow()

    private val _tleUpdating = MutableStateFlow(false)
    val tleUpdating: StateFlow<Boolean> = _tleUpdating.asStateFlow()

    private val _satForecastHours = MutableStateFlow(24)
    val satForecastHours: StateFlow<Int> = _satForecastHours.asStateFlow()

    private val _satMinElevationDeg = MutableStateFlow(10.0)
    val satMinElevationDeg: StateFlow<Double> = _satMinElevationDeg.asStateFlow()

    // Calibration & Logs
    private val _calibrationBackup = MutableStateFlow<ByteArray?>(null)
    val calibrationBackup: StateFlow<ByteArray?> = _calibrationBackup.asStateFlow()

    private val _calibrationSha256 = MutableStateFlow("")
    val calibrationSha256: StateFlow<String> = _calibrationSha256.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    // Phone location. Shanghai only centres the map until there is a fix: hasPhoneFix says whether
    // the position is real, nothing else may leave the phone.
    private var hasPhoneFix = false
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
        satTakesTone = { ble.satTakesTone }
    )

    init {
        ble.onLog = { appendLog(it) }
        ble.onAudioStatus = { audio.onStatusPacket(it) }
        ble.onRadioAudioFrame = { cmd, body, ts -> audio.onRadioFrame(cmd, body, ts) }
        ble.onAudioFrame = { data, ts -> audio.onLegacy12BitFrame(data, ts) }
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

        refreshPhoneLocation()
        loadCachedTles()
        viewModelScope.launch {
            tracker.refreshAmsatStatus()
            recomputePasses()
        }
    }

    fun setShowBleSheet(show: Boolean) { _showBleSheet.value = show }
    fun setChannelScanLimit(limit: Int) { _channelScanLimit.value = limit }
    fun clearLogs() { _logs.value = emptyList() }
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
            val rep = ble.startAudio()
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
                _statusBanner.value = if (hasPhoneFix) "Synced RTC & GPS ($fw)" else "Synced RTC, no phone position yet ($fw)"
            } catch (e: Exception) {
                _statusBanner.value = "Sync failed: ${e.message}"
            }
        }
    }

    fun rebootRadio() {
        viewModelScope.launch {
            try {
                ble.rebootRadio()
                _statusBanner.value = "Reboot command sent"
            } catch (e: Exception) {
                _statusBanner.value = "Reboot failed: ${e.message}"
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
                val rep = ble.startAudio()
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
                if (!noAck) _statusBanner.value = String.format(Locale.US, "Tuned %.5f MHz", rxMHz)
            } catch (e: Exception) {
                _statusBanner.value = "Tune failed: ${e.message}"
            }
        }
    }

    // A long run of commands: not while audio comes. The stock BLE module takes no more of them when the two
    // meet, and only a new connection helps. Nor during a pass: that would interrupt it.
    private var audioHeld = false

    private suspend fun beginTransfer(): Boolean {
        if (tracker.hush) {
            _statusBanner.value = "A satellite is being received: read or write the radio after the pass"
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

    private fun endTransfer() {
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
            _statusBanner.value = "Reading channels..."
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
                val used = list.count { !it.isEmpty }
                _statusBanner.value = "Read $used active channels ($count scanned)"
                appendLog("Read $used/$count channels from radio")
            } catch (e: Exception) {
                _statusBanner.value = "Read channels failed: ${e.message}"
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
            _statusBanner.value = "Writing channels..."
            try {
                // Only slots read from the radio or edited here; the ones between are placeholders
                val list = _channels.value.filter { it.index in readSlots || it.index in editedSlots }
                check(list.isNotEmpty()) { "read the channels from the radio first" }
                for (ch in list.filter { it.index !in readSlots }) {
                    val there = ble.readFlash(K10MemoryMap.CHANNELS_BASE + ch.index * 16L, 16)
                    val attr = ble.readFlash(K10MemoryMap.CHANNEL_ATTR_BASE + ch.index * 2L, 2).readU16LE(0)
                    check(K10Channel.decode(ch.index, there, null, attr).isEmpty) {
                        "CH-${ch.index + 1} is in use on the radio, read the channels first"
                    }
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
                _progress.value = 1f
                _statusBanner.value = "Wrote ${list.size} channel slots & hot-reloaded"
            } catch (e: Exception) {
                _statusBanner.value = "Write channels failed: ${e.message}"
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
    }

    fun exportChannelsCsv(): String {
        val sb = StringBuilder("Channel,Name,RxMHz,OffsetMHz,OffsetDir,Power,Bandwidth,Modulation,RxCTCSS,TxCTCSS,BCL,TxLock\n")
        for (ch in _channels.value) {
            if (ch.isEmpty) continue
            sb.append(
                String.format(
                    Locale.US,
                    "%d,%s,%.5f,%.5f,%s,%s,%s,%s,%.1f,%.1f,%d,%d\n",
                    ch.index + 1,
                    ch.name.replace(",", " "),
                    ch.rxFreqMHz,
                    ch.txOffsetMHz,
                    ch.offsetDir.name,
                    ch.txPower.name,
                    ch.bandwidth.name,
                    ch.modulation.name,
                    ch.rxCtcssTenths / 10.0,
                    ch.txCtcssTenths / 10.0,
                    if (ch.busyLock) 1 else 0,
                    if (ch.txLock) 1 else 0
                )
            )
        }
        return sb.toString()
    }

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
            _statusBanner.value = "Reading radio settings..."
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
            _stockSettings.value = K10StockSettings.decode(raw, tz)
            _settingsSource.value = SettingsSource.RADIO
            _settingsDirty.value = false
            if (!silent) _statusBanner.value = "Radio settings loaded"
        } catch (e: Exception) {
            if (!silent) _statusBanner.value = "Read settings failed: ${e.message}"
        } finally {
            if (!silent) endTransfer()
        }
    }

    fun writeRadioSettings() {
        if (!ble.state.value.isConnected || _isBusy.value) return
        viewModelScope.launch {
            if (!beginTransfer()) return@launch
            _progress.value = 0f
            _statusBanner.value = "Writing radio settings..."
            try {
                // Onto the sector as it is now: the radio keeps other things there too (VFO state)
                val now = ble.readFlash(K10MemoryMap.SETTINGS_BASE, K10MemoryMap.SETTINGS_SIZE)
                val data = _stockSettings.value.copy(rawBytes = now).encode()
                ble.writeFlash(K10MemoryMap.SETTINGS_BASE, data) { _progress.value = it * 0.85f }
                ble.writeFlash(K10MemoryMap.TZ_FLASH_ADDR, K10MemoryMap.encodeTimeZone(_stockSettings.value.timeZoneIndex))
                ble.reloadConfig()
                _progress.value = 1f
                _settingsDirty.value = false
                _statusBanner.value = "Settings saved & hot-reloaded"
            } catch (e: Exception) {
                _statusBanner.value = "Write settings failed: ${e.message}"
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
            _statusBanner.value = "Backing up calibration (0x020000)..."
            try {
                val raw = ble.readFlash(K10MemoryMap.CALIBRATION_BASE, K10MemoryMap.CALIBRATION_SIZE) {
                    _progress.value = it
                }
                _calibrationBackup.value = raw
                val digest = MessageDigest.getInstance("SHA-256").digest(raw)
                val sha = digest.joinToString("") { "%02x".format(it) }
                _calibrationSha256.value = sha
                _statusBanner.value = "Calibration backed up (${raw.size} B)"
                appendLog("Calibration 0x020000 backed up, SHA-256=${sha.take(16)}...")
            } catch (e: Exception) {
                _statusBanner.value = "Calibration backup failed: ${e.message}"
            } finally {
                endTransfer()
            }
        }
    }

    // MARK: - APRS Actions

    fun connectAprsIs(centerLat: Double = _phoneLat.value, centerLon: Double = _phoneLon.value) {
        val call = effectiveIgateCallsign()
        val readOnly = call.startsWith("N0CALL")
        aprsIs.connect(_igateServer.value, call, centerLat, centerLon, _aprsIsRadiusKm.value, readOnly)
    }

    fun syncRadioAprsLog() {
        if (!ble.state.value.isConnected || _isBusy.value) return
        viewModelScope.launch {
            if (!beginTransfer()) return@launch
            _progress.value = 0f
            _statusBanner.value = "Syncing radio APRS log (0x0E1000)..."
            try {
                val totalBytes = K10MemoryMap.APRS_LOG_SLOTS * K10MemoryMap.APRS_LOG_SLOT_SIZE
                val raw = ble.readFlash(K10MemoryMap.APRS_LOG_BASE, totalBytes) { _progress.value = it }
                val existingKeys = _packets.value.map { "${it.source}|${it.info}|${it.timestampMs / 1000L}" }.toHashSet()
                val synced = mutableListOf<Pair<Long, AprsPacket>>()
                for (slot in 0 until K10MemoryMap.APRS_LOG_SLOTS) {
                    val off = slot * K10MemoryMap.APRS_LOG_SLOT_SIZE
                    val seq = raw.readU32LE(off)
                    if (seq == 0L || seq == 0xFFFFFFFFL) continue
                    val utc = raw.readU32LE(off + 4)
                    val dirByte = raw[off + 0x14].toInt() and 0xFF
                    val dir = if (dirByte == 'T'.code) AprsDirection.TX else AprsDirection.RX
                    var frameEnd = off + 24
                    val limit = off + K10MemoryMap.APRS_LOG_SLOT_SIZE
                    while (frameEnd < limit) {
                        val b = raw[frameEnd].toInt() and 0xFF
                        if (b == 0x00 || b == 0xFF) break
                        frameEnd++
                    }
                    val frameLen = frameEnd - (off + 24)
                    if (frameLen < 16) continue
                    val ax25 = raw.copyOfRange(off + 24, frameEnd)
                    val parsed = Ax25Aprs.decodeAX25(ax25, dir) ?: continue
                    val tsMs = if (utc > 1_500_000_000L) utc * 1000L else System.currentTimeMillis()
                    val pkt = parsed.copy(timestampMs = tsMs)
                    val key = "${pkt.source}|${pkt.info}|${pkt.timestampMs / 1000L}"
                    if (existingKeys.add(key)) {
                        synced.add(seq to pkt)
                    }
                }
                if (synced.isNotEmpty()) {
                    synced.sortByDescending { it.first }
                    val merged = (synced.map { it.second } + _packets.value)
                        .sortedByDescending { it.timestampMs }
                        .take(300)
                    _packets.value = merged
                }
                _statusBanner.value = "Synced ${synced.size} APRS log entries"
                appendLog("Synced ${synced.size} APRS log entries from radio flash")
            } catch (e: Exception) {
                _statusBanner.value = "APRS log sync failed: ${e.message}"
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
        if (System.currentTimeMillis() - tlePrefs.getLong("fetched_at", 0L) > 24 * 3_600_000L) refreshSatelliteTles()
    }

    fun refreshSatelliteTles() {
        if (_tleUpdating.value) return
        viewModelScope.launch {
            _tleUpdating.value = true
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
                    editor.apply()
                    _satellites.value = _satellites.value.map { sat ->
                        val pair = fetched[sat.noradId]
                        if (pair != null) sat.copy(tle1 = pair.first, tle2 = pair.second) else sat
                    }
                    appendLog("Updated TLEs for ${fetched.size} satellites")
                }
                recomputePasses()
            } finally {
                _tleUpdating.value = false
            }
        }
    }

    fun setSatFilter(hours: Int, minElDeg: Double) {
        _satForecastHours.value = hours
        _satMinElevationDeg.value = minElDeg
        recomputePasses()
    }

    fun recomputePasses() {
        viewModelScope.launch {
            val filteredSats = _satellites.value.filter { tracker.isListed(it.noradId) }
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
