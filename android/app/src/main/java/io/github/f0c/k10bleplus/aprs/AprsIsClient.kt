package io.github.f0c.k10bleplus.aprs

import io.github.f0c.k10bleplus.protocol.AprsDirection
import io.github.f0c.k10bleplus.protocol.AprsPacket
import io.github.f0c.k10bleplus.protocol.Ax25Aprs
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
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale

enum class AprsIsState { OFF, CONNECTING, LOGGED }

class AprsIsClient {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(AprsIsState.OFF)
    val state: StateFlow<AprsIsState> = _state.asStateFlow()

    private val _verified = MutableStateFlow(false)
    val verified: StateFlow<Boolean> = _verified.asStateFlow()

    private val _activeHost = MutableStateFlow("rotate.aprs2.net")
    val activeHost: StateFlow<String> = _activeHost.asStateFlow()

    private val _rxCount = MutableStateFlow(0)
    val rxCount: StateFlow<Int> = _rxCount.asStateFlow()

    private val _gatedCount = MutableStateFlow(0)
    val gatedCount: StateFlow<Int> = _gatedCount.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    var onPacketReceived: ((AprsPacket) -> Unit)? = null

    /** Counts connect() / disconnect(): a session of an earlier one must not touch the state. */
    private val lock = Any()
    private var generation = 0
    private var socket: Socket? = null
    private var readerJob: Job? = null

    private inline fun ifCurrent(gen: Int, block: () -> Unit): Boolean = synchronized(lock) {
        if (gen != generation) return@synchronized false
        block()
        true
    }

    /** Connects, and connects again 10 s after a lost link until [disconnect]. */
    fun connect(
        host: String,
        callsign: String,
        lat: Double,
        lon: Double,
        radiusKm: Int,
        readOnly: Boolean = false
    ) {
        disconnect()
        val gen = synchronized(lock) { generation }
        val targetHost = if (host == "auto") "rotate.aprs2.net" else host
        _activeHost.value = targetHost
        _state.value = AprsIsState.CONNECTING
        _lastError.value = null

        val pass = if (readOnly) -1 else passcode(callsign)
        val filter = String.format(Locale.US, "r/%.3f/%.3f/%d", lat, lon, radiusKm)
        val login = "user $callsign pass $pass vers K10BlePlus-Android 1.0 filter $filter\r\n"

        readerJob = scope.launch {
            while (isActive) {
                var error = "Connection closed by the server"
                try {
                    session(gen, targetHost, login)
                } catch (e: Exception) {
                    error = e.message ?: "APRS-IS error"
                }
                val again = ifCurrent(gen) {
                    socket = null
                    _verified.value = false
                    _state.value = AprsIsState.CONNECTING
                    _lastError.value = error
                }
                if (!again) break
                delay(10_000L)
            }
        }
    }

    private fun session(gen: Int, host: String, login: String) {
        Socket().use { s ->
            if (!ifCurrent(gen) { socket = s }) return
            s.connect(InetSocketAddress(host, 14580), 8000)
            s.soTimeout = 60_000            // the server sends a comment line every 20 s
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
            s.getOutputStream().apply {
                write(login.toByteArray(StandardCharsets.UTF_8))
                flush()
            }
            if (!ifCurrent(gen) {
                    _lastError.value = null
                    _state.value = AprsIsState.LOGGED
                }
            ) return
            while (true) {
                val line = reader.readLine() ?: return
                if (line.startsWith("# logresp")) {
                    if (!ifCurrent(gen) { _verified.value = line.contains(" verified") }) return
                } else if (!line.startsWith("#") && line.isNotBlank()) {
                    val pkt = Ax25Aprs.parseTnc2Line(line, AprsDirection.NET) ?: continue
                    if (!ifCurrent(gen) { _rxCount.value += 1 }) return
                    onPacketReceived?.invoke(pkt)
                }
            }
        }
    }

    fun gateRfPacket(pkt: AprsPacket, gateCallsign: String) {
        if (_state.value != AprsIsState.LOGGED || !_verified.value) return
        val s = synchronized(lock) { socket } ?: return
        val line = buildGateLine(pkt, gateCallsign) ?: return
        scope.launch {
            try {
                val out: OutputStream = s.getOutputStream()
                synchronized(out) {
                    out.write(line)
                    out.flush()
                }
                _gatedCount.value += 1
            } catch (_: Exception) {
            }
        }
    }

    fun disconnect() {
        val old = synchronized(lock) {
            generation++
            _state.value = AprsIsState.OFF
            _verified.value = false
            socket.also { socket = null }
        }
        readerJob?.cancel()
        readerJob = null
        if (old != null) {
            scope.launch {                  // no network calls on the main thread
                try { old.close() } catch (_: Exception) { }
            }
        }
    }

    companion object {
        /** Standard APRS-IS hash passcode algorithm */
        fun passcode(callsign: String): Int {
            val base = callsign.uppercase(Locale.US).substringBefore('-').trim()
            var hash = 0x73e2
            var i = 0
            while (i < base.length) {
                hash = hash xor (base[i].code shl 8)
                if (i + 1 < base.length) hash = hash xor base[i + 1].code
                i += 2
            }
            return hash and 0x7FFF
        }

        private fun blocked(path: String): Boolean {
            val u = path.uppercase(Locale.US)
            return listOf("TCPIP", "TCPXX", "NOGATE", "RFONLY").any { u.contains(it) }
        }

        /**
         * The line an RX-only iGate sends (qAO), by the rules of aprs-is.net: nothing that came from
         * the Internet or asks not to be gated, no queries, third-party packets unwrapped. The
         * information field goes out byte for byte: Mic-E uses unprintable bytes.
         */
        fun buildGateLine(pkt: AprsPacket, gateCallsign: String): ByteArray? {
            var src = pkt.source
            var dst = pkt.destination
            var path = pkt.path
            var info = pkt.rawInfo?.toString(StandardCharsets.ISO_8859_1) ?: return null
            if (blocked(pkt.rfPath ?: path) || info.startsWith("?")) return null

            if (info.startsWith("}")) {
                val body = info.substring(1)
                val gt = body.indexOf('>')
                val colon = body.indexOf(':')
                if (gt <= 0 || colon <= gt) return null
                src = body.substring(0, gt)
                val header = body.substring(gt + 1, colon)
                dst = header.substringBefore(',')
                path = header.substringAfter(',', "")
                if (blocked(path)) return null
                info = body.substring(colon + 1)
            }
            val cut = info.indexOfFirst { it == '\r' || it == '\n' || it == '\u0000' }
            if (cut >= 0) info = info.substring(0, cut)
            if (src.isEmpty() || dst.isEmpty() || info.isEmpty()) return null

            val header = if (path.isEmpty()) "$src>$dst" else "$src>$dst,$path"
            val out = ByteArrayOutputStream()
            out.write("$header,qAO,$gateCallsign:".toByteArray(StandardCharsets.ISO_8859_1))
            out.write(info.toByteArray(StandardCharsets.ISO_8859_1))
            out.write(0x0D)
            out.write(0x0A)
            return out.toByteArray()
        }
    }
}
