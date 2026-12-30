package io.github.f0c.k10bleplus.ble

import io.github.f0c.k10bleplus.store.StorageException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.f0c.k10bleplus.protocol.AprsTx
import io.github.f0c.k10bleplus.protocol.K10AprsConfig
import io.github.f0c.k10bleplus.protocol.SiMode
import io.github.f0c.k10bleplus.protocol.SiProtocol
import io.github.f0c.k10bleplus.protocol.SiStatus
import io.github.f0c.k10bleplus.store.RadioLink
import io.github.f0c.k10bleplus.protocol.K10AudioReply
import io.github.f0c.k10bleplus.protocol.K10Protocol
import io.github.f0c.k10bleplus.protocol.readCString
import io.github.f0c.k10bleplus.protocol.readS16LE
import io.github.f0c.k10bleplus.protocol.readU16LE
import io.github.f0c.k10bleplus.protocol.readU32LE
import io.github.f0c.k10bleplus.protocol.writeU16LE
import io.github.f0c.k10bleplus.protocol.writeU32LE
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

sealed class BleConnectionState {
    data object Idle : BleConnectionState()
    data object Scanning : BleConnectionState()
    data class Connecting(val name: String) : BleConnectionState()
    data class Connected(val name: String) : BleConnectionState()
    data class Error(val message: String) : BleConnectionState()

    val isConnected: Boolean get() = this is Connected
}

data class DiscoveredK10Device(
    val address: String,
    val name: String,
    val rssi: Int,
    val lastSeenMs: Long = System.currentTimeMillis()
)

data class RssiReading(
    val rssi: Int,
    val noise: Int,
    val glitch: Int,
    val vfoADbm: Int?,
    val vfoBDbm: Int?
)

@SuppressLint("MissingPermission")
class K10BleManager(private val context: Context) : RadioLink {
    private val prefs = context.getSharedPreferences("k10_ble_prefs", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager.adapter

    private val _state = MutableStateFlow<BleConnectionState>(BleConnectionState.Idle)
    val state: StateFlow<BleConnectionState> = _state.asStateFlow()

    private val _discoveredDevices = MutableStateFlow<List<DiscoveredK10Device>>(emptyList())
    val discoveredDevices: StateFlow<List<DiscoveredK10Device>> = _discoveredDevices.asStateFlow()

    private val _firmwareVersion = MutableStateFlow("")
    val firmwareVersion: StateFlow<String> = _firmwareVersion.asStateFlow()

    private val _mtuSize = MutableStateFlow(20)
    val mtuSize: StateFlow<Int> = _mtuSize.asStateFlow()

    private val _autoReconnect = MutableStateFlow(prefs.getBoolean(KEY_AUTO_RECONNECT, true))
    val autoReconnect: StateFlow<Boolean> = _autoReconnect.asStateFlow()

    private val _showAllDevices = MutableStateFlow(false)
    val showAllDevices: StateFlow<Boolean> = _showAllDevices.asStateFlow()

    private val _lastDeviceName = MutableStateFlow(prefs.getString(KEY_LAST_NAME, "") ?: "")
    val lastDeviceName: StateFlow<String> = _lastDeviceName.asStateFlow()

    private val _lastDeviceAddress = MutableStateFlow(prefs.getString(KEY_LAST_ADDR, "") ?: "")
    val lastDeviceAddress: StateFlow<String> = _lastDeviceAddress.asStateFlow()

    private val _txBytes = MutableStateFlow(0L)
    val txBytes: StateFlow<Long> = _txBytes.asStateFlow()

    private val _rxBytes = MutableStateFlow(0L)
    val rxBytes: StateFlow<Long> = _rxBytes.asStateFlow()

    private val _recentLogs = MutableStateFlow<List<String>>(emptyList())
    val recentLogs: StateFlow<List<String>> = _recentLogs.asStateFlow()

    val hasSavedDevice: Boolean get() = _lastDeviceAddress.value.isNotEmpty()

    /** Firmware 2.0: the app pool, the settings of the apps, tracks. */
    private val _radioIs2 = MutableStateFlow(false)
    val radioIs2: StateFlow<Boolean> = _radioIs2.asStateFlow()
    /** An overlay app runs on the radio: most commands are dropped until it ends. */
    @Volatile var radioInApp: Boolean = false
        private set
    /** RSSI and SNR that came with the audio while the Si4732 plays. */
    @Volatile var frameSignal: Pair<Int, Int> = 0 to 0

    @Volatile var radioGpsOn: Boolean = false
    @Volatile var radioGpsFix: Boolean = false
    @Volatile var audioOn: Boolean = false
    @Volatile var fastReconnect: Boolean = false
    @Volatile private var lastAudioFrameUptimeMs: Long = 0L

    val hasRecentAudioTraffic: Boolean
        get() = audioOn && lastAudioFrameUptimeMs > 0L && (SystemClock.uptimeMillis() - lastAudioFrameUptimeMs) < 2000L

    var onAprsFrameReceived: ((ByteArray) -> Unit)? = null
    var onAudioFrame: ((ByteArray, Long) -> Unit)? = null
    /** The frame's id (IND_ADPCM / IND_LINEAR), its body, when it came. */
    var onRadioAudioFrame: ((Int, ByteArray, Long) -> Unit)? = null
    var onAudioStatus: ((ByteArray) -> Unit)? = null
    var onConnectedReady: (() -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null
    var onLog: ((String) -> Unit)? = null

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private val discoveredMap = LinkedHashMap<String, BluetoothDevice>()
    private val parser = K10Protocol.StreamParser()
    private val cmdMutex = Mutex()
    private val writeMutex = Mutex()
    private val sessionId = K10Protocol.DEFAULT_SESSION_ID

    @Volatile private var pendingCmd: Int = -1
    @Volatile private var pendingDeferred: CompletableDeferred<K10Protocol.DecodedFrame>? = null
    @Volatile private var pendingWriteAck: CompletableDeferred<Boolean>? = null
    @Volatile private var userInitiatedDisconnect = false
    private var reconnectJob: Job? = null
    private var scanStopJob: Job? = null

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    /** Switching the phone's Bluetooth off ends the link without a retry that could work. */
    private val adapterReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_OFF -> {
                    val was = _state.value.isConnected
                    reconnectJob?.cancel()
                    cleanupGatt()
                    _state.value = BleConnectionState.Idle
                    if (was) onDisconnected?.invoke()
                }
                BluetoothAdapter.STATE_ON -> attemptAutoReconnect()
            }
        }
    }

    init {
        ContextCompat.registerReceiver(
            context, adapterReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED     // sent by the system's Bluetooth process
        )
    }

    fun close() {
        disconnect()
        try { context.unregisterReceiver(adapterReceiver) } catch (_: Exception) { }
    }

    private fun log(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg"
        val next = (_recentLogs.value + line).takeLast(12)
        _recentLogs.value = next
        onLog?.invoke(msg)
    }

    fun setAutoReconnect(enabled: Boolean) {
        _autoReconnect.value = enabled
        prefs.edit().putBoolean(KEY_AUTO_RECONNECT, enabled).apply()
    }

    fun setShowAllDevices(show: Boolean) {
        _showAllDevices.value = show
    }

    fun forgetSavedDevice() {
        _lastDeviceAddress.value = ""
        _lastDeviceName.value = ""
        prefs.edit().remove(KEY_LAST_ADDR).remove(KEY_LAST_NAME).apply()
        log("Cleared saved BLE device")
    }

    private fun saveLastDevice(address: String, name: String) {
        _lastDeviceAddress.value = address
        _lastDeviceName.value = name
        prefs.edit().putString(KEY_LAST_ADDR, address).putString(KEY_LAST_NAME, name).apply()
    }

    // MARK: - Scan / Connect / Reconnect / Disconnect

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val name = device.name ?: result.scanRecord?.deviceName ?: ""
            val upper = name.uppercase(Locale.US)
            val isSaved = _lastDeviceAddress.value.isNotEmpty() && device.address.equals(_lastDeviceAddress.value, ignoreCase = true)
            val isK10 = upper.contains("K10") || upper.contains("K8_") || upper.contains("QUANSHENG") || isSaved
            if (!isK10 && !(_showAllDevices.value && name.isNotEmpty())) return

            discoveredMap[device.address] = device
            val displayName = name.ifEmpty { device.address }
            val item = DiscoveredK10Device(device.address, displayName, result.rssi)
            val list = _discoveredDevices.value.toMutableList()
            val idx = list.indexOfFirst { it.address == item.address }
            if (idx >= 0) list[idx] = item else list.add(item)
            list.sortByDescending { it.rssi }
            _discoveredDevices.value = list
        }

        override fun onScanFailed(errorCode: Int) {
            _state.value = BleConnectionState.Error("BLE scan failed ($errorCode)")
            log("BLE scan failed: $errorCode")
        }
    }

    fun startScan() {
        val bt = adapter
        if (bt == null || !bt.isEnabled) {
            _state.value = BleConnectionState.Error("Bluetooth is off")
            log("Bluetooth unavailable or disabled")
            return
        }
        reconnectJob?.cancel()
        _discoveredDevices.value = emptyList()
        discoveredMap.clear()
        _state.value = BleConnectionState.Scanning
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            bt.bluetoothLeScanner?.startScan(null, settings, scanCallback)
            log("Scanning for UV-K10 Pro BLE devices...")
        } catch (e: Exception) {
            _state.value = BleConnectionState.Error(e.message ?: "Scan error")
            log("Scan error: ${e.message}")
        }
        scanStopJob?.cancel()
        scanStopJob = scope.launch {
            delay(15_000)
            if (_state.value is BleConnectionState.Scanning) stopScan()
        }
    }

    fun stopScan() {
        scanStopJob?.cancel()
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        if (_state.value is BleConnectionState.Scanning) {
            _state.value = BleConnectionState.Idle
        }
    }

    fun connect(address: String) {
        val device = discoveredMap[address] ?: try {
            adapter?.getRemoteDevice(address)
        } catch (_: Exception) {
            null
        } ?: return
        val name = device.name ?: _discoveredDevices.value.firstOrNull { it.address == address }?.name
            ?: _lastDeviceName.value.ifEmpty { "UV-K10 Pro" }
        connectDevice(device, name)
    }

    /** Not connected because the user wanted so. */
    val leftByUser: Boolean get() = userInitiatedDisconnect

    fun attemptAutoReconnect() {
        if ((!_autoReconnect.value && !fastReconnect) || userInitiatedDisconnect) return
        val bt = adapter ?: return
        if (!bt.isEnabled || _state.value.isConnected || gatt != null) return
        val addr = _lastDeviceAddress.value
        if (addr.isEmpty()) return
        try {
            val dev = bt.getRemoteDevice(addr)
            val name = _lastDeviceName.value.ifEmpty { "UV-K10 Pro" }
            log("Auto-reconnecting to $name ($addr)...")
            connectDevice(dev, name)
        } catch (e: Exception) {
            log("Auto-reconnect failed: ${e.message}")
        }
    }

    private fun connectDevice(device: BluetoothDevice, displayName: String) {
        userInitiatedDisconnect = false
        stopScan()
        reconnectJob?.cancel()
        cleanupGatt()

        _state.value = BleConnectionState.Connecting(displayName)
        log("Connecting to $displayName...")
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    fun disconnect() {
        userInitiatedDisconnect = true
        fastReconnect = false
        reconnectJob?.cancel()
        stopScan()
        cleanupGatt()
        _state.value = BleConnectionState.Idle
        log("BLE disconnected by user")
        onDisconnected?.invoke()
    }

    fun requestConnectionPriority(high: Boolean): Boolean {
        val g = gatt ?: return false
        val priority = if (high) {
            BluetoothGatt.CONNECTION_PRIORITY_HIGH
        } else {
            BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        }
        val ok = try {
            g.requestConnectionPriority(priority)
        } catch (e: Exception) {
            log("BLE priority request failed: ${e.message}")
            false
        }
        val label = if (high) "HIGH (11.25–15 ms)" else "BALANCED"
        log("Requested BLE connection priority: $label (ok=$ok)")
        return ok
    }

    private fun cleanupGatt() {
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        writeChar = null
        notifyChar = null
        _firmwareVersion.value = ""
        _radioIs2.value = false
        radioInApp = false; swOpen = null
        audioOn = false
        lastAudioFrameUptimeMs = 0L
        parser.reset()
        pendingDeferred?.completeExceptionally(IllegalStateException("BLE disconnected"))
        pendingDeferred = null
        pendingCmd = -1
        pendingWriteAck?.complete(false)
        pendingWriteAck = null
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                val name = g.device.name ?: _lastDeviceName.value.ifEmpty { "UV-K10 Pro" }
                saveLastDevice(g.device.address, name)
                log("BLE link connected, requesting MTU...")
                if (!g.requestMtu(247)) {
                    g.discoverServices()
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val wasUser = userInitiatedDisconnect
                cleanupGatt()
                _state.value = BleConnectionState.Idle
                log("BLE disconnected (status=$status)")
                onDisconnected?.invoke()

                if (!wasUser && (_autoReconnect.value || fastReconnect) && hasSavedDevice) {
                    val delayMs = if (fastReconnect) 450L else 2000L
                    reconnectJob?.cancel()
                    reconnectJob = scope.launch {
                        delay(delayMs)
                        attemptAutoReconnect()
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            _mtuSize.value = max(20, mtu - 3)
            log("MTU negotiated: $mtu (payload ${_mtuSize.value} B)")
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("Service discovery failed ($status), connecting again")
                g.disconnect()              // the disconnect callback cleans up and retries
                return
            }
            var targetService = g.getService(K10Protocol.SERVICE_UUID)
            if (targetService == null) {
                targetService = g.services.firstOrNull { svc ->
                    val u = svc.uuid.toString().uppercase(Locale.US)
                    !u.startsWith(K10Protocol.FORBIDDEN_OTA_PREFIX) && (u.startsWith("0000FF12") || u == "FF12")
                }
            }
            if (targetService == null) {
                cleanupGatt()
                _state.value = BleConnectionState.Error("0xFF12 UART service not found")
                log("Service 0xFF12 not found")
                return
            }

            writeChar = targetService.getCharacteristic(K10Protocol.WRITE_CHAR_UUID)
                ?: targetService.characteristics.firstOrNull { it.uuid.toString().uppercase(Locale.US).startsWith("0000FFF2") }
            notifyChar = targetService.getCharacteristic(K10Protocol.NOTIFY_CHAR_UUID)
                ?: targetService.characteristics.firstOrNull { it.uuid.toString().uppercase(Locale.US).startsWith("0000FFF3") }

            val nch = notifyChar
            if (writeChar == null || nch == null) {
                cleanupGatt()
                _state.value = BleConnectionState.Error("Missing FFF2/FFF3 characteristics")
                log("Missing FFF2 or FFF3")
                return
            }

            g.setCharacteristicNotification(nch, true)
            val cccd = nch.getDescriptor(K10Protocol.CCCD_UUID)
            if (cccd != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
            } else {
                markConnected(g)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == K10Protocol.CCCD_UUID) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    markConnected(g)
                } else {
                    log("Enable notify failed ($status), connecting again")
                    g.disconnect()
                }
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            pendingWriteAck?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handleIncomingBytes(value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val data = characteristic.value ?: return
            handleIncomingBytes(data)
        }
    }

    private fun markConnected(g: BluetoothGatt) {
        fastReconnect = false
        val name = g.device.name ?: _lastDeviceName.value.ifEmpty { "UV-K10 Pro" }
        saveLastDevice(g.device.address, name)
        _state.value = BleConnectionState.Connected(name)
        log("FFF3 notify active, MTU=${_mtuSize.value} B, ready")
        onConnectedReady?.invoke()
    }

    private fun handleIncomingBytes(data: ByteArray) {
        if (data.isEmpty()) return
        // Fast path: 182-byte legacy raw 12-bit audio notification
        if (data.size == 182 && (data[0].toInt() and 0xFF) >= 0xC0) {
            if (audioOn) {
                val now = SystemClock.uptimeMillis()
                lastAudioFrameUptimeMs = now
                onAudioFrame?.invoke(data, now)
                return
            }
        }
        _rxBytes.value += data.size
        val nowMs = SystemClock.uptimeMillis()
        val frames = parser.append(data)
        for (f in frames) {
            when (f.cmd) {
                K10Protocol.IND_APRS_RX -> {
                    val len = f.body.readU16LE(0)
                    if (len >= 16 && f.body.size >= 4 + len) {
                        onAprsFrameReceived?.invoke(f.body.copyOfRange(4, 4 + len))
                    }
                }
                K10Protocol.IND_AUDIO_STATUS -> {
                    onAudioStatus?.invoke(f.body)
                }
                K10Protocol.IND_ADPCM, K10Protocol.IND_LINEAR -> {
                    if (audioOn) {
                        lastAudioFrameUptimeMs = nowMs
                        if (f.body.size > 1) {
                            val v = (f.body[1].toInt() and 0xFF) shr 1
                            frameSignal = if (f.body[0].toInt() and 1 == 0) v to frameSignal.second else frameSignal.first to v
                        }
                        onRadioAudioFrame?.invoke(f.cmd, f.body, nowMs)
                    }
                }
                else -> {
                    if (pendingCmd == f.cmd) {
                        pendingCmd = -1
                        pendingDeferred?.complete(f)
                        pendingDeferred = null
                    }
                }
            }
        }
    }

    // MARK: - Transport

    private suspend fun writeRaw(data: ByteArray) = writeMutex.withLock {
        val g = gatt ?: throw IllegalStateException("Not connected")
        val ch = writeChar ?: throw IllegalStateException("Missing write characteristic")
        val withResp = (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
        val writeType = if (withResp) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        val maxChunk = max(20, _mtuSize.value)
        var offset = 0
        while (offset < data.size) {
            val end = min(offset + maxChunk, data.size)
            val slice = data.copyOfRange(offset, end)
            val ack = if (withResp) CompletableDeferred<Boolean>() else null
            pendingWriteAck = ack
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(ch, slice, writeType) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.writeType = writeType
                @Suppress("DEPRECATION")
                ch.value = slice
                @Suppress("DEPRECATION")
                g.writeCharacteristic(ch)
            }
            if (!ok) {
                pendingWriteAck = null
                throw IllegalStateException("BLE writeCharacteristic failed")
            }
            if (ack != null) {
                withTimeout(2500L) { ack.await() }
            } else {
                delay(12L)
            }
            offset = end
        }
        _txBytes.value += data.size
    }

    suspend fun sendCommand(
        frame: ByteArray,
        expectReply: Int,
        timeoutMs: Long = 3500L
    ): K10Protocol.DecodedFrame = cmdMutex.withLock {
        if (!_state.value.isConnected || writeChar == null) {
            throw IllegalStateException("Not connected to UV-K10 Pro")
        }
        val deferred = CompletableDeferred<K10Protocol.DecodedFrame>()
        pendingCmd = expectReply
        pendingDeferred = deferred
        try {
            writeRaw(frame)
            withTimeout(timeoutMs) { deferred.await() }
        } catch (e: Exception) {
            if (pendingDeferred === deferred) {
                pendingDeferred = null
                pendingCmd = -1
            }
            throw e
        }
    }

    // MARK: - High-Level Commands

    suspend fun handshake(latDeg: Double? = null, lonDeg: Double? = null, altM: Double? = null): String {
        val frame = K10Protocol.makeHandshake(sessionId, System.currentTimeMillis() / 1000L, latDeg, lonDeg, altM)
        val rep = sendCommand(frame, K10Protocol.REP_HANDSHAKE, 3500L)
        val fw = rep.body.readCString(0, 16).ifEmpty { "K10 Firmware" }
        _firmwareVersion.value = fw
        if (rep.body.size > 18) {
            val flags = rep.body[18].toInt() and 0xFF
            radioGpsOn = (flags and 1) != 0
            radioGpsFix = (flags and 2) != 0
        }
        _radioIs2.value = fw.startsWith("F4HWN") && rep.body.size > 19 && (rep.body[19].toInt() and 3) == 3
        if (latDeg != null && lonDeg != null) {
            val ns = if (latDeg >= 0) "N" else "S"
            val ew = if (lonDeg >= 0) "E" else "W"
            log(String.format(Locale.US, "Handshake OK, FW: %s · GPS %.5f%s %.5f%s %dm", fw, abs(latDeg), ns, abs(lonDeg), ew, (altM ?: 0.0).roundToInt()))
        } else {
            log("Handshake OK, FW: $fw · time synced")
        }
        return fw
    }

    suspend fun readRssi(): RssiReading {
        val rep = sendCommand(K10Protocol.makeReadRSSI(), K10Protocol.REP_READ_RSSI, 3500L)
        val rssi = rep.body.readU16LE(0)
        val noise = if (rep.body.size > 2) rep.body[2].toInt() and 0xFF else 0
        val glitch = if (rep.body.size > 3) rep.body[3].toInt() and 0xFF else 0
        var aDbm: Int? = null
        var bDbm: Int? = null
        if (rep.body.size >= 8) {
            val a = rep.body.readS16LE(4)
            val b = rep.body.readS16LE(6)
            radioInApp = a == -201 && b == -201
            if (a in -189..19) aDbm = a
            if (b in -189..19) bDbm = b
        }
        return RssiReading(rssi, noise, glitch, aDbm, bDbm)
    }

    suspend fun readBatteryRaw(): Int {
        val rep = sendCommand(K10Protocol.makeReadBattery(), K10Protocol.REP_READ_BATTERY, 3500L)
        return rep.body.readU16LE(0)
    }

    suspend fun readFlash(address: Long, length: Int, onProgress: ((Float) -> Unit)? = null): ByteArray {
        val out = ByteArrayOutputStream(length)
        var offset = 0
        while (offset < length) {
            val chunk = min(K10Protocol.MAX_FLASH_CHUNK, length - offset)
            val addr = address + offset
            val req = K10Protocol.makeReadFlash(addr, chunk, sessionId)
            var block: ByteArray? = null
            for (attempt in 0 until 3) {
                try {
                    val rep = sendCommand(req, K10Protocol.REP_READ_FLASH, 2500L)
                    if (rep.body.size >= 8 + chunk && rep.body.readU32LE(0) == addr) {
                        block = rep.body.copyOfRange(8, 8 + chunk)
                        break
                    }
                } catch (_: Exception) {
                    delay(80L)
                }
            }
            if (block == null) throw IllegalStateException("Read flash 0x${addr.toString(16)} failed")
            out.write(block)
            offset += chunk
            onProgress?.invoke(offset.toFloat() / length.toFloat())
        }
        return out.toByteArray()
    }

    suspend fun writeFlash(address: Long, data: ByteArray, allowCalibration: Boolean = false, onProgress: ((Float) -> Unit)? = null) {
        val end = address + data.size
        if ((!allowCalibration && address < 0x021000L && end > 0x020000L) ||
            (address < 0x0A6000L && end > 0x0A0000L) ||
            (end > K10Protocol.MAX_FLASH_ADDR && !(address >= 0x300000L && end <= 0x340000L))   // the upper half: the firmware takes some blocks
        ) {
            throw SecurityException("Protected flash region 0x${address.toString(16)}")
        }
        var offset = 0
        while (offset < data.size) {
            val chunk = min(K10Protocol.MAX_FLASH_CHUNK, data.size - offset)
            val addr = address + offset
            val slice = data.copyOfRange(offset, offset + chunk)
            val req = K10Protocol.makeWriteFlash(addr, slice, 0, sessionId)
            var ok = false
            for (attempt in 0 until 3) {
                try {
                    val rep = sendCommand(req, K10Protocol.REP_WRITE_FLASH, 3000L)
                    if (rep.body.size >= 4 && rep.body.readU32LE(0) == addr) {
                        ok = true
                        break
                    }
                } catch (_: Exception) {
                    delay(80L)
                }
            }
            if (!ok) throw IllegalStateException("Write flash 0x${addr.toString(16)} failed")
            offset += chunk
            onProgress?.invoke(offset.toFloat() / data.size.toFloat())
        }
    }

    suspend fun liveTune(
        rxHz: Long,
        txHz: Long = 0L,
        txCtcssTenths: Int = 0xFFFF,
        rxCtcssTenths: Int = 0xFFFF,
        noAck: Boolean = false,
        vfo: Int = 0xFF,
        modulation: Int = 0xFF,
        bandwidth: Int = 0xFF,
        squelch: Int? = null
    ) {
        val frame = K10Protocol.makeLiveTune(rxHz, txHz, txCtcssTenths, rxCtcssTenths, noAck, vfo, modulation, bandwidth, squelch)
        if (noAck) {
            cmdMutex.withLock {
                if (!_state.value.isConnected) throw IllegalStateException("Not connected")
                writeRaw(frame)
            }
            return
        }
        val rep = sendCommand(frame, K10Protocol.REP_LIVE_TUNE, 2500L)
        val st = if (rep.body.isNotEmpty()) rep.body[0].toInt() and 0xFF else 0
        if (st != 0) throw IllegalStateException("Live tune rejected (status=$st)")
    }

    // MARK: - Si4732 (0x07D6) and storage (firmware 2.0)

    private suspend fun si(body: ByteArray, timeoutMs: Long): ByteArray =
        sendCommand(K10Protocol.packFrame(0x07D6, body), 0x07D7, timeoutMs).body

    suspend fun siQuery(): SiStatus = (SiStatus.decode(si(SiProtocol.QUERY, 3000L)) ?: throw IllegalStateException("0x07D7")).also { swOpen = it.active }
    suspend fun siStop(): SiStatus = (SiStatus.decode(si(SiProtocol.STOP, 3000L)) ?: throw IllegalStateException("0x07D7")).also { swOpen = it.active }
    suspend fun siTune(mode: SiMode, hz: Long, bfo: Int, bw: Int, agc: Int, volume: Int, flags: Int): SiStatus =
        (SiStatus.decode(si(SiProtocol.tune(mode, hz, bfo, bw, agc, volume, flags), if (mode.isSsb) 14_000L else 5000L))
            ?: throw IllegalStateException("0x07D7")).also { swOpen = it.active }
    /** null: the radio's firmware or its app SW Radio is too old. */
    suspend fun siScan(mode: SiMode, startHz: Long, stepKHz: Int, count: Int): List<SiProtocol.Point>? =
        SiProtocol.points(si(SiProtocol.scan(mode, startHz, stepKHz, count), 9000L), startHz, stepKHz)

    override val session: Long get() = sessionId
    override val isUp: Boolean get() = _state.value.isConnected
    override suspend fun ask(id: Int, body: ByteArray, timeoutMs: Long): ByteArray {
        refuseIfSwOpen()
        return sendCommand(K10Protocol.packFrame(id, body), id + 1, timeoutMs).body
    }

    /** SW Radio open: the sound goes on, but apps, slots and station data get no answer. Not known yet just after connecting. */
    @Volatile private var swOpen: Boolean? = null
    private suspend fun refuseIfSwOpen() {
        if (swOpen == null) try { siQuery() } catch (e: TimeoutCancellationException) { swOpen = false } catch (e: CancellationException) { throw e } catch (_: Exception) { swOpen = false }
        if (swOpen != true) return
        if (!hasRecentAudioTraffic) try { if (!siQuery().active) return } catch (e: TimeoutCancellationException) { } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        throw StorageException(StorageException.Kind.IN_APP)
    }

    suspend fun reloadConfig() {
        sendCommand(K10Protocol.makeReloadConfig(), K10Protocol.REP_RELOAD_CFG, 3000L)
        log("Hot-reloaded radio settings & channels (0x07D2)")
    }

    /** Sat on the radio takes the CTCSS from the pass (firmware 1.3.8, 2.0); older ones need it with a tuning. */
    @Volatile var satTakesTone = false
        private set

    suspend fun sendSatPage(frame: ByteArray) {
        try {
            val rep = sendCommand(frame, K10Protocol.REP_SAT_PAGE, 2500L)
            satTakesTone = rep.body.size > 1 && (rep.body[1].toInt() and 1) != 0
        } catch (_: Exception) {
            // Older firmware without M60 satellite page silently ignores 0x07D4
        }
    }

    /**
     * Receive audio on. Firmware 1.3.7 has its own command for it (op 3, IND_LINEAR frames); older
     * firmware takes that for a question and answers "off": then as before (op 1, IND_ADPCM frames).
     * [four]: the user wants op 1, 4 bit at 8 kHz.
     */
    suspend fun startAudio(four: Boolean): K10AudioReply {
        val rep = audio(if (four) 1 else 3)
        return if (rep.status == 3 || rep.status == 0 && !rep.on) audio(if (four) 3 else 1) else rep
    }

    /** 0x07E0: 0 off, 3 / 1 on (startAudio), anything else only asks. */
    suspend fun audio(op: Int): K10AudioReply {
        val start = op == 1 || op == 3
        if (start) audioOn = true
        try {
            val rep = sendCommand(K10Protocol.makeAudioCommand(op), K10Protocol.REP_AUDIO, 3000L)
            val parsed = K10AudioReply.decode(rep.body) ?: throw IllegalStateException("Invalid 0x07E1 reply")
            if (start || op == 0) {
                audioOn = start && parsed.status == 0 && parsed.on
                log("Audio ${if (start) "ON" else "OFF"} (op $op), status=${parsed.status}, hooked=${parsed.hooked}")
            }
            return parsed
        } catch (e: Exception) {
            if (start) audioOn = false
            throw e
        }
    }


    /** A frame for the radio to send; an empty one only asks what became of the last. */
    suspend fun aprsFrame(ax25: ByteArray = ByteArray(0)): AprsTx.Reply {
        val rep = sendCommand(K10Protocol.makeSendAprs(ax25), K10Protocol.REP_SEND_APRS, if (ax25.isEmpty()) 1500L else 4000L)
        val r = AprsTx.Reply.decode(rep.body) ?: throw IllegalStateException("0x02DE")
        if (ax25.isNotEmpty()) log("APRS frame to the radio (${ax25.size} B): code ${r.code}")
        return r
    }

    suspend fun readAprsConfig(): K10AprsConfig {
        val rep = sendCommand(K10Protocol.makeReadAprsConfig(), K10Protocol.REP_APRS_CFG, 3000L)
        return K10AprsConfig.decodePorted(rep.body)
    }

    suspend fun writeAprsConfig(cfg: K10AprsConfig) {
        sendCommand(K10Protocol.makeWriteAprsConfig(cfg.encodePorted(), sessionId), K10Protocol.REP_APRS_CFG, 3500L)
        log("Saved APRS config (0x07A0)")
    }

    suspend fun rebootRadio() {
        cmdMutex.withLock {
            if (!_state.value.isConnected) throw IllegalStateException("Not connected")
            writeRaw(K10Protocol.makeReboot())
        }
        log("Sent reboot command (0x05DD)")
    }

    companion object {
        private const val KEY_AUTO_RECONNECT = "auto_reconnect"
        private const val KEY_LAST_ADDR = "last_addr"
        private const val KEY_LAST_NAME = "last_name"
    }
}
