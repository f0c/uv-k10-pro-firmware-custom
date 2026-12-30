package io.github.f0c.k10bleplus.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.f0c.k10bleplus.R
import io.github.f0c.k10bleplus.sat.AmateurSatellite
import io.github.f0c.k10bleplus.sat.ArProjector
import io.github.f0c.k10bleplus.sat.SatelliteEngine
import io.github.f0c.k10bleplus.sat.SatelliteLookAngle
import io.github.f0c.k10bleplus.sat.SatellitePass
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** The picture of the camera on the back in a TextureView, filling it, at whatever turn the screen has. */
private class BackCamera(private val c: Context, private val view: TextureView, private val turn: () -> Int, private val lens: (Float) -> Unit, private val failed: () -> Unit) : TextureView.SurfaceTextureListener {
    private val manager = c.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val main = Handler(Looper.getMainLooper())
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var surface: Surface? = null
    private var tall = true                         // the picture stands upright when the device is held its natural way
    private var size = Size(1280, 720)
    private var focalPart = 0.8f                    // focal length / the longer side of the picture
    private var on = false

    init { view.surfaceTextureListener = this }
    fun start() { on = true; if (view.isAvailable) open() }
    fun stop() { on = false; close() }
    private fun close() {
        try { session?.close() } catch (_: Exception) { }
        try { device?.close() } catch (_: Exception) { }
        surface?.release()
        session = null; device = null; surface = null
    }

    @SuppressLint("MissingPermission")
    private fun open() {
        if (!on || device != null || ContextCompat.checkSelfPermission(c, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        try {
            val id = manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK } ?: return failed()
            val k = manager.getCameraCharacteristics(id)
            k.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(SurfaceTexture::class.java)
                ?.filter { it.width <= 1920 && it.width * 9 == it.height * 16 }?.maxByOrNull { it.width }?.let { size = it }
            tall = (k.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90) % 180 != 0
            val mm = k.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val chip = k.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            if (mm != null && chip != null && chip.width > 0) focalPart = mm / chip.width       // 16:9 uses the whole width
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { if (!on) { d.close(); return }; device = d; run(d) }
                override fun onDisconnected(d: CameraDevice) { d.close(); if (device === d) device = null }
                override fun onError(d: CameraDevice, e: Int) { d.close(); if (device === d) device = null; failed() }
            }, main)
            shape()
        } catch (_: Exception) { failed() }
    }
    @Suppress("DEPRECATION")
    private fun run(d: CameraDevice) {
        try {
            val t = view.surfaceTexture ?: return
            t.setDefaultBufferSize(size.width, size.height)
            surface?.release()
            val s = Surface(t).also { surface = it }
            val q = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(s); set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) }
            d.createCaptureSession(listOf(s), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(x: CameraCaptureSession) { if (device !== d) return; session = x; try { x.setRepeatingRequest(q.build(), null, main) } catch (_: Exception) { failed() } }
                override fun onConfigureFailed(x: CameraCaptureSession) = failed()
            }, main)
        } catch (_: Exception) { failed() }
    }
    /** The view stretches the picture over itself: undo that, turn it with the screen, fill the view. */
    fun shape() {
        val w = view.width.toFloat(); val h = view.height.toFloat()
        if (w <= 0 || h <= 0) return
        val side = turn() == Surface.ROTATION_90 || turn() == Surface.ROTATION_270
        val wide = (if (tall) size.height else size.width).toFloat(); val high = (if (tall) size.width else size.height).toFloat()
        val across = if (side) high else wide
        val up = if (side) wide else high
        val fill = max(w / across, h / up)
        val m = Matrix()
        if (side) {
            val from = RectF(0f, 0f, w, h); val to = RectF(0f, 0f, wide, high).apply { offset(from.centerX() - centerX(), from.centerY() - centerY()) }
            m.setRectToRect(from, to, Matrix.ScaleToFit.FILL)
            m.postScale(fill, fill, w / 2, h / 2)
            m.postRotate(90f * (turn() - 2), w / 2, h / 2)
        } else {
            m.setScale(across * fill / w, up * fill / h, w / 2, h / 2)
            if (turn() == Surface.ROTATION_180) m.postRotate(180f, w / 2, h / 2)
        }
        view.setTransform(m)
        lens(focalPart * size.width * fill)
    }
    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) = open()
    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) = shape()
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean { close(); return true }
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
}

@Suppress("DEPRECATION")
private fun turnOf(v: android.view.View?) = v?.display?.rotation ?: Surface.ROTATION_0

/** The pass over the camera's picture: the way so far solid, the rest dashed, an arrow when the satellite is outside. */
@Composable
fun SatArView(sat: AmateurSatellite, pass: SatellitePass, lat: Double, lon: Double, fix: Boolean, signal: Int?, close: () -> Unit) {
    val c = LocalContext.current
    var allowed by remember { mutableStateOf(ContextCompat.checkSelfPermission(c, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var broken by remember { mutableStateOf(false) }
    var texture by remember { mutableStateOf<TextureView?>(null) }
    var camera by remember { mutableStateOf<BackCamera?>(null) }
    var focal by remember { mutableFloatStateOf(0f) }
    var attitude by remember { mutableStateOf<FloatArray?>(null) }
    var poor by remember { mutableStateOf(false) }
    val sensors = remember { c.getSystemService(Context.SENSOR_SERVICE) as SensorManager }
    val sensor = remember { sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it; if (it) camera?.start() }
    LaunchedEffect(Unit) { if (!allowed) ask.launch(Manifest.permission.CAMERA) }

    val life = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(life, camera) {
        val l = object : SensorEventListener {
            private val m = FloatArray(9)
            override fun onSensorChanged(e: SensorEvent) { SensorManager.getRotationMatrixFromVector(m, e.values); attitude = m.copyOf() }
            override fun onAccuracyChanged(s: Sensor, a: Int) { poor = a <= SensorManager.SENSOR_STATUS_ACCURACY_LOW }
        }
        fun go() { sensor?.let { sensors.registerListener(l, it, 33_000) }; broken = false; camera?.start() }
        fun halt() { sensors.unregisterListener(l); camera?.stop() }
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) go() else if (e == Lifecycle.Event.ON_PAUSE) halt() }
        life.addObserver(o)                          // an observer added later is told of the state it is in
        onDispose { life.removeObserver(o); halt() }
    }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(66) } }

    val declination = remember(lat, lon) { GeomagneticField(lat.toFloat(), lon.toFloat(), 0f, System.currentTimeMillis()).declination.toDouble() }
    val track = remember(sat, pass, lat, lon) {
        (pass.aosMs - 60_000..pass.losMs + 60_000 step 5000).mapNotNull { t -> SatelliteEngine.lookAngle(sat, t, lat, lon)?.let { t to it } }
    }
    val marks = remember(sat, pass, lat, lon) { listOf("AOS" to pass.aosMs, "MAX" to pass.tcaMs, "LOS" to pass.losMs).mapNotNull { (n, t) -> SatelliteEngine.lookAngle(sat, t, lat, lon)?.let { "$n ${clock(t, "HH:mm")}" to it } } }
    val look = SatelliteEngine.lookAngle(sat, now, lat, lon)

    Box(Modifier.fillMaxWidth().height(440.dp).clip(RoundedCornerShape(14.dp)).clipToBounds().background(Color.Black)) {
        AndroidView({ x -> TextureView(x).also { t -> texture = t; camera = BackCamera(x, t, { turnOf(t) }, { focal = it }, { broken = true }) } }, Modifier.fillMaxSize())
        val turn = turnOf(texture)
        LaunchedEffect(turn) { camera?.shape() }
        Canvas(Modifier.fillMaxSize()) {
            val r = attitude ?: return@Canvas
            draw(ArProjector(r, declination, turn, size.width, size.height, if (focal > 0) focal else max(size.width, size.height) * 0.8f), track, marks, look, sat.shortName, now)
        }
        Hud(Modifier.align(Alignment.TopStart), Alignment.Start, listOfNotNull(
            sat.satelliteName, state(pass, now),
            if (!allowed) stringResource(R.string.ar_no_permission) else if (broken) stringResource(R.string.ar_no_camera) else null,
            if (sensor == null) stringResource(R.string.ar_no_sensor) else if (poor) stringResource(R.string.ar_calibrate) else null,
            if (!fix) stringResource(R.string.take_no_fix) else null
        ))
        IconButton(close, Modifier.align(Alignment.TopEnd)) { Icon(Icons.Filled.Close, stringResource(R.string.close), tint = Color.White) }
        Hud(Modifier.align(Alignment.TopEnd).padding(top = 40.dp), Alignment.End, listOf(clock(now, "HH:mm:ss"), clock(now, "HH:mm:ss", true) + " UTC"))
        look?.let { l ->
            val rx = l.dopplerDownlinkMHz(sat.downlinkMHz); val tx = l.dopplerUplinkMHz(sat.uplinkMHz)
            Hud(Modifier.align(Alignment.BottomStart), Alignment.Start, listOfNotNull(
                "RX %.4f %+.1fk".format(Locale.US, rx, (rx - sat.downlinkMHz) * 1000), if (sat.isReceiveOnly) null else "TX %.4f %+.1fk".format(Locale.US, tx, (tx - sat.uplinkMHz) * 1000), signal?.let { "$it dBm" }
            ))
            Hud(Modifier.align(Alignment.BottomEnd), Alignment.End, listOf("AZ %.0f°".format(Locale.US, l.azimuthDeg), "EL %.1f°".format(Locale.US, l.elevationDeg), "%.0f km".format(Locale.US, l.rangeKm)))
        }
    }
}

private fun clock(ms: Long, f: String, utc: Boolean = false) = SimpleDateFormat(f, Locale.US).apply { if (utc) timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))
@Composable
private fun state(p: SatellitePass, now: Long): String {
    fun left(ms: Long) = (ms / 1000).let { if (it >= 3600) "%d:%02d:%02d".format(Locale.US, it / 3600, it / 60 % 60, it % 60) else "%d:%02d".format(Locale.US, it / 60, it % 60) }
    return if (now < p.aosMs) "AOS " + left(p.aosMs - now) else if (now <= p.losMs) "LOS " + left(p.losMs - now) else stringResource(R.string.take_past)
}
@Composable
private fun Hud(m: Modifier, side: Alignment.Horizontal, lines: List<String>) = Column(m.padding(10.dp), horizontalAlignment = side) {
    for (l in lines) Text(l, style = TextStyle(Color.White, 12.sp, fontFamily = FontFamily.Monospace, shadow = androidx.compose.ui.graphics.Shadow(Color.Black, blurRadius = 4f)))
}

private fun DrawScope.draw(p: ArProjector, track: List<Pair<Long, SatelliteLookAngle>>, marks: List<Pair<String, SatelliteLookAngle>>, look: SatelliteLookAngle?, name: String, now: Long) {
    val one = 1.dp.toPx()
    val pen = Paint().apply { isAntiAlias = true; textAlign = Paint.Align.CENTER; textSize = 12.sp.toPx(); setShadowLayer(3f, 0f, 0f, android.graphics.Color.BLACK) }
    fun say(s: String, x: Float, y: Float, col: Color) { pen.color = col.toArgb(); drawContext.canvas.nativeCanvas.drawText(s, x, y, pen) }
    fun line(l: List<Pair<Float, Float>?>) = Path().apply { var on = false; for (q in l) { if (q == null) on = false else { if (on) lineTo(q.first, q.second) else moveTo(q.first, q.second); on = true } } }
    fun inside(q: Pair<Float, Float>, m: Float = 0f) = q.first in m..size.width - m && q.second in m..size.height - m

    drawPath(line((0..360 step 3).map { p.point(it.toDouble(), 0.0) }), Color.White.copy(alpha = .45f), style = Stroke(one, pathEffect = PathEffect.dashPathEffect(floatArrayOf(2 * one, 4 * one))))
    listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW").forEachIndexed { i, s -> p.point(i * 45.0, 0.0)?.takeIf { inside(it) }?.let { say(s, it.first, it.second + 14 * one, if (i == 0) Color.Red else Color.White) } }
    for (ahead in listOf(false, true)) drawPath(
        line(track.map { (t, l) -> if ((if (ahead) t >= now - 5000 else t <= now + 5000) && l.elevationDeg >= 0) p.point(l.azimuthDeg, l.elevationDeg) else null }), if (ahead) Color.Cyan else Color.Yellow,
        style = Stroke((if (ahead) 2 else 3) * one, cap = StrokeCap.Round, pathEffect = if (ahead) PathEffect.dashPathEffect(floatArrayOf(8 * one, 6 * one)) else null)
    )
    for ((s, l) in marks) p.point(l.azimuthDeg, max(0.0, l.elevationDeg))?.takeIf { inside(it) }?.let { drawCircle(Color.White, 3 * one, Offset(it.first, it.second)); say(s, it.first, it.second - 8 * one, Color.White) }
    val m = center
    drawLine(Color.White.copy(alpha = .6f), Offset(m.x - 10 * one, m.y), Offset(m.x + 10 * one, m.y), one)
    drawLine(Color.White.copy(alpha = .6f), Offset(m.x, m.y - 10 * one), Offset(m.x, m.y + 10 * one), one)
    val l = look ?: return
    val col = if (l.elevationDeg >= 0) Color.Red else Color(0xFFFF9800)
    val q = p.point(l.azimuthDeg, l.elevationDeg)
    if (q != null && inside(q, 24 * one)) {
        val o = Offset(q.first, q.second)
        drawCircle(col, 14 * one, o, style = Stroke(3 * one)); drawCircle(col, 3 * one, o); say(name, o.x, o.y + 30 * one, col)
        return
    }
    val (wx, wy) = p.way(l.azimuthDeg, l.elevationDeg)
    val n = hypot(wx, wy)
    val x = if (n > 1e-6f) wx / n else 0f; val y = if (n > 1e-6f) wy / n else -1f
    val k = min(if (abs(x) > 1e-6f) (size.width / 2 - 30 * one) / abs(x) else Float.MAX_VALUE, if (abs(y) > 1e-6f) (size.height / 2 - 80 * one) / abs(y) else Float.MAX_VALUE)
    val tip = Offset(m.x + x * k, m.y + y * k); val b = Offset(tip.x - x * 26 * one, tip.y - y * 26 * one)
    drawPath(Path().apply { moveTo(tip.x, tip.y); lineTo(b.x - y * 11 * one, b.y + x * 11 * one); lineTo(b.x + y * 11 * one, b.y - x * 11 * one); close() }, col)
    say("%.0f°".format(Locale.US, p.off(l.azimuthDeg, l.elevationDeg)), b.x - x * 18 * one, b.y - y * 18 * one + 4 * one, col)
}
