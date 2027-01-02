package com.nyxcamera.untracked

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.zIndex
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.nyxcamera.untracked.camera.CameraController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private var granted by mutableStateOf(false)
    private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!granted) ask.launch(Manifest.permission.CAMERA)
        val colors = darkColorScheme(primary = Color(0xFFFFC627), onPrimary = Color.Black, secondaryContainer = Color(0xFF3A3010))
        setContent {
            MaterialTheme(colorScheme = colors) {
                if (granted) CameraScreen()
                else Button(onClick = { ask.launch(Manifest.permission.CAMERA) }) { Text("Izinkan kamera") }
            }
        }
    }
}

private val speeds = listOf(1 / 30.0, 1 / 15.0, 1 / 8.0, 0.25, 0.5) + (1..30).map { it.toDouble() } + 45.0 + 50.0 + 55.0 + 60.0 + 120.0 + 180.0 + 240.0
private fun label(s: Double) = if (s < 1) "1/${(1 / s).roundToInt()}" else "${s.toInt()}s"

@Composable
private fun CameraScreen() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val lifecycleOwner = context as LifecycleOwner
    val prefs = remember { context.getSharedPreferences("nyxframe_camera_settings", android.content.Context.MODE_PRIVATE) }

    var generation by remember { mutableIntStateOf(0) }
    var camera by remember { mutableStateOf<CameraController?>(null) }
    var activeSurface by remember { mutableStateOf<SurfaceTexture?>(null) }
    var status by remember { mutableStateOf("Menyiapkan…") }
    var speed by remember { mutableIntStateOf(prefs.getInt("speed_index", 6).coerceIn(0, speeds.lastIndex)) }
    var iso by remember { mutableFloatStateOf(prefs.getFloat("iso", 800f)) }
    var focus by remember { mutableFloatStateOf(prefs.getFloat("focus", 0f)) }
    var tab by remember { mutableStateOf(prefs.getString("tab", "SPEED") ?: "SPEED") }
    var brighten by remember { mutableStateOf(prefs.getBoolean("brighten", true)) }
    var lens by remember { mutableIntStateOf(prefs.getInt("lens", 0).coerceAtLeast(0)) }
    val holding = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    var timed by remember { mutableStateOf(false) }
    var burstCounter by remember { mutableStateOf("") }
    var burstPanel by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    val counts = listOf(10, 20, 30, 50, 100, 200, 300, 400, 500, 600, 0) // 0 = tanpa batas
    var countIndex by remember { mutableIntStateOf(0) }
    var interval by remember { mutableIntStateOf(1) }
    var wb by remember { mutableIntStateOf(prefs.getInt("white_balance", 5500).coerceIn(2300, 10000)) }
    var autoWb by remember { mutableStateOf(prefs.getBoolean("white_balance_auto", true)) }
    val ring = remember { Animatable(0f) }
    var align by remember { mutableStateOf(prefs.getBoolean("star_alignment", true)) }
    var grid by remember { mutableStateOf(prefs.getBoolean("grid", true)) }
    var texture by remember { mutableStateOf<TextureView?>(null) }
    var lastPhoto by remember { mutableStateOf<Bitmap?>(null) }
    var lastPhotoUri by remember { mutableStateOf(prefs.getString("last_saved_uri", null)?.let(Uri::parse)) }
    var histogram by remember { mutableStateOf(IntArray(32)) }
    var timer by remember { mutableIntStateOf(prefs.getInt("timer_seconds", 2).let { if (it in listOf(0, 2, 5, 10)) it else 2 }) }
    var settings by remember { mutableStateOf(false) }
    var showHistogram by remember { mutableStateOf(prefs.getBoolean("histogram", true)) }
    var skyGuide by remember { mutableStateOf(prefs.getBoolean("sky_guide", false)) }
    var showArt by remember { mutableStateOf(prefs.getBoolean("sky_art", true)) }
    var figures by remember { mutableStateOf(emptyList<ArtFigure>()) }
    var untrackedMode by remember { mutableStateOf(prefs.getBoolean("untracked_mode", false)) }
    var skyAzimuth by remember { mutableFloatStateOf(0f) }
    var skyAltitude by remember { mutableFloatStateOf(0f) }
    var sensorAccuracy by remember { mutableIntStateOf(android.hardware.SensorManager.SENSOR_STATUS_UNRELIABLE) }
    var sensorFallback by remember { mutableStateOf(false) }
    var sensorAvailable by remember { mutableStateOf(false) }
    var sensorDiagnostic by remember { mutableStateOf("MEMERIKSA SENSOR") }
    var locationPermissionGranted by remember { mutableStateOf(
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    ) }
    var skyLatitude by remember { mutableStateOf<Double?>(null) }
    var skyLongitude by remember { mutableStateOf<Double?>(null) }
    var starAssist by remember { mutableStateOf(prefs.getBoolean("star_focus_assist", false)) }
    var starPoints by remember { mutableStateOf(emptyList<Pair<Float, Float>>()) }
    val visualTracker = remember { SkyVisualTracker() }
    var visualShiftX by remember { mutableFloatStateOf(0f) }
    var visualShiftY by remember { mutableFloatStateOf(0f) }
    var visualRotation by remember { mutableFloatStateOf(0f) }
    var visualScale by remember { mutableFloatStateOf(1f) }
    var visualTrackInliers by remember { mutableIntStateOf(0) }
    var visualTrackReliable by remember { mutableStateOf(false) }
    var focusSharpness by remember { mutableIntStateOf(0) }
    var red by remember { mutableStateOf(prefs.getBoolean("night_mode", false)) }
    var busy by remember { mutableStateOf(false) }
    var opticalCalibrationDialog by remember { mutableStateOf(false) }
    var calibrationStar by remember { mutableStateOf("Sirius") }
    var calibrationMenu by remember { mutableStateOf(false) }
    var opticalAzOffset by remember { mutableFloatStateOf(prefs.getFloat("optical_az_offset", 0f)) }
    var opticalAltOffset by remember { mutableFloatStateOf(prefs.getFloat("optical_alt_offset", 0f)) }
    var opticalCalibrated by remember { mutableStateOf(prefs.getBoolean("optical_calibrated", false)) }
    // Manual pointing fallback for devices without a usable compass/orientation sensor.
    var manualSkyMode by remember { mutableStateOf(prefs.getBoolean("manual_sky_mode", false)) }
    var azLocked by remember { mutableStateOf(false) }
    var pinnedStar by remember { mutableStateOf<String?>(null) }
    var manualSkyAzimuth by remember { mutableFloatStateOf(prefs.getFloat("manual_sky_azimuth", 0f)) }
    var manualSkyAltitude by remember { mutableFloatStateOf(prefs.getFloat("manual_sky_altitude", 35f).coerceIn(-90f, 90f)) }
    // Collect a short stable orientation window while the optical calibration dialog is open.
    // Circular averaging avoids the 359°/0° azimuth wraparound error.
    val calibrationSamples = remember { java.util.concurrent.CopyOnWriteArrayList<Pair<Float, Float>>() }

    val calibrationVisibleStars = remember(opticalCalibrationDialog, skyLatitude, skyLongitude) {
        val now = System.currentTimeMillis()
        if (skyLatitude != null && skyLongitude != null) {
            com.nyxcamera.untracked.sky.SkyCatalog.stars.map { star ->
                val horizontal = com.nyxcamera.untracked.sky.SkyCatalog.horizontal(
                    star, now, skyLatitude!!, skyLongitude!!)
                Triple(star, horizontal.first, horizontal.second)
            }.filter { it.third > 5.0 && it.first.magnitude <= 2.5 }
                .sortedWith(compareBy<Triple<com.nyxcamera.untracked.sky.SkyPoint, Double, Double>> { it.first.magnitude }.thenByDescending { it.third })
        } else emptyList()
    }
    val selectedCalibrationTarget = remember(calibrationVisibleStars, calibrationStar) {
        calibrationVisibleStars.firstOrNull { it.first.name == calibrationStar } ?: calibrationVisibleStars.firstOrNull()
    }
    fun compassDirection(azimuth: Double): String {
        val directions = listOf("Utara", "Timur Laut", "Timur", "Tenggara", "Selatan", "Barat Daya", "Barat", "Barat Laut")
        return directions[(kotlin.math.round(((azimuth % 360.0 + 360.0) % 360.0) / 45.0).toInt()) % 8]
    }

    val scope = rememberCoroutineScope()
    val locationManager = remember(context) { context.getSystemService(android.content.Context.LOCATION_SERVICE) as LocationManager }
    val locationPermissionRequest = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        locationPermissionGranted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (locationPermissionGranted) {
            try {
                val best = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                    .mapNotNull { provider -> runCatching { locationManager.getLastKnownLocation(provider) }.getOrNull() }
                    .maxByOrNull { it.time }
                best?.let { skyLatitude = it.latitude; skyLongitude = it.longitude }
            } catch (_: SecurityException) { }
        }
    }

    LaunchedEffect(skyGuide) {
        if (skyGuide && !locationPermissionGranted) {
            locationPermissionRequest.launch(arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ))
        }
    }

    DisposableEffect(skyGuide, locationPermissionGranted, context) {
        if (!skyGuide || !locationPermissionGranted) {
            onDispose { }
        } else {
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    skyLatitude = location.latitude
                    skyLongitude = location.longitude
                }
            }
            try {
                listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).forEach { provider ->
                    runCatching {
                        if (locationManager.isProviderEnabled(provider)) {
                            locationManager.getLastKnownLocation(provider)?.let {
                                if (skyLatitude == null || it.time > 0L) {
                                    skyLatitude = it.latitude
                                    skyLongitude = it.longitude
                                }
                            }
                            locationManager.requestLocationUpdates(provider, 10_000L, 10f, listener, Looper.getMainLooper())
                        }
                    }
                }
            } catch (_: SecurityException) { }
            onDispose { locationManager.removeUpdates(listener) }
        }
    }

    LaunchedEffect(opticalCalibrationDialog) {
        if (opticalCalibrationDialog) calibrationSamples.clear()
    }

    DisposableEffect(skyGuide, context, opticalCalibrationDialog) {
        if (!skyGuide) {
            sensorAvailable = false
            onDispose { }
        } else {
            val sensor = SkyOrientationSensor(
                context,
                onTilt = { altitude, roll ->
                    manualSkyAltitude = altitude
                    manualSkyMode = true
                    SkyAzimuthSolver.rollDegrees = roll
                }
            ) { azimuth, altitude, accuracy ->
                skyAzimuth = azimuth
                skyAltitude = altitude
                sensorAccuracy = accuracy
                if (opticalCalibrationDialog) {
                    calibrationSamples.add(azimuth to altitude)
                    while (calibrationSamples.size > 60) calibrationSamples.removeAt(0)
                }
            }
            sensorAvailable = sensor.available
            sensorFallback = sensor.usingFallback
            sensorDiagnostic = sensor.diagnostic
            val registered = sensor.start()
            if (!registered) sensorAvailable = false
            onDispose { sensor.stop() }
        }
    }
    // Perbarui layar setelah penyimpanan di latar belakang selesai.
    SideEffect {
        val saving = camera
        if (saving != null) {
        saving.onSaved = { message ->
            Handler(Looper.getMainLooper()).post {
                if (!busy || status.startsWith("Foto diambil • menyimpan DNG")) status = message
                saving.lastSavedUri?.let { uri ->
                    lastPhotoUri = uri
                    prefs.edit().putString("last_saved_uri", uri.toString()).apply()
                }
                saving.thumbnail?.let { source ->
                    val small = source.copy(Bitmap.Config.ARGB_8888, false)
                    lastPhoto = small
                    scope.launch(Dispatchers.IO) {
                        java.io.File(context.filesDir, "last_photo_preview.jpg").outputStream().use {
                            small.compress(Bitmap.CompressFormat.JPEG, 88, it)
                        }
                    }
                }
            }
        }
        }
    }
    val accent = if (red) Color(0xFFFF3B30) else Color(0xFFFFC627)
    val textColor = if (red) Color(0xFFB0261E) else Color(0xFFEDEAE3)
    val panel = Color(0xFF12141B)

    LaunchedEffect(speed, iso, focus, tab, brighten, lens, wb, autoWb, align, grid, timer, red, showHistogram, skyGuide, showArt, untrackedMode, opticalAzOffset, opticalAltOffset, opticalCalibrated, manualSkyMode, manualSkyAzimuth, manualSkyAltitude) {
        prefs.edit()
            .putInt("speed_index", speed).putFloat("iso", iso).putFloat("focus", focus)
            .putString("tab", tab).putBoolean("brighten", brighten).putInt("lens", lens)
            .putInt("white_balance", wb).putBoolean("white_balance_auto", autoWb).putBoolean("star_alignment", align)
            .putBoolean("grid", grid).putInt("timer_seconds", timer)
             .putBoolean("night_mode", red).putBoolean("histogram", showHistogram)
            .putBoolean("sky_guide", skyGuide).putBoolean("sky_art", showArt).putBoolean("untracked_mode", untrackedMode)
            .putBoolean("manual_sky_mode", manualSkyMode)
            .putFloat("manual_sky_azimuth", manualSkyAzimuth)
            .putFloat("manual_sky_altitude", manualSkyAltitude)
            .putBoolean("star_focus_assist", starAssist)
            .putFloat("optical_az_offset", opticalAzOffset).putFloat("optical_alt_offset", opticalAltOffset)
            .putBoolean("optical_calibrated", opticalCalibrated).apply()
    }

    LaunchedEffect(skyGuide, showArt) {
        figures = if (skyGuide && showArt) {
            withContext(Dispatchers.IO) { SkyArt.load(context) }
        } else emptyList()
    }

    LaunchedEffect(Unit) {
        val restored = withContext(Dispatchers.IO) {
            BitmapFactory.decodeFile(java.io.File(context.filesDir, "last_photo_preview.jpg").absolutePath)
        }
        if (restored != null) lastPhoto = restored
    }

    LaunchedEffect(texture, starAssist, skyGuide, sensorAvailable) {
        val visualTrackingEnabled = skyGuide && !sensorAvailable
        if (!starAssist && !visualTrackingEnabled) {
            visualTracker.reset()
            visualShiftX = 0f
            visualShiftY = 0f
            visualRotation = 0f
            visualScale = 1f
            visualTrackInliers = 0
            visualTrackReliable = false
        }
        var lastSolve = 0L
        var solving: kotlinx.coroutines.Job? = null
        while (true) {
            texture?.takeIf { it.isAvailable }?.getBitmap(160, 120)?.let { bitmap ->
                val bins = IntArray(32)
                val lum = IntArray(160 * 120)
                var total = 0L
                var totalSq = 0L
                for (y in 0 until 120) for (x in 0 until 160) {
                    val color = bitmap.getPixel(x, y)
                    val value = (android.graphics.Color.red(color) * 3 +
                        android.graphics.Color.green(color) * 6 +
                        android.graphics.Color.blue(color)) / 10
                    lum[y * 160 + x] = value
                    total += value
                    totalSq += value.toLong() * value
                    val bin = (value / 8).coerceIn(0, 31)
                    bins[bin]++
                }
                if (starAssist || visualTrackingEnabled) {
                    var edge = 0L
                    var samples = 0
                    for (y in 1 until 119 step 2) for (x in 1 until 159 step 2) {
                        val i = y * 160 + x
                        edge += kotlin.math.abs(4 * lum[i] - lum[i - 1] - lum[i + 1] - lum[i - 160] - lum[i + 160])
                        samples++
                    }
                    focusSharpness = (edge / samples).toInt()
                    val mean = total.toDouble() / lum.size
                    val variance = (totalSq.toDouble() / lum.size - mean * mean).coerceAtLeast(0.0)
                    val threshold = (mean + kotlin.math.sqrt(variance) * 1.15).coerceAtLeast(12.0)
                    val candidates = ArrayList<Triple<Float, Float, Int>>()
                    for (y in 2 until 118 step 2) for (x in 2 until 158 step 2) {
                        val v = lum[y * 160 + x]
                        if (v < threshold) continue
                        val neighbours = ArrayList<Int>(8)
                        var peak = true
                        for (oy in -1..1) for (ox in -1..1) {
                            if (ox == 0 && oy == 0) continue
                            val nearby = lum[(y + oy) * 160 + x + ox]
                            neighbours.add(nearby)
                            if (nearby > v) peak = false
                        }
                        if (!peak) continue
                        neighbours.sort()
                        val localBackground = (neighbours[3] + neighbours[4]) / 2
                        val contrast = v - localBackground
                        if (contrast >= maxOf(5.0, kotlin.math.sqrt(variance) * 0.65).toInt()) {
                            candidates.add(Triple(x / 160f, y / 120f, contrast))
                        }
                    }
                    // Keep the strongest spatially separated peaks, not the first
                    // detections encountered in raster order.
                    val selected = ArrayList<Pair<Float, Float>>()
                    for (candidate in candidates.sortedByDescending { it.third }) {
                        if (selected.none { kotlin.math.hypot(it.first - candidate.first, it.second - candidate.second) < 0.018f }) {
                            selected.add(candidate.first to candidate.second)
                            if (selected.size >= 48) break
                        }
                    }
                    val detected = selected
                    starPoints = if (starAssist) detected else emptyList()
                    if (visualTrackingEnabled) {
                        val motion = visualTracker.update(detected)
                        visualShiftX = motion.shiftX
                        visualShiftY = motion.shiftY
                        visualRotation = motion.rotationRadians
                        visualScale = motion.scale
                        visualTrackInliers = motion.inliers
                        visualTrackReliable = motion.reliable
                    }

                    val lat = skyLatitude
                    val lon = skyLongitude
                    val cam = camera
                    val tick = android.os.SystemClock.elapsedRealtime()
                    if (visualTrackingEnabled && lat != null && lon != null && cam != null &&
                        solving?.isActive != true && tick - lastSolve >= 3000L) {
                        lastSolve = tick
                        val centerAltitude = manualSkyAltitude
                        solving = launch {
                            val now = System.currentTimeMillis()
                            val found = withContext(Dispatchers.Default) {
                                SkyAzimuthSolver.find(
                                    detected,
                                    centerAltitude,
                                    cam.horizontalFieldOfViewDegrees,
                                    cam.verticalFieldOfViewDegrees,
                                    now,
                                    lat,
                                    lon,
                                    pinnedStar
                                )
                            }
                            if (found != null) {
                                manualSkyAzimuth = found
                                manualSkyMode = true
                                azLocked = true
                                visualTracker.reset()
                                visualShiftX = 0f
                                visualShiftY = 0f
                                visualRotation = 0f
                                visualScale = 1f
                                visualTrackInliers = 0
                                visualTrackReliable = false
                            }
                        }
                    }
                } else {
                    starPoints = emptyList()
                    visualTracker.reset()
                    visualShiftX = 0f
                    visualShiftY = 0f
                    visualRotation = 0f
                    visualScale = 1f
                    visualTrackInliers = 0
                    visualTrackReliable = false
                    focusSharpness = 0
                }
                bitmap.recycle()
                histogram = bins
            }
            delay(if (starAssist) 250 else 500)
        }
    }

    LaunchedEffect(status, speed, iso, focus, busy, wb) {
        camera?.kelvin = wb
        camera?.autoWhiteBalance = autoWb
        if (!busy) camera?.updatePreview(speeds[speed], iso.toInt(), focus)
    }

    LaunchedEffect(autoWb) {
        prefs.edit().putBoolean("white_balance_auto", autoWb).apply()
        camera?.autoWhiteBalance = autoWb
        if (!busy) camera?.updatePreview(speeds[speed], iso.toInt(), focus)
    }

    val openCamera: (SurfaceTexture) -> Unit = { surface ->
        // Mencegah dua sesi kamera dibuka untuk SurfaceTexture yang sama.
        if (activeSurface !== surface || camera == null) {
            camera?.close()
            camera = null
            activeSurface = surface
            status = "Menghubungkan kamera…"
            try {
                val fresh = CameraController(context, lens)
                camera = fresh
                fresh.open(surface) { message ->
                    Handler(Looper.getMainLooper()).post {
                        if (camera === fresh) status = message
                    }
                }
            } catch (error: Exception) {
                activeSurface = null
                status = "Kamera gagal: ${error.message ?: error.javaClass.simpleName}"
            }
        }
    }
    val latestOpenCamera by rememberUpdatedState(openCamera)

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    camera?.close()
                    camera = null
                    activeSurface = null
                    status = "Kamera dijeda"
                }
                Lifecycle.Event.ON_RESUME -> {
                    texture?.takeIf { it.isAvailable }?.surfaceTexture?.let { latestOpenCamera(it) }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            camera?.close()
            camera = null
            activeSurface = null
            lastPhoto?.recycle()
            lastPhoto = null
        }
    }

    @Composable
    fun chip(title: String, value: String, active: Boolean, onClick: () -> Unit) {
        Column(
            Modifier.clickable(enabled = !busy, onClick = onClick).padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(title, color = if (active) accent else textColor, fontSize = 11.sp)
            Text(value, color = if (active) accent else textColor, fontSize = 15.sp)
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            chip("SETELAN", "⚙", settings) { settings = true }
            chip("TIMER", if (timer == 0) "OFF" else "${timer}s", timer > 0) {
                timer = when (timer) { 0 -> 2; 2 -> 5; 5 -> 10; else -> 0 }
            }
            chip("FORMAT", if (camera?.raw == false) "JPEG" else "RAW", false) { }
            chip("BURST", if (timed) "${if (counts[countIndex] == 0) "∞" else counts[countIndex]} • ${interval}s" else "OFF", timed) {
                                burstPanel = true
            }
        }

        if (burstPanel) Dialog(onDismissRequest = { burstPanel = false }) {
            Column(Modifier.fillMaxWidth().background(panel, RoundedCornerShape(24.dp)).padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Burst berwaktu", color = textColor, fontSize = 18.sp)
                                Text("Jumlah foto", color = textColor, fontSize = 12.sp)
                Ruler(counts.map { if (it == 0) "∞" else "$it" }, countIndex, true, accent, textColor) { countIndex = it }
                Text("Jeda antar foto (detik)", color = textColor, fontSize = 12.sp)
                Ruler((1..60).map { "$it" }, interval - 1, true, accent, textColor) { interval = it + 1 }
                Spacer(Modifier.height(12.dp))
                Button(onClick = { timed = true; burstPanel = false }, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.Black)) {
                    Text("AKTIFKAN BURST")
                }
                OutlinedButton(onClick = { timed = false; burstPanel = false }, modifier = Modifier.fillMaxWidth()) {
                    Text("MATIKAN BURST", color = textColor)
                }
            }
        }
        if (settings) Dialog(
            onDismissRequest = { settings = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()
                    .verticalScroll(rememberScrollState()).padding(20.dp)
            ) {
                Text("‹  Pengaturan", color = textColor, fontSize = 22.sp,
                    modifier = Modifier.fillMaxWidth().clickable { settings = false }.padding(vertical = 8.dp))

                @Composable fun section(title: String) {
                    Text(title, color = accent, fontSize = 13.sp, modifier = Modifier.padding(top = 24.dp, bottom = 4.dp))
                }
                @Composable fun item(title: String, note: String, value: String, onClick: () -> Unit) {
                    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(title, color = textColor, fontSize = 16.sp)
                            Text(note, color = textColor.copy(alpha = 0.55f), fontSize = 12.sp)
                        }
                        Text(value, color = accent, fontSize = 14.sp)
                    }
                }
                fun onOff(value: Boolean) = if (value) "AKTIF" else "MATI"

                section("PEMOTRETAN")
                item("Untracked Mode", "Stacking untuk lensa wide dan teleskop manual; mati = satu foto biasa", onOff(untrackedMode)) { untrackedMode = !untrackedMode }
                item("Timer", "Jeda sebelum memotret, mencegah guncangan", if (timer == 0) "OFF" else "$timer detik") {
                    timer = when (timer) { 0 -> 2; 2 -> 5; 5 -> 10; else -> 0 }
                }
                item("Mode stacking", "Terang menjumlahkan cahaya, Bersih mengurangi noise", if (brighten) "TERANG" else "BERSIH") { brighten = !brighten }
                camera?.takeIf { it.raw && it.manual }?.let { current ->
                    item("Kalibrasi dark frame", "Tutup lensa sepenuhnya; gunakan ISO dan shutter yang sama", "AMBIL") {
                        if (!busy) {
                            busy = true
                            scope.launch {
                                status = "Tutup lensa sepenuhnya • mengambil dark frame"
                                val message = withContext(Dispatchers.IO) {
                                    current.captureDarkFrame(speeds[speed], iso.toInt(), focus)
                                }
                                status = message
                                busy = false
                            }
                        }
                    }
                }
                item("Kunci bintang", "Menyelaraskan bintang antar-frame (khusus RAW)", onOff(align)) { align = !align }

                section("TAMPILAN")
                item("Grid 3×3", "Garis bantu komposisi", onOff(grid)) { grid = !grid }
                item("Histogram", "Sebaran terang gelap dari live view", onOff(showHistogram)) { showHistogram = !showHistogram }
                item("Sky Guide", "Peta bintang dan objek langit di atas Live Preview", onOff(skyGuide)) { skyGuide = !skyGuide }
                item("Ilustrasi rasi", "Gambar artistik rasi di atas peta bintang", onOff(showArt)) { showArt = !showArt }
                item("Kalibrasi optik", "Sejajarkan arah sensor dengan sumbu optik teleskop", if (opticalCalibrated) "TERSIMPAN" else "ATUR") { opticalCalibrationDialog = true }
                item("Bantuan fokus bintang", "Tandai titik cahaya dan ukur ketajaman live view", onOff(starAssist)) { starAssist = !starAssist }
                item("Mode malam", "Warna merah agar mata tetap beradaptasi gelap", onOff(red)) { red = !red }

                section("KAMERA")
                camera?.let { current ->
                    if (current.lenses > 1) item("Lensa", "Ketuk untuk ganti kamera belakang", "${lens + 1} dari ${current.lenses}") {
                        texture?.surfaceTexture?.let { surface ->
                            val nextLens = (lens + 1) % current.lenses
                            camera?.close()
                            camera = null
                            activeSurface = null
                            lens = nextLens
                            status = "Menyiapkan…"
                            openCamera(surface)
                        }
                    }
                    item("Info perangkat", "RAW: ${if (current.raw) "ya" else "tidak"} • Manual: ${if (current.manual) "ya" else "tidak"} • ISO ${current.minIso}–${current.maxIso} • Shutter maks ${"%.2f".format(current.maxExposure)}s", "") { }
                }
            }
        }


        val recentCalibrationSamples = calibrationSamples.takeLast(30)
        val calibrationSin = recentCalibrationSamples.map { kotlin.math.sin(Math.toRadians(it.first.toDouble())) }.average()
        val calibrationCos = recentCalibrationSamples.map { kotlin.math.cos(Math.toRadians(it.first.toDouble())) }.average()
        val azimuthSpread = if (recentCalibrationSamples.isNotEmpty()) {
            Math.toDegrees(kotlin.math.sqrt(-2.0 * kotlin.math.ln(
                kotlin.math.sqrt(calibrationSin * calibrationSin + calibrationCos * calibrationCos).coerceIn(1e-9, 1.0)
            )))
        } else Double.POSITIVE_INFINITY
        val altitudeMean = recentCalibrationSamples.map { it.second.toDouble() }.average()
        val altitudeSpread = if (recentCalibrationSamples.size > 1) kotlin.math.sqrt(
            recentCalibrationSamples.map { (it.second - altitudeMean) * (it.second - altitudeMean) }.average()
        ) else Double.POSITIVE_INFINITY
        val calibrationStable = recentCalibrationSamples.size >= 8 && azimuthSpread <= 2.5 && altitudeSpread <= 2.0

        if (opticalCalibrationDialog) {
            AlertDialog(
                onDismissRequest = { opticalCalibrationDialog = false },
                containerColor = panel,
                title = { Text("Kalibrasi optik teleskop", color = textColor) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Arahkan teleskop ke bintang terang, lalu pusatkan bintang tersebut tepat di tengah Live Preview. HP harus terpasang pada eyepiece dan tidak digerakkan selama penyimpanan kalibrasi.", color = textColor, fontSize = 13.sp)
                        Box {
                            OutlinedButton(onClick = { calibrationMenu = true }) { Text(calibrationStar, color = accent) }
                            DropdownMenu(expanded = calibrationMenu, onDismissRequest = { calibrationMenu = false }) {
                                calibrationVisibleStars.forEach { entry ->
                                    val star = entry.first
                                    DropdownMenuItem(
                                        text = { Text("${star.name} • AZ ${"%.0f".format(entry.second)}° • ALT ${"%.0f".format(entry.third)}°") },
                                        onClick = {
                                            calibrationStar = star.name
                                            pinnedStar = star.name
                                            azLocked = false
                                            if (!sensorAvailable) {
                                                manualSkyAzimuth = entry.second.toFloat()
                                                manualSkyAltitude = entry.third.toFloat()
                                            }
                                            calibrationMenu = false
                                        }
                                    )
                                }
                            }
                        }
                        Text(
                            if (skyLatitude == null || skyLongitude == null) "Izinkan lokasi agar daftar bintang dan arah awal dapat dihitung."
                            else if (selectedCalibrationTarget == null) "Tidak ada bintang katalog terang di atas 5° dari horizon saat ini. Coba lagi nanti atau pilih waktu pengamatan lain."
                            else "Panduan bintang awal • ${selectedCalibrationTarget.first.name} berada ke arah ${compassDirection(selectedCalibrationTarget.second)} (AZ ${"%.1f".format(selectedCalibrationTarget.second)}°), ketinggian ${"%.1f".format(selectedCalibrationTarget.third)}°. Bintang di daftar berada di atas horizon; awan dan polusi cahaya tetap dapat menghalangi.",
                            color = if (selectedCalibrationTarget != null) accent else Color(0xFFFF8A65),
                            fontSize = 12.sp
                        )
                        if (selectedCalibrationTarget != null) {
                            TextButton(onClick = {
                                calibrationStar = selectedCalibrationTarget.first.name
                                manualSkyAzimuth = selectedCalibrationTarget.second.toFloat()
                                manualSkyAltitude = selectedCalibrationTarget.third.toFloat()
                            }) { Text("GUNAKAN ARAH BINTANG INI", color = accent) }
                            Text(
                                if (sensorAvailable) "Arahkan kamera ke ${selectedCalibrationTarget.first.name}, pusatkan bintangnya di Live Preview, lalu tahan stabil untuk menyimpan kalibrasi."
                                else "Arah awal telah diisikan. Arahkan kamera hingga bintang ${selectedCalibrationTarget.first.name} berada tepat di tengah Live Preview, lalu tekan TETAPKAN ARAH AWAL.",
                                color = textColor, fontSize = 11.sp
                            )
                        }
                        if (!sensorAvailable) {
                            Text("Arah manual • AZ ${"%.1f".format(manualSkyAzimuth)}° • ALT ${"%.1f".format(manualSkyAltitude)}°", color = textColor, fontSize = 11.sp)
                            Text("Tanpa kompas, arah horizontal tidak dapat mengikuti putaran HP. Atur arah kamera secara manual; peta akan tetap mengacu pada arah ini.", color = Color(0xFFFFC978), fontSize = 11.sp)
                            Text("Azimut (arah kompas)", color = textColor, fontSize = 11.sp)
                            Slider(value = manualSkyAzimuth, onValueChange = { manualSkyAzimuth = it }, valueRange = 0f..359.9f)
                            Text("Ketinggian kamera", color = textColor, fontSize = 11.sp)
                            Slider(value = manualSkyAltitude, onValueChange = { manualSkyAltitude = it }, valueRange = -90f..90f)
                            if (!manualSkyMode) Text("Pilih bintang yang sedang dipusatkan lalu tekan TETAPKAN ARAH AWAL untuk mengisi perkiraan azimut dan ketinggian.", color = textColor.copy(alpha = 0.75f), fontSize = 10.sp)
                        }
                        if (sensorAvailable) Text(
                            if (calibrationStable) "Arah stabil • ${recentCalibrationSamples.size} sampel • simpangan AZ ${"%.1f".format(azimuthSpread)}° / ALT ${"%.1f".format(altitudeSpread)}°"
                            else "Menstabilkan sensor • ${recentCalibrationSamples.size}/8 sampel minimum • tahan HP tetap diam",
                            color = if (calibrationStable) accent else textColor.copy(alpha = 0.75f), fontSize = 11.sp
                        )
                        if (opticalCalibrated) Text("Kalibrasi tersimpan • AZ ${"%.1f".format(opticalAzOffset)}° • ALT ${"%.1f".format(opticalAltOffset)}°",
                            color = textColor.copy(alpha = 0.7f), fontSize = 11.sp)
                    }
                },
                confirmButton = {
                    TextButton(enabled = skyLatitude != null && skyLongitude != null && (!sensorAvailable || calibrationStable),
                        onClick = {
                            val star = selectedCalibrationTarget?.first
                            if (star != null) {
                                val target = com.nyxcamera.untracked.sky.SkyCatalog.horizontal(
                                    star, System.currentTimeMillis(), skyLatitude!!, skyLongitude!!)
                                if (sensorAvailable) {
                                    // Average recent compass readings before calculating the two-axis
                                    // optical offset. This suppresses hand jitter and magnetic noise.
                                    val measuredAz = (Math.toDegrees(kotlin.math.atan2(calibrationSin, calibrationCos)) + 360.0) % 360.0
                                    val measuredAlt = altitudeMean
                                    opticalAzOffset = (((target.first - measuredAz + 540.0) % 360.0) - 180.0).toFloat()
                                    opticalAltOffset = (target.second - measuredAlt).toFloat()
                                    opticalCalibrated = true
                                    manualSkyMode = false
                                } else {
                                    // User confirms the selected catalogue star is centered in the live view.
                                    manualSkyAzimuth = target.first.toFloat()
                                    manualSkyAltitude = target.second.toFloat()
                                    visualTracker.reset()
                                    visualShiftX = 0f
                                    visualShiftY = 0f
                                    visualTrackInliers = 0
                                    visualTrackReliable = false
                                    manualSkyMode = true
                                    azLocked = true
                                    opticalAzOffset = 0f
                                    opticalAltOffset = 0f
                                }
                                opticalCalibrationDialog = false
                            }
                        }) { Text(if (sensorAvailable) "SIMPAN KALIBRASI" else "TETAPKAN ARAH AWAL", color = accent) }
                },
                dismissButton = {
                    Row {
                        if (opticalCalibrated) TextButton(onClick = {
                            opticalAzOffset = 0f
                            opticalAltOffset = 0f
                            opticalCalibrated = false
                        }) { Text("RESET", color = textColor) }
                        TextButton(onClick = { opticalCalibrationDialog = false }) { Text("TUTUP", color = textColor) }
                    }
                }
            )
        }

        Box(Modifier.weight(1f).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.aspectRatio(3f / 4f).clip(RoundedCornerShape(20.dp))) {
                key(generation) {
                    AndroidView(modifier = Modifier.fillMaxSize(), factory = { viewContext ->
                        TextureView(viewContext).apply {
                            texture = this
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                                    latestOpenCamera(surface)
                                }
                                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
                                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                    if (activeSurface === surface) {
                                        camera?.close()
                                        camera = null
                                        activeSurface = null
                                    }
                                    texture = null
                                    status = "Menyiapkan…"
                                    generation++
                                    return true
                                }
                                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                            }
                        }
                    })
                }
                Canvas(Modifier.fillMaxSize()) {
                    if (grid) for (i in 1..2) {
                        val lineColor = textColor.copy(alpha = 0.25f)
                        drawLine(lineColor, Offset(size.width * i / 3, 0f), Offset(size.width * i / 3, size.height))
                        drawLine(lineColor, Offset(0f, size.height * i / 3), Offset(size.width, size.height * i / 3))
                    }
                    if (starAssist) starPoints.forEach { (x, y) ->
                        val point = Offset(size.width * x, size.height * y)
                        drawCircle(accent, radius = 5.dp.toPx(), center = point)
                        drawCircle(Color.White.copy(alpha = 0.9f), radius = 8.dp.toPx(), center = point, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.dp.toPx()))
                    }
                }
                if (skyGuide && (sensorAvailable || (manualSkyMode && azLocked)) && skyLatitude != null && skyLongitude != null) Canvas(Modifier.fillMaxSize()) {
                    val latitude = skyLatitude!!
                    val longitude = skyLongitude!!
                    val now = System.currentTimeMillis()
                    // Use the active lens' optical FOV; retain a clearly approximate
                    // fallback only when camera metadata is unavailable.
                    val halfAz = ((camera?.horizontalFieldOfViewDegrees ?: 64.0) / 2.0)
                        .coerceIn(8.0, 75.0)
                    val halfAlt = ((camera?.verticalFieldOfViewDegrees ?: 48.0) / 2.0)
                        .coerceIn(8.0, 75.0)
                    // In no-compass mode, the calibrated sky projection is corrected by the relative visual star-field transform.
                    // A rightward star shift means the camera moved left; a downward shift means it tilted upward.
                    val opticalCenterAz = if (manualSkyMode && !sensorAvailable) (manualSkyAzimuth + 360.0) % 360.0 else ((skyAzimuth + opticalAzOffset + 360f) % 360f).toDouble()
                    val opticalCenterAlt = if (manualSkyMode && !sensorAvailable) manualSkyAltitude.coerceIn(-90f, 90f).toDouble() else (skyAltitude + opticalAltOffset).coerceIn(-90f, 90f).toDouble()
                    // Gnomonic projection keeps the sky geometry coherent across wide
                    // fields instead of stretching azimuth/altitude linearly.
                    val centerAzRad = Math.toRadians(opticalCenterAz)
                    val centerAltRad = Math.toRadians(opticalCenterAlt)
                    val halfWidth = kotlin.math.tan(Math.toRadians(halfAz))
                    val halfHeight = kotlin.math.tan(Math.toRadians(halfAlt))
                    fun project(azimuth: Double, altitude: Double, clip: Boolean = true): Offset? {
                        val az = Math.toRadians(azimuth)
                        val alt = Math.toRadians(altitude)
                        val delta = ((az - centerAzRad + 3.0 * Math.PI) % (2.0 * Math.PI)) - Math.PI
                        val cosCenter = kotlin.math.sin(centerAltRad) * kotlin.math.sin(alt) +
                            kotlin.math.cos(centerAltRad) * kotlin.math.cos(alt) * kotlin.math.cos(delta)
                        if (cosCenter <= 0.001) return null
                        val x = kotlin.math.cos(alt) * kotlin.math.sin(delta) / cosCenter
                        val y = (kotlin.math.cos(centerAltRad) * kotlin.math.sin(alt) -
                            kotlin.math.sin(centerAltRad) * kotlin.math.cos(alt) * kotlin.math.cos(delta)) / cosCenter
                        val r = if (sensorAvailable) 0.0 else Math.toRadians(SkyAzimuthSolver.rollDegrees.toDouble())
                        val sx = x * kotlin.math.cos(r) + y * kotlin.math.sin(r)
                        val sy = -x * kotlin.math.sin(r) + y * kotlin.math.cos(r)
                        if (clip && (kotlin.math.abs(sx) > halfWidth * 2 || kotlin.math.abs(sy) > halfHeight * 2)) return null
                        val rawX = size.width * (0.5 + sx / (2.0 * halfWidth)).toFloat()
                        val rawY = size.height * (0.5 - sy / (2.0 * halfHeight)).toFloat()
                        return if (manualSkyMode && !sensorAvailable && visualTrackReliable) {
                            val dx = rawX - size.width * 0.5f
                            val dy = rawY - size.height * 0.5f
                            val cs = kotlin.math.cos(visualRotation)
                            val sn = kotlin.math.sin(visualRotation)
                            Offset(
                                size.width * 0.5f + visualScale * (cs * dx - sn * dy) + visualShiftX * size.width,
                                size.height * 0.5f + visualScale * (sn * dx + cs * dy)
                            )
                        } else Offset(rawX, rawY)
                    }
                    if (showArt && figures.isNotEmpty()) {
                        SkyArt.draw(drawContext.canvas.nativeCanvas, figures, size.width, size.height) { ra, dec ->
                            val (az, alt) = com.nyxcamera.untracked.sky.SkyCatalog.horizontal(ra, dec, now, latitude, longitude)
                            project(az, alt, false)
                        }
                    }
                    val projected = com.nyxcamera.untracked.sky.SkyCatalog.stars.associate { star ->
                        val (az, alt) = com.nyxcamera.untracked.sky.SkyCatalog.horizontal(star, now, latitude, longitude)
                        star.name to project(az, alt)
                    }
                    // Draw catalog stars as actual points; brighter stars receive larger markers.
                    val starPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                        color = android.graphics.Color.WHITE
                        textSize = 9.dp.toPx()
                        setShadowLayer(3f, 0f, 0f, android.graphics.Color.BLACK)
                    }
                    projected.forEach { (name, point) ->
                        if (point != null) {
                            val star = com.nyxcamera.untracked.sky.SkyCatalog.stars.firstOrNull { it.name == name }
                            val magnitude = star?.magnitude ?: 2.5
                            val radius = (3.2f - magnitude.toFloat() * 0.65f).coerceIn(0.9f, 3.2f).dp.toPx()
                            drawCircle(Color.White, radius = radius, center = point)
                            if (magnitude <= 1.5) {
                                drawContext.canvas.nativeCanvas.drawText(
                                    name, point.x + 5.dp.toPx(), point.y - 4.dp.toPx(), starPaint
                                )
                            }
                        }
                    }
                    // Draw the complete IAU set of 88 constellations from J2000 coordinates.
                    val visibleSegments = com.nyxcamera.untracked.sky.ConstellationLines.all.mapNotNull { segment ->
                        val (az1, alt1) = com.nyxcamera.untracked.sky.SkyCatalog.horizontal(
                            segment.ra1Hours, segment.dec1Degrees, now, latitude, longitude)
                        val (az2, alt2) = com.nyxcamera.untracked.sky.SkyCatalog.horizontal(
                            segment.ra2Hours, segment.dec2Degrees, now, latitude, longitude)
                        val a = project(az1, alt1)
                        val b = project(az2, alt2)
                        if (a != null && b != null) Triple(segment.name, a, b) else null
                    }
                    visibleSegments.forEach { (_, a, b) ->
                        val d = b - a
                        val len = d.getDistance()
                        val gap = 5.dp.toPx()
                        if (len > 2 * gap) {
                            val u = d / len
                            drawLine(Color(0xCC9FD0FF), a + u * gap, b - u * gap, 1.2.dp.toPx())
                        }
                        drawCircle(Color.White, 2.dp.toPx(), a)
                        drawCircle(Color.White, 2.dp.toPx(), b)
                    }
                    // Place one label per visible constellation, near its visible linework.
                    val labelPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                        color = android.graphics.Color.rgb(255, 211, 106)
                        textSize = 10.dp.toPx()
                        setShadowLayer(3f, 0f, 1f, android.graphics.Color.BLACK)
                    }
                    val native = drawContext.canvas.nativeCanvas
                    visibleSegments.groupBy { if (it.first == "SerpensA" || it.first == "SerpensB") "Serpens" else it.first }.forEach { (rawName, segments) ->
                        val onScreen = segments.flatMap { listOf(it.second, it.third) }
                            .filter { it.x in 0f..size.width && it.y in 0f..size.height }
                        if (onScreen.isEmpty()) return@forEach
                        val centerX = onScreen.map { it.x }.average().toFloat()
                        val centerY = onScreen.map { it.y }.average().toFloat()
                        val displayName = when (rawName) {
                            "Bootes" -> "Boötes"
                            "CanesVenatici" -> "Canes Venatici"
                            "CanisMajor" -> "Canis Major"
                            "CanisMinor" -> "Canis Minor"
                            "ComaBerenices" -> "Coma Berenices"
                            "CoronaAustralis" -> "Corona Australis"
                            "CoronaBorealis" -> "Corona Borealis"
                            "LeoMinor" -> "Leo Minor"
                            "PiscisAustrinus" -> "Piscis Austrinus"
                            "TriangulumAustrale" -> "Triangulum Australe"
                            "UrsaMajor" -> "Ursa Major"
                            "UrsaMinor" -> "Ursa Minor"
                            "SerpensA", "SerpensB" -> "Serpens"
                            else -> rawName
                        }
                        labelPaint.textAlign = android.graphics.Paint.Align.CENTER
                        native.drawText(displayName.uppercase(), centerX, centerY, labelPaint)
                    }
                }
                if (skyGuide) Text(
                    "SKY GUIDE • " + (if (!sensorAvailable) "AZ ${if (azLocked) "%.0f".format(manualSkyAzimuth) + "°" else "--"} ALT ${"%.0f".format(manualSkyAltitude)}°" else "AZ ${"%.0f".format(skyAzimuth)}° ALT ${"%.0f".format(skyAltitude)}°") +
                        if (!sensorAvailable && !manualSkyMode) " • $sensorDiagnostic • ATUR ARAH"
                        else if (!locationPermissionGranted) " • IZINKAN LOKASI"
                        else if (skyLatitude == null || skyLongitude == null) " • MENUNGGU GPS"
                        else if (!sensorAvailable && visualTrackReliable) " • PELACAKAN VISUAL ${visualTrackInliers} BINTANG"
                        else if (!sensorAvailable && skyGuide) " • MENCARI POLA BINTANG"
                        else if (!sensorAvailable) " • ARAH MANUAL • TIDAK MENGIKUTI GERAKAN HP"
                        else if (sensorAccuracy == android.hardware.SensorManager.SENSOR_STATUS_UNRELIABLE) " • KOMPAS PERLU KALIBRASI"
                        else if (sensorFallback) " • SENSOR TANPA GYRO" else "",
                    color = accent, fontSize = 10.sp,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp)
                        .background(Color(0xCC000000), RoundedCornerShape(8.dp)).clickable { opticalCalibrationDialog = true }.padding(horizontal = 10.dp, vertical = 5.dp)
                )
                if (starAssist) Text(
                    "STAR FOCUS  •  KETAJAMAN $focusSharpness",
                    color = accent, fontSize = 10.sp,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(10.dp)
                        .background(Color(0xCC000000), RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 5.dp)
                )
                if (running) Text(burstCounter, color = accent, fontSize = 30.sp,
            modifier = Modifier.align(Alignment.TopStart).padding(12.dp).background(Color(0x99000000), RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 4.dp))
        if (showHistogram) Canvas(Modifier.align(Alignment.TopEnd).padding(12.dp).size(96.dp, 40.dp).background(Color(0x88000000))) {
                    val maximum = histogram.max().coerceAtLeast(1)
                    val barWidth = size.width / 32
                    histogram.forEachIndexed { index, value ->
                        val barHeight = size.height * value / maximum
                        drawRect(accent, Offset(index * barWidth, size.height - barHeight), Size(barWidth, barHeight))
                    }
                }
            }
        }

        Column(
            Modifier.fillMaxWidth().background(panel, RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(status, color = accent, fontSize = 12.sp, letterSpacing = 1.sp)
            camera?.let { current ->
                val isos = (listOf(50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800)
                    .filter { it in current.minIso..current.maxIso } + current.minIso + current.maxIso).distinct().sorted()

                if (tab == "SPEED" && current.manual) Ruler(speeds.map(::label), speed, !busy, accent, textColor) { speed = it }
                if (tab == "ISO" && current.manual) Ruler(isos.map { "$it" }, isos.indices.minBy { kotlin.math.abs(isos[it] - iso) }, !busy, accent, textColor) { iso = isos[it].toFloat() }
                if (tab == "WB") {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("AUTO WHITE BALANCE", color = accent, fontSize = 11.sp)
                            Text(
                                if (autoWb) "Aktif • kamera menentukan warna" else "Nonaktif • atur Kelvin manual",
                                color = textColor.copy(alpha = 0.75f), fontSize = 10.sp
                            )
                        }
                        Switch(
                            checked = autoWb,
                            onCheckedChange = { enabled ->
                                if (!busy) autoWb = enabled
                            },
                            enabled = !busy
                        )
                    }
                    if (!autoWb) Ruler((23..100).map { "${it * 100}" }, wb / 100 - 23, !busy, accent, textColor) {
                        wb = (it + 23) * 100
                    }
                }
                if (tab == "FOCUS" && current.minFocus > 0f) Ruler(List(41) { if (it == 0) "∞" else "%.2f".format(current.minFocus * it / 40) }, (focus / current.minFocus * 40).roundToInt(), !busy, accent, textColor) { focus = current.minFocus * it / 40 }
                if (tab == "FOCUS" && starAssist) Text("Arahkan ke bintang terang; titik bertanda membantu menemukan bintang. Geser fokus sampai nilai ketajaman mencapai puncak.", color = textColor.copy(alpha = 0.8f), fontSize = 11.sp)

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    chip("WB", if (autoWb) "AUTO" else if (current.exactKelvin) "$wb" else "≈$wb", tab == "WB") { tab = "WB" }
                    chip("SPEED", if (current.manual) label(speeds[speed]) else "AUTO", tab == "SPEED") { tab = "SPEED" }
                    chip("ISO", if (current.manual) "${iso.toInt()}" else "AUTO", tab == "ISO") { tab = "ISO" }
                    chip("FOCUS", if (current.minFocus == 0f) "TETAP" else if (focus == 0f) "∞" else "%.1f".format(focus), tab == "FOCUS") { tab = "FOCUS" }
                }

                val count = current.frames(speeds[speed])
                Text(
                    (if (!untrackedMode) "MODE KAMERA BIASA" else if (!current.manual) "UNTRACKED • AUTO • $count frame" else if (count == 1) "UNTRACKED • 1 frame" else "UNTRACKED • STACKING $count frame") +
                        " • maks sensor ${"%.2f".format(current.maxExposure)}s",
                    color = textColor, fontSize = 11.sp
                )

                val shoot by rememberUpdatedState<() -> Unit>({
                    if (!busy && status != "Menyiapkan…") {
                                    busy = true
                                    current.align = align
                                    scope.launch {
                                        try {
                                            for (seconds in timer downTo 1) {
                                                status = "Timer $seconds"
                                                delay(1000)
                                            }
                                            val exposureMs = (speeds[speed] * 1000).toInt().coerceAtLeast(1)
                                            val spin = launch {
                                                ring.snapTo(0f)
                                                ring.animateTo(1f, tween(exposureMs, easing = LinearEasing))
                                            }
                                            status = withContext(Dispatchers.IO) {
                                                if (untrackedMode) current.capture(speeds[speed], iso.toInt(), focus, brighten, true) { frame, total ->
                                                    Handler(Looper.getMainLooper()).post {
                                                        status = if (frame >= total) "Memproses…" else "Frame $frame/$total, jangan gerakkan HP"
                                                    }
                                                } else if (current.canSnap(speeds[speed])) current.snap(speeds[speed], iso.toInt(), focus)
                                                else current.capture(speeds[speed], iso.toInt(), focus, brighten) { frame, total ->
                                                    Handler(Looper.getMainLooper()).post { status = "Mode biasa • frame $frame/$total" }
                                                }
                                            }
                                            spin.cancel()
                                            ring.snapTo(0f)
                                            current.lastSavedUri?.let { uri ->
                                                lastPhotoUri = uri
                                                prefs.edit().putString("last_saved_uri", uri.toString()).apply()
                                            }
                                            current.thumbnail?.let { source ->
                                                val preview = source.copy(Bitmap.Config.ARGB_8888, false)
                                                withContext(Dispatchers.IO) {
                                                    java.io.File(context.filesDir, "last_photo_preview.jpg").outputStream().use { output ->
                                                        preview.compress(Bitmap.CompressFormat.JPEG, 88, output)
                                                    }
                                                }
                                                val old = lastPhoto
                                                lastPhoto = preview
                                                if (old !== preview && old?.isRecycled == false) old.recycle()
                                            }
                                        } catch (error: Exception) {
                                            status = "Gagal memotret: ${error.message ?: "coba lagi"}"
                                        } finally {
                                            ring.snapTo(0f)
                                            busy = false
                                        }
                                    }
                                }
                })
                // Burst berwaktu: tiap foto memakai pengaturan Pro yang sedang dipilih.
                val startBurst by rememberUpdatedState<() -> Unit>({
                    if (!busy && status != "Menyiapkan…") {
                        busy = true
                        running = true
                        holding.set(true)
                        current.align = align
                        val total = counts[countIndex]
                        scope.launch {
                            try {
                                for (seconds in timer downTo 1) {
                                    if (!holding.get()) break
                                    status = "Timer $seconds"
                                    delay(1000)
                                }
                                var done = 0
                                while (holding.get() && camera === current && (total == 0 || done < total)) {
                                    val start = System.currentTimeMillis()
                                    status = "Foto ${done + 1}/${if (total == 0) "∞" else "$total"} • ketuk rana untuk berhenti"
                                    val label = status
                                    burstCounter = "$done/${if (total == 0) "∞" else "$total"}"
                                    val spin = launch {
                                        ring.snapTo(0f)
                                        ring.animateTo(1f, tween((speeds[speed] * 1000).toInt().coerceAtLeast(300), easing = LinearEasing))
                                    }
                                    val result = withContext(Dispatchers.IO) {
                                        if (!untrackedMode) {
                                            if (current.canSnap(speeds[speed])) current.snap(speeds[speed], iso.toInt(), focus)
                                            else current.capture(speeds[speed], iso.toInt(), focus, brighten) { frame, frames ->
                                                Handler(Looper.getMainLooper()).post { if (running) status = "Mode biasa • frame $frame/$frames" }
                                            }
                                        } else current.capture(speeds[speed], iso.toInt(), focus, brighten, true) { frame, frames ->
                                            Handler(Looper.getMainLooper()).post { if (running) status = "$label • frame $frame/$frames" }
                                        }
                                    }
                                    // Selesaikan satu putaran penuh sebelum lanjut.
                                    if (result.startsWith("Gagal")) spin.cancel() else spin.join()
                                    if (result.startsWith("Gagal")) { status = "$result (setelah $done foto)"; return@launch }
                                    done++
                                    burstCounter = "$done/${if (total == 0) "∞" else "$total"}"
                                    current.lastSavedUri?.let { lastPhotoUri = it; prefs.edit().putString("last_saved_uri", it.toString()).apply() }
                                    current.thumbnail?.let { lastPhoto = it.copy(Bitmap.Config.ARGB_8888, false) }
                                    // Jeda dihitung dari awal foto sebelumnya.
                                    while (holding.get() && (total == 0 || done < total) && System.currentTimeMillis() - start < interval * 1000L) delay(100)
                                }
                                ring.snapTo(0f)
                                status = "Burst selesai: $done foto"
                            } finally {
                                running = false
                                busy = false
                            }
                        }
                    }
                })

                // Rana selalu tepat di tengah layar; thumbnail ditumpangkan di sebelah kanannya.
                Box(
                    Modifier.fillMaxWidth().height(94.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        Modifier.size(90.dp).align(Alignment.Center),
                        contentAlignment = Alignment.Center
                    ) {
                        // Saat burst, kotak di tengah menandakan ketuk untuk berhenti.
                        if (running) Box(Modifier.size(22.dp).background(Color.Black, RoundedCornerShape(4.dp)).zIndex(1f))
                        // Waktu eksposur habis tetapi foto masih diproses: tampilkan putaran loading.
                        if (busy && ring.value >= 1f) CircularProgressIndicator(Modifier.fillMaxSize(), color = accent, strokeWidth = 5.dp)
                        Canvas(Modifier.fillMaxSize()) {
                            if (ring.value < 1f) drawArc(accent, -90f, 360f * ring.value, false,
                                style = androidx.compose.ui.graphics.drawscope.Stroke(5.dp.toPx()))
                        }
                        Box(
                            Modifier.size(72.dp).border(4.dp, textColor, CircleShape).padding(8.dp)
                                .background(if (busy) Color.Gray else accent, CircleShape)
                                .pointerInput(Unit) {
                                    detectTapGestures(
                                                                                onTap = { if (running) holding.set(false) else if (timed) startBurst() else shoot() }
                                    )
                                }
                        )
                    }

                    lastPhoto?.let { photo ->
                    Box(
                        Modifier.align(Alignment.CenterStart).padding(start = 20.dp)
                            .size(56.dp)
                            .border(
                                if (lastPhoto != null) 2.dp else 0.dp,
                                if (lastPhoto != null) accent else Color.Transparent,
                                CircleShape
                            )
                            .clip(CircleShape)
                            .background(Color(0xCC12141B))
                    ) {
                            Image(
                                bitmap = photo.asImageBitmap(),
                                contentDescription = "Buka foto terakhir di Galeri",
                                modifier = Modifier.fillMaxSize()
                                    .clickable(enabled = lastPhotoUri != null && !busy) {
                                        val uri = lastPhotoUri
                                        if (uri != null) {
                                            try {
                                                val mime = context.contentResolver.getType(uri) ?: "image/*"
                                                val viewIntent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                context.startActivity(Intent.createChooser(viewIntent, "Buka foto dengan"))
                                            } catch (_: Exception) {
                                                status = "Foto tidak dapat dibuka"
                                            }
                                        }
                                    },
                                contentScale = ContentScale.Crop
                            )
                    }
                    }
                }
            }
        }
    }
}

@Composable
private fun Ruler(labels: List<String>, index: Int, enabled: Boolean, accent: Color, text: Color, onIndex: (Int) -> Unit) {
    val current by rememberUpdatedState(index)
    val change by rememberUpdatedState(onIndex)
    var drag by remember { mutableFloatStateOf(0f) }
    val step = with(androidx.compose.ui.platform.LocalDensity.current) { 14.dp.toPx() }
    val state = rememberDraggableState { delta ->
        drag -= delta
        val moved = (drag / step).toInt()
        if (moved != 0) {
            drag -= moved * step
            change((current + moved).coerceIn(0, labels.lastIndex))
        }
    }
    Column(Modifier.fillMaxWidth().draggable(state, Orientation.Horizontal, enabled), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            Text(labels.getOrElse(index - 5) { "" }, color = text.copy(alpha = 0.6f), fontSize = 13.sp)
            Text(labels[index.coerceIn(labels.indices)], color = accent, fontSize = 17.sp)
            Text(labels.getOrElse(index + 5) { "" }, color = text.copy(alpha = 0.6f), fontSize = 13.sp)
        }
        Canvas(Modifier.fillMaxWidth().height(40.dp)) {
            val middle = size.width / 2
            for (i in labels.indices) {
                val x = middle + (i - index) * step
                if (i != index && x in 0f..size.width) {
                    val fade = 1f - 0.8f * kotlin.math.abs(x - middle) / middle
                    drawLine(text.copy(alpha = fade), Offset(x, size.height * 0.25f), Offset(x, size.height * 0.8f), 2.dp.toPx())
                }
            }
            drawLine(accent, Offset(middle, 0f), Offset(middle, size.height), 3.dp.toPx())
        }
    }
}
