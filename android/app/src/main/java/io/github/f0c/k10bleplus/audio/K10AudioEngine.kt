package io.github.f0c.k10bleplus.audio

import android.content.Context
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.SystemClock
import io.github.f0c.k10bleplus.protocol.K10Picture
import io.github.f0c.k10bleplus.protocol.K10Protocol
import io.github.f0c.k10bleplus.protocol.readS16LE
import io.github.f0c.k10bleplus.protocol.readU16LE
import io.github.f0c.k10bleplus.protocol.readU32LE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class K10AudioStatus(
    val open: Boolean,
    val mod: Int,
    val dbm: Int,
    val freq10Hz: Long,
    val dropped: Int
) {
    val modName: String get() = when (mod) { 0 -> "FM"; 1 -> "AM"; 2 -> "USB"; else -> "MOD$mod" }
    val mhzText: String get() {
        var s = String.format(Locale.US, "%.5f", freq10Hz / 100_000.0)
        while (s.endsWith("0") && s.length - s.indexOf('.') > 4) s = s.dropLast(1)
        return s
    }
    val label: String get() = "$modName-$mhzText"

    companion object {
        fun decode(b: ByteArray): K10AudioStatus? {
            if (b.size < 12) return null
            val w0 = b.readU16LE(0)
            return K10AudioStatus(
                open = (w0 and 1) != 0,
                mod = (w0 ushr 8) and 0xFF,
                dbm = b.readS16LE(2),
                freq10Hz = b.readU32LE(4),
                dropped = b.readU16LE(10)
            )
        }
    }
}

data class AudioRecording(
    val file: File,
    val title: String,
    val dateMs: Long,
    val durationSec: Double,
    val info: RecordingInfo
)

data class ActiveSatelliteTag(
    val name: String,
    val freq10Hz: Long
)

sealed class AudioStreamState {
    data object Off : AudioStreamState()
    data object Waiting : AudioStreamState()
    data object Starting : AudioStreamState()
    data object On : AudioStreamState()
    data class Failed(val message: String) : AudioStreamState()
}

/** 6600.7 -> 8000.8 Hz, 40 / 33 exactly: 32 taps a phase (Kaiser, 3.3 kHz), one call after the other without a seam. */
class Upsampler {
    private var tail = ShortArray(TAPS - 1)
    private var pos = 0                     // of the next output, in 1/40 of an input sample

    fun reset() {
        tail = ShortArray(TAPS - 1)
        pos = 0
    }

    fun run(x: ShortArray): ShortArray {
        val s = tail + x
        val end = x.size * 40
        val out = ShortArray(if (pos < end) (end - pos + 32) / 33 else 0)
        for (m in out.indices) {
            val h = BANK[pos % 40]
            val newest = pos / 40 + TAPS - 1
            var v = 0f
            for (t in 0 until TAPS) v += h[t] * s[newest - t]
            out[m] = v.roundToInt().coerceIn(-32768, 32767).toShort()
            pos += 33
        }
        pos -= end
        tail = s.copyOfRange(s.size - TAPS + 1, s.size)
        return out
    }

    companion object {
        private const val TAPS = 32
        private val BANK: Array<FloatArray> = run {
            fun i0(x: Double): Double {
                var sum = 1.0
                var term = 1.0
                for (k in 1 until 30) {
                    term *= (x / 2 / k) * (x / 2 / k)
                    sum += term
                }
                return sum
            }
            val mid = (40 * TAPS - 1) / 2.0
            val h = DoubleArray(40 * TAPS) { i ->
                val t = (i - mid) / 40
                val r = (i - mid) / mid
                sin(PI * t) / (PI * t) * i0(6 * sqrt(1 - r * r))         // t is never 0: an even number of taps
            }
            Array(40) { p ->
                val sum = (0 until TAPS).sumOf { h[p + 40 * it] }
                FloatArray(TAPS) { (h[p + 40 * it] / sum).toFloat() }
            }
        }
    }
}

/**
 * Lost frames: the wave of before goes on, period by period, and fades out within 60 ms; the rest is silence.
 * The length stays, SSTV needs its timing.
 */
fun conceal(heard: ShortArray, count: Int, rate: Double = 8000.8): ShortArray {
    val out = ShortArray(count)
    val n = heard.size
    val long = (rate / 60).toInt()
    val short = (rate / 400).toInt()
    if (n - long <= short || heard.none { abs(it.toInt()) > 100 }) return out
    var best = long
    var most = Double.NEGATIVE_INFINITY
    for (lag in short..long) {
        var xy = 0.0
        var yy = 1.0
        for (i in long until n) { val a = heard[i].toDouble(); val b = heard[i - lag].toDouble(); xy += a * b; yy += b * b }
        val r = xy / sqrt(yy)
        if (r > most) { most = r; best = lag }
    }
    val fade = minOf(count, (0.06 * rate).toInt())
    for (i in 0 until fade) out[i] = (heard[n - best + i % best] * (1 - i.toDouble() / fade)).toInt().toShort()
    return out
}

/**
 * Decodes the radio's audio frames (0x07E9, 248 samples of 5 bit @ 6600.7 Hz, from firmware 1.3.7;
 * 0x07E6, 320 samples of IMA ADPCM @ 8000.8 Hz, before it) and legacy 12-bit frames. All of it goes on at 8000.8 Hz:
 * plays live via AudioTrack, records squelch-gated WAV files, and runs live + offline SSTV decoding.
 */
class K10AudioEngine(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recordingsDir = File(context.filesDir, "recordings").apply { mkdirs() }
    private val picturesDir = File(context.filesDir, "sstv").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("k10_audio_prefs", Context.MODE_PRIVATE)

    private val _streamState = MutableStateFlow<AudioStreamState>(AudioStreamState.Off)
    val streamState: StateFlow<AudioStreamState> = _streamState.asStateFlow()

    private val _wanted = MutableStateFlow(prefs.getBoolean("wanted", false))
    val wanted: StateFlow<Boolean> = _wanted.asStateFlow()

    private val _monitor = MutableStateFlow(prefs.getBoolean("monitor", false))
    val monitor: StateFlow<Boolean> = _monitor.asStateFlow()

    private val _record = MutableStateFlow(prefs.getBoolean("record", true))
    val record: StateFlow<Boolean> = _record.asStateFlow()

    private val _sstv = MutableStateFlow(prefs.getBoolean("sstv", true))
    val sstv: StateFlow<Boolean> = _sstv.asStateFlow()

    private val _boost = MutableStateFlow(prefs.getBoolean("boost", false))
    val boost: StateFlow<Boolean> = _boost.asStateFlow()

    private val _fourBit = MutableStateFlow(prefs.getBoolean("four_bit", false))
    /** Receive audio as 4 bit at 8 kHz (higher pitch comes through, more noise) and not 5 bit at 6.6 kHz. */
    val fourBit: StateFlow<Boolean> = _fourBit.asStateFlow()

    private val _isBoosting = MutableStateFlow(false)
    val isBoosting: StateFlow<Boolean> = _isBoosting.asStateFlow()

    private val _hooked = MutableStateFlow<Boolean?>(null)
    val hooked: StateFlow<Boolean?> = _hooked.asStateFlow()

    private val _status = MutableStateFlow<K10AudioStatus?>(null)
    val status: StateFlow<K10AudioStatus?> = _status.asStateFlow()

    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    private val _recSeconds = MutableStateFlow<Double?>(null)
    val recSeconds: StateFlow<Double?> = _recSeconds.asStateFlow()

    private val _framesReceived = MutableStateFlow(0L)
    val framesReceived: StateFlow<Long> = _framesReceived.asStateFlow()

    private val _framesLost = MutableStateFlow(0L)
    val framesLost: StateFlow<Long> = _framesLost.asStateFlow()

    private val _recordings = MutableStateFlow<List<AudioRecording>>(emptyList())
    val recordings: StateFlow<List<AudioRecording>> = _recordings.asStateFlow()

    private val _pictures = MutableStateFlow<List<File>>(emptyList())
    val pictures: StateFlow<List<File>> = _pictures.asStateFlow()

    private val _liveImage = MutableStateFlow<Bitmap?>(null)
    val liveImage: StateFlow<Bitmap?> = _liveImage.asStateFlow()

    private val _liveInfo = MutableStateFlow("")
    val liveInfo: StateFlow<String> = _liveInfo.asStateFlow()

    private val _decodingPath = MutableStateFlow<String?>(null)
    val decodingPath: StateFlow<String?> = _decodingPath.asStateFlow()

    private val _sstvNotice = MutableStateFlow<String?>(null)
    val sstvNotice: StateFlow<String?> = _sstvNotice.asStateFlow()

    private val _playingPath = MutableStateFlow<String?>(null)
    val playingPath: StateFlow<String?> = _playingPath.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _playbackTimeSec = MutableStateFlow(0.0)
    val playbackTimeSec: StateFlow<Double> = _playbackTimeSec.asStateFlow()

    private val _playbackDurationSec = MutableStateFlow(0.0)
    val playbackDurationSec: StateFlow<Double> = _playbackDurationSec.asStateFlow()

    @Volatile var activeSatellite: ActiveSatelliteTag? = null
    /** Where the phone is, for the recordings; null: not known. */
    var place: (() -> Pair<Double, Double>?)? = null
    private var peakDbm: Int? = null
    private val extras = HashMap(RecordingInfo.load(recordingsDir))        // locked by itself
    var onStatusCallback: (() -> Unit)? = null

    private var audioTrack: AudioTrack? = null
    private var mediaPlayer: MediaPlayer? = null
    private var playbackTickerJob: Job? = null

    private var lastSeq: Int? = null
    private var lastCmd = 0
    private var lastHeard = ShortArray(0)   // the last 50 ms, to bridge lost frames
    private val upsampler = Upsampler()
    private var wavWriter: WavWriter? = null
    private var recStartMs: Long = 0L
    private var recLastAudioUptimeMs: Long = 0L
    private var recLabel: String = "REC"
    private var lastHeardMhz: String? = null
    private var lastHeardSat: String? = null
    private var pendingSilence = 0          // samples owed to the recording, written once audio follows
    private var clockMs = 0.0               // uptime up to which the audio has been delivered

    /**
     * One queue and one reader: the decoder needs the samples in order. It normally holds a frame
     * or two; a decoder a minute (1500 frames) behind loses audio rather than use up the memory.
     */
    private val sstvQueue = Channel<ShortArray>(1500)

    private val sstvLock = Any()
    private var liveSstvDecoder: SstvDecoder? = null
    private var lastLiveLines = -1

    init {
        recoverInterruptedRecording()
        reloadRecordings()
        reloadPictures()
        if (_sstv.value) initLiveSstvDecoder()
        scope.launch(Dispatchers.Default) {
            for (s in sstvQueue) synchronized(sstvLock) { liveSstvDecoder?.feed(s) }
        }
        scope.launch {
            while (isActive) {
                delay(400L)
                idleTick(SystemClock.uptimeMillis())
            }
        }
    }

    private fun recoverInterruptedRecording() {
        val tmp = File(recordingsDir, ".recording.wav")
        if (tmp.exists() && tmp.length() > 44L) {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(tmp.lastModified()))
            tmp.renameTo(uniqueFile(recordingsDir, "REC_$stamp", ".wav"))
        } else if (tmp.exists()) {
            tmp.delete()
        }
    }

    private fun initLiveSstvDecoder() {
        synchronized(sstvLock) {
            val modes = if (activeSatellite != null) SstvMode.satellite else SstvMode.all
            val d = SstvDecoder(SAMPLE_RATE, modes)
            d.onUpdate = { img ->
                if (img.lines != lastLiveLines) {
                    lastLiveLines = img.lines
                    _liveImage.value = toBitmap(img)
                    _liveInfo.value = "${img.mode.name} · ${img.lines}/${img.mode.height}"
                }
            }
            d.onFinish = { img ->
                lastLiveLines = -1
                _liveImage.value = null
                _liveInfo.value = ""
                saveSstvImage(img, Date(), lastHeardMhz, lastHeardSat)
            }
            liveSstvDecoder = d
        }
    }

    fun clearSstvNotice() { _sstvNotice.value = null }

    fun setWanted(on: Boolean) {
        _wanted.value = on
        prefs.edit().putBoolean("wanted", on).apply()
    }

    fun setStreamState(st: AudioStreamState) { _streamState.value = st }
    fun setBoosting(b: Boolean) { _isBoosting.value = b }
    fun setHooked(h: Boolean?) { _hooked.value = h }

    fun setMonitor(on: Boolean) {
        _monitor.value = on
        prefs.edit().putBoolean("monitor", on).apply()
        if (!on) releaseAudioTrack()
    }

    fun setRecord(on: Boolean) {
        _record.value = on
        prefs.edit().putBoolean("record", on).apply()
        if (!on) finishRecording()
    }

    fun setSstv(on: Boolean) {
        _sstv.value = on
        prefs.edit().putBoolean("sstv", on).apply()
        synchronized(sstvLock) {
            if (on) {
                if (liveSstvDecoder == null) initLiveSstvDecoder()
            } else {
                liveSstvDecoder?.finish()
                liveSstvDecoder = null
                lastLiveLines = -1
                _liveImage.value = null
                _liveInfo.value = ""
            }
        }
    }

    fun setFourBit(on: Boolean) {
        _fourBit.value = on
        prefs.edit().putBoolean("four_bit", on).apply()
    }

    fun setBoost(on: Boolean) {
        _boost.value = on
        prefs.edit().putBoolean("boost", on).apply()
    }

    fun onStatusPacket(body: ByteArray) {
        val st = K10AudioStatus.decode(body) ?: return
        _status.value = st
        if (st.open) {
            // not below 0: shortwave, that is no dBm
            if (st.dbm < 0) peakDbm = max(peakDbm ?: -999, st.dbm)
            val sat = activeSatellite
            if (sat != null && abs(st.freq10Hz - sat.freq10Hz) < 2000L) {
                val nomMhz = formatFreq10Hz(sat.freq10Hz)
                recLabel = "${st.modName}-${nomMhz}_${sat.name}"
                lastHeardMhz = nomMhz
                lastHeardSat = sat.name
            } else {
                recLabel = st.label
                lastHeardMhz = st.mhzText
                lastHeardSat = null
            }
        } else {
            _level.value = 0f
        }
        onStatusCallback?.invoke()
    }

    @Synchronized
    fun onRadioFrame(cmd: Int, body: ByteArray, arrivedAtMs: Long) {
        val linear = cmd == K10Protocol.IND_LINEAR
        val (seq, gap, coded) = (if (linear) decodeLinear(body) else decodeAdpcm(body)) ?: return
        if (cmd != lastCmd) { lastCmd = cmd; lastSeq = null }        // another firmware: its own count
        val frameMs = if (linear) LINEAR_FRAME_MS else FRAME_MS
        var missedSamples = 0
        if (lastSeq == null) {
            clockMs = (arrivedAtMs - frameMs).toDouble()
            upsampler.reset()
        } else if (gap) {                   // the squelch was closed or the radio left frames out
            missedSamples = silenceUpTo(arrivedAtMs - frameMs)
            upsampler.reset()
        } else {
            val miss = (seq - lastSeq!! - 1) and 0xFF
            if (miss in 1..24) {
                _framesLost.value += miss
                missedSamples = if (linear) upsampler.run(ShortArray(miss * LINEAR_SAMPLES)).size else miss * ADPCM_SAMPLES
            } else if (miss > 24) {
                missedSamples = silenceUpTo(arrivedAtMs - frameMs)
                upsampler.reset()
            }
        }
        var samples = if (linear) upsampler.run(coded) else coded
        if (missedSamples > 0 && lastSeq != null && !gap) {      // frames lost in a row: on with the wave, not a click
            samples = conceal(lastHeard, missedSamples) + samples
            missedSamples = 0
        }
        lastHeard = if (samples.size >= HEARD) samples.copyOfRange(samples.size - HEARD, samples.size) else samples
        lastSeq = seq
        _framesReceived.value += 1
        clockMs += (missedSamples + samples.size) * 1000.0 / SAMPLE_RATE
        if (abs(arrivedAtMs - clockMs) > 1000.0) clockMs = arrivedAtMs.toDouble()
        processPcm(samples, arrivedAtMs, missedSamples)
    }

    /** Samples of silence between the audio so far and [untilMs]; nothing after a long pause. */
    private fun silenceUpTo(untilMs: Long): Int {
        val ms = untilMs - clockMs
        return if (ms in 1.0..60_000.0) (ms * SAMPLE_RATE / 1000.0).toInt() else 0
    }

    /** No audio arrives while the squelch is closed: the picture and the recording still go on. */
    @Synchronized
    private fun idleTick(now: Long) {
        if (lastSeq == null) return
        if (now - recLastAudioUptimeMs > 500L) _level.value = 0f
        val sstvActive = synchronized(sstvLock) { liveSstvDecoder?.current != null }
        // Frames may be late by some 100 ms: only what is a second old is surely missing
        val n = silenceUpTo(now - 1000L)
        if (n > 0 && (sstvActive || wavWriter != null)) {
            if (_sstv.value) sstvQueue.trySend(ShortArray(n))
            pendingSilence += n
            clockMs = now - 1000.0
        }
        if (wavWriter != null && now - recLastAudioUptimeMs > 2000L && _status.value?.open != true && !sstvActive) {
            finishRecording()
        }
    }

    @Synchronized
    fun onLegacy12BitFrame(data: ByteArray, arrivedAtMs: Long) {
        val samples = decodeLegacy12Bit(data) ?: return
        _framesReceived.value += 1
        clockMs = arrivedAtMs.toDouble()
        if (lastSeq == null) lastSeq = 0
        processPcm(samples, arrivedAtMs, 0)
    }

    private fun processPcm(samples: ShortArray, arrivedAtMs: Long, missedSilenceSamples: Int) {
        var sumSq = 0.0
        for (s in samples) {
            val f = s / 32768.0
            sumSq += f * f
        }
        _level.value = sqrt(sumSq / samples.size).toFloat()

        if (_monitor.value) {
            ensureAudioTrack().write(samples, 0, samples.size, AudioTrack.WRITE_NON_BLOCKING)
        }

        recLastAudioUptimeMs = arrivedAtMs
        if (_record.value) {
            val running = wavWriter != null
            if (wavWriter == null) {
                val tmp = File(recordingsDir, ".recording.wav")
                wavWriter = WavWriter(tmp)
                recStartMs = System.currentTimeMillis()
                peakDbm = _status.value?.takeIf { it.open && it.dbm < 0 }?.dbm
            }
            val silence = pendingSilence + missedSilenceSamples
            if (running && silence > 0) wavWriter?.append(ShortArray(silence))
            wavWriter?.append(samples)
            _recSeconds.value = (wavWriter?.sampleCount ?: 0) / SAMPLE_RATE
        }

        pendingSilence = 0

        if (_sstv.value) {
            if (missedSilenceSamples > 0) sstvQueue.trySend(ShortArray(missedSilenceSamples))
            sstvQueue.trySend(samples)
        }
    }

    @Synchronized
    fun finishRecording() {
        val w = wavWriter ?: return
        wavWriter = null
        pendingSilence = 0
        _recSeconds.value = null
        val samples = w.sampleCount
        w.close()
        val duration = samples / SAMPLE_RATE
        if (duration < 0.2) {
            w.file.delete()
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(recStartMs))
        val safeLabel = recLabel.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val dest = uniqueFile(recordingsDir, "${safeLabel}_$stamp", ".wav")
        w.file.renameTo(dest)
        val at = place?.invoke()
        setExtra(dest, RecordingInfo.Extra(dbm = peakDbm, lat = at?.first, lon = at?.second))
    }

    @Synchronized
    fun resetSession() {
        lastSeq = null
        while (sstvQueue.tryReceive().isSuccess) { /* old audio is not for the new decoder */ }
        _level.value = 0f
        finishRecording()
        synchronized(sstvLock) {
            liveSstvDecoder?.finish()
            if (_sstv.value) initLiveSstvDecoder() else liveSstvDecoder = null
            lastLiveLines = -1
            _liveImage.value = null
            _liveInfo.value = ""
        }
        releaseAudioTrack()
    }

    // MARK: - Offline SSTV Decode from Recording

    fun decodeSstvFromRecording(rec: AudioRecording, onDone: (Int) -> Unit = {}) {
        if (_decodingPath.value != null) return
        _decodingPath.value = rec.file.absolutePath
        scope.launch(Dispatchers.Default) {
            val found = ArrayList<SstvImage>()
            try {
                val pcm = readWavPcm(rec.file)
                if (pcm != null && pcm.isNotEmpty()) {
                    val d = SstvDecoder(SAMPLE_RATE, SstvMode.all)
                    d.onFinish = { found.add(it) }
                    var i = 0
                    while (i < pcm.size) {
                        val end = min(i + 8000, pcm.size)
                        d.feed(pcm.copyOfRange(i, end))
                        i = end
                    }
                    d.finish()
                }
                val baseName = rec.file.nameWithoutExtension
                val parts = baseName.split("_")
                val freqPart = parts.firstOrNull()?.substringAfter('-', "")?.ifEmpty { null }
                val satPart = if (parts.size > 2) parts[1] else null
                for (img in found) {
                    val atDate = Date(rec.dateMs + (img.heardEndSample / SAMPLE_RATE * 1000.0).toLong())
                    saveSstvImage(img, atDate, freqPart, satPart)
                }
            } finally {
                _decodingPath.value = null
                onDone(found.size)
            }
        }
    }

    private fun saveSstvImage(img: SstvImage, at: Date, freq: String?, sat: String?) {
        val bmp = toBitmap(img) ?: return
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(at)
        val parts = mutableListOf("SSTV", img.mode.name.replace(" ", ""))
        if (!freq.isNullOrBlank()) parts.add(freq)
        if (!sat.isNullOrBlank()) parts.add(sat)
        parts.add(stamp)
        val dest = uniqueFile(picturesDir, parts.joinToString("_"), ".png")
        try {
            FileOutputStream(dest).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
            reloadPictures()
            reloadRecordings()                      // the recording has a picture now
        } catch (_: Exception) {
        }
    }

    /** One fetched from the radio. */
    fun addPicture(p: K10Picture, data: ByteArray) {
        val bmp = Bitmap.createBitmap(K10Picture.toPixels(data, p.lines, p.got), K10Picture.WIDTH, p.lines, Bitmap.Config.ARGB_8888)
        val dest = if (p.utc > 0) File(picturesDir, p.fileName + ".png")
        else uniqueFile(picturesDir, p.fileName + "_" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()), ".png")
        FileOutputStream(dest).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        if (p.utc > 0) dest.setLastModified(p.utc * 1000)
        reloadPictures()
    }

    fun setExtra(file: File, x: RecordingInfo.Extra) {
        synchronized(extras) { extras[file.name] = x; RecordingInfo.save(extras, recordingsDir) }
        reloadRecordings()
    }

    fun reloadRecordings() {
        // the picture is complete within the recording, or just after it
        val shots = (picturesDir.list() ?: emptyArray()).filter { it.endsWith(".png") }.mapNotNull { RecordingInfo.stamp(it) }
        val list = recordingsDir.listFiles { f -> f.isFile && f.name.endsWith(".wav") && !f.name.startsWith(".") }
            ?.map { f ->
                val dataBytes = max(0L, f.length() - 44L)
                val sec = dataBytes / (2.0 * WAV_RATE)
                val parts = f.nameWithoutExtension.split("_")
                val first = parts.firstOrNull() ?: f.nameWithoutExtension
                val title = if (parts.size > 2) "${parts[1]} · ${first.replace('-', ' ')} MHz"
                else if (first.contains('-')) "${first.replace('-', ' ')} MHz"
                else first
                // the name has the beginning, the file's own time is its end
                val at = RecordingInfo.stamp(f.name) ?: (f.lastModified() - (sec * 1000).toLong())
                val x = synchronized(extras) { extras[f.name] } ?: RecordingInfo.Extra()
                AudioRecording(f, title, at, sec, RecordingInfo(f.name, at, sec, shots.any { it in at..at + (sec * 1000).toLong() + 15_000 }, x))
            }?.sortedByDescending { it.dateMs } ?: emptyList()
        _recordings.value = list
    }

    fun reloadPictures() {
        val list = picturesDir.listFiles { f -> f.isFile && f.name.endsWith(".png") && !f.name.startsWith(".") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        _pictures.value = list
    }

    fun deleteRecording(file: File) {
        if (_playingPath.value == file.absolutePath) stopPlaying()
        file.delete()
        synchronized(extras) { extras.remove(file.name); RecordingInfo.save(extras, recordingsDir) }
        reloadRecordings()
    }

    fun deleteAllRecordings() {
        stopPlaying()
        recordingsDir.listFiles { f -> f.isFile && f.name.endsWith(".wav") && !f.name.startsWith(".") }?.forEach { it.delete() }
        synchronized(extras) { extras.clear(); RecordingInfo.save(extras, recordingsDir) }
        reloadRecordings()
    }

    fun deletePicture(file: File) {
        file.delete()
        reloadPictures()
        reloadRecordings()
    }

    fun deleteAllPictures() {
        picturesDir.listFiles { f -> f.isFile && f.name.endsWith(".png") }?.forEach { it.delete() }
        reloadPictures()
        reloadRecordings()
    }

    // MARK: - Playback

    fun togglePlay(rec: AudioRecording) {
        if (_playingPath.value == rec.file.absolutePath && mediaPlayer != null) {
            val mp = mediaPlayer!!
            if (mp.isPlaying) {
                mp.pause()
                _isPlaying.value = false
            } else {
                mp.start()
                _isPlaying.value = true
            }
            return
        }
        stopPlaying()
        try {
            val mp = MediaPlayer().apply {
                setDataSource(rec.file.absolutePath)
                prepare()
                setOnCompletionListener {
                    _isPlaying.value = false
                    _playbackTimeSec.value = 0.0
                }
                start()
            }
            mediaPlayer = mp
            _playingPath.value = rec.file.absolutePath
            _playbackDurationSec.value = max(0.1, mp.duration / 1000.0)
            _playbackTimeSec.value = 0.0
            _isPlaying.value = true
            playbackTickerJob?.cancel()
            playbackTickerJob = scope.launch {
                while (isActive && mediaPlayer != null) {
                    val p = mediaPlayer ?: break
                    if (p.isPlaying) {
                        _playbackTimeSec.value = p.currentPosition / 1000.0
                    }
                    delay(150L)
                }
            }
        } catch (_: Exception) {
            stopPlaying()
        }
    }

    fun seekPlayback(seconds: Double) {
        val mp = mediaPlayer ?: return
        mp.seekTo((seconds * 1000.0).toInt().coerceIn(0, mp.duration))
        _playbackTimeSec.value = seconds
    }

    fun stopPlaying() {
        playbackTickerJob?.cancel()
        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        _playingPath.value = null
        _isPlaying.value = false
        _playbackTimeSec.value = 0.0
    }

    private fun ensureAudioTrack(): AudioTrack {
        audioTrack?.let { if (it.state == AudioTrack.STATE_INITIALIZED) return it }
        val minBuf = AudioTrack.getMinBufferSize(
            WAV_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(WAV_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(max(minBuf, 4096))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track.play()
        audioTrack = track
        return track
    }

    @Synchronized
    private fun releaseAudioTrack() {
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        } catch (_: Exception) {
        }
        audioTrack = null
    }

    private fun uniqueFile(dir: File, base: String, ext: String): File {
        var f = File(dir, "$base$ext")
        var k = 2
        while (f.exists()) {
            f = File(dir, "$base-$k$ext")
            k++
        }
        return f
    }

    private fun formatFreq10Hz(freq10Hz: Long): String {
        var s = String.format(Locale.US, "%.5f", freq10Hz / 100_000.0)
        while (s.endsWith("0") && s.length - s.indexOf('.') > 4) s = s.dropLast(1)
        return s
    }

    private class WavWriter(val file: File) {
        private val raf = RandomAccessFile(file, "rw")
        var sampleCount: Int = 0
            private set
        private var sincePatch = 0

        init {
            raf.setLength(0)
            raf.write(buildHeader(0))
        }

        fun append(samples: ShortArray) {
            val bytes = ByteArray(samples.size * 2)
            for (i in samples.indices) {
                val s = samples[i].toInt()
                bytes[i * 2] = (s and 0xFF).toByte()
                bytes[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
            }
            raf.write(bytes)
            sampleCount += samples.size
            sincePatch += samples.size
            if (sincePatch >= WAV_RATE * 5) patch()
        }

        private fun patch() {
            sincePatch = 0
            val pos = raf.filePointer
            raf.seek(0)
            raf.write(buildHeader(sampleCount * 2))
            raf.seek(pos)
        }

        fun close() {
            try {
                patch()
                raf.close()
            } catch (_: Exception) {
            }
        }

        private fun buildHeader(dataBytes: Int): ByteArray {
            val h = ByteArray(44)
            fun str(off: Int, s: String) = s.forEachIndexed { i, c -> h[off + i] = c.code.toByte() }
            fun u32(off: Int, v: Int) {
                h[off] = (v and 0xFF).toByte()
                h[off + 1] = ((v ushr 8) and 0xFF).toByte()
                h[off + 2] = ((v ushr 16) and 0xFF).toByte()
                h[off + 3] = ((v ushr 24) and 0xFF).toByte()
            }
            fun u16(off: Int, v: Int) {
                h[off] = (v and 0xFF).toByte()
                h[off + 1] = ((v ushr 8) and 0xFF).toByte()
            }
            str(0, "RIFF"); u32(4, 36 + dataBytes); str(8, "WAVE")
            str(12, "fmt "); u32(16, 16); u16(20, 1); u16(22, 1)
            u32(24, WAV_RATE); u32(28, WAV_RATE * 2); u16(32, 2); u16(34, 16)
            str(36, "data"); u32(40, dataBytes)
            return h
        }
    }

    companion object {
        const val SAMPLE_RATE = 8000.8
        const val WAV_RATE = 8001
        const val ADPCM_SAMPLES = 320
        const val FRAME_MS = 40L
        private const val HEARD = 400
        const val LINEAR_SAMPLES = 248
        const val LINEAR_FRAME_MS = 38L

        fun toBitmap(img: SstvImage): Bitmap? {
            val w = img.mode.width
            val h = img.mode.height
            if (img.rgba.size < w * h * 4) return null
            val px = IntArray(w * h)
            var oi = 0
            for (i in px.indices) {
                val r = img.rgba[oi].toInt() and 0xFF
                val g = img.rgba[oi + 1].toInt() and 0xFF
                val b = img.rgba[oi + 2].toInt() and 0xFF
                val a = img.rgba[oi + 3].toInt() and 0xFF
                px[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
                oi += 4
            }
            return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        }

        fun readWavPcm(file: File): ShortArray? {
            return try {
                val bytes = file.readBytes()
                if (bytes.size <= 44) return null
                val count = (bytes.size - 44) / 2
                val out = ShortArray(count)
                for (i in 0 until count) {
                    val lo = bytes[44 + i * 2].toInt() and 0xFF
                    val hi = bytes[44 + i * 2 + 1].toInt()
                    out[i] = ((hi shl 8) or lo).toShort()
                }
                out
            } catch (_: Exception) {
                null
            }
        }

        private val IMA_INDEX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
        private val IMA_STEP = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
            50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230,
            253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963,
            1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327,
            3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487,
            12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
        )

        fun decodeAdpcm(b: ByteArray): Triple<Int, Boolean, ShortArray>? {
            if (b.size < 5 + ADPCM_SAMPLES / 2) return null
            var pred = b.readS16LE(2)
            var idx = min(b[4].toInt() and 0xFF, 88)
            val out = ShortArray(ADPCM_SAMPLES)
            for (i in 0 until ADPCM_SAMPLES) {
                val byteVal = b[5 + i / 2].toInt() and 0xFF
                val c = (byteVal ushr ((i and 1) * 4)) and 0x0F
                val step = IMA_STEP[idx]
                var diff = step ushr 3
                if ((c and 4) != 0) diff += step
                if ((c and 2) != 0) diff += step ushr 1
                if ((c and 1) != 0) diff += step ushr 2
                pred = (pred + if ((c and 8) != 0) -diff else diff).coerceIn(-32768, 32767)
                idx = (idx + IMA_INDEX[c and 7]).coerceIn(0, 88)
                out[i] = pred.toShort()
            }
            val seq = b[0].toInt() and 0xFF
            val gap = ((b[1].toInt() and 0xFF) and 1) != 0
            return Triple(seq, gap, out)
        }

        /** 0x07E9: seq, flags, 8 scales, then 5 bits a sample, the first in the lowest bits; a scale for each 31. */
        fun decodeLinear(b: ByteArray): Triple<Int, Boolean, ShortArray>? {
            if (b.size < 10 + LINEAR_SAMPLES * 5 / 8) return null
            val out = ShortArray(LINEAR_SAMPLES)
            var acc = 0
            var bits = 0
            var at = 10
            for (i in 0 until LINEAR_SAMPLES) {
                if (bits < 5) {
                    acc = acc or ((b[at++].toInt() and 0xFF) shl bits)
                    bits += 8
                }
                val scale = b[2 + i / 31].toInt() and 0xFF
                out[i] = ((((acc and 31) - 16) * 16 + 8) * scale).coerceIn(-32768, 32767).toShort()
                acc = acc ushr 5
                bits -= 5
            }
            return Triple(b[0].toInt() and 0xFF, (b[1].toInt() and 1) != 0, out)
        }

        fun decodeLegacy12Bit(d: ByteArray): ShortArray? {
            if (d.size != 182 || (d[0].toInt() and 0xFF) < 0xC0) return null
            val out = ShortArray(120)
            var idx = 0
            var i = 2
            while (i < 182) {
                val b0 = d[i].toInt() and 0xFF
                val b1 = d[i + 1].toInt() and 0xFF
                val b2 = d[i + 2].toInt() and 0xFF
                val x = b0 or ((b1 and 0x0F) shl 8)
                val y = (b1 ushr 4) or (b2 shl 4)
                out[idx++] = ((x - 2048) * 16).coerceIn(-32768, 32767).toShort()
                out[idx++] = ((y - 2048) * 16).coerceIn(-32768, 32767).toShort()
                i += 3
            }
            return out
        }
    }
}
