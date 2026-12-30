package com.nyxcamera.untracked

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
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

private val Accent = Color(0xFFFFC627)
private val MainText = Color(0xFFEDEAE3)
private val Panel = Color(0xFF12141B)
private val Muted = Color(0xFF96989D)
private val Speeds = listOf(1/30.0, 1/15.0, 1/8.0, 0.25, 0.5, 1.0)
private fun speedLabel(value: Double) = if (value < 1.0) "1/${(1/value).roundToInt()}" else "${value.toInt()}s"

class MainActivity : ComponentActivity() {
    private var granted by mutableStateOf(false)
    private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!granted) ask.launch(Manifest.permission.CAMERA)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, onPrimary = Color.Black, secondaryContainer = Color(0xFF3A3010))) {
                if (granted) NyxCameraScreen() else Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                    Button(onClick = { ask.launch(Manifest.permission.CAMERA) }) { Text("Izinkan kamera") }
                }
            }
        }
    }
}

@Composable
private fun NyxCameraScreen() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val lifecycleOwner = context as LifecycleOwner
    val scope = rememberCoroutineScope()
    var camera by remember { mutableStateOf<CameraController?>(null) }
    var texture by remember { mutableStateOf<TextureView?>(null) }
    var activeSurface by remember { mutableStateOf<SurfaceTexture?>(null) }
    var status by remember { mutableStateOf("Menyiapkan…") }
    var busy by remember { mutableStateOf(false) }
    var speedTab by remember { mutableStateOf("SPEED") }
    var iso by remember { mutableFloatStateOf(800f) }
    var focus by remember { mutableFloatStateOf(0f) }
    var wb by remember { mutableIntStateOf(5500) }
    var grid by remember { mutableStateOf(true) }
    var histogramVisible by remember { mutableStateOf(true) }
    var night by remember { mutableStateOf(false) }
    var align by remember { mutableStateOf(true) }
    var timer by remember { mutableIntStateOf(0) }
    var settings by remember { mutableStateOf(false) }
    var histogram by remember { mutableStateOf(IntArray(32)) }
    val ring = remember { Animatable(0f) }
    val accent = if (night) Color(0xFFFF3B30) else Accent
    val textColor = if (night) Color(0xFFB0261E) else MainText

    fun openCamera(surface: SurfaceTexture) {
        if (activeSurface === surface && camera != null) return
        camera?.close()
        activeSurface = surface
        val fresh = CameraController(context)
        camera = fresh
        status = "Menghubungkan kamera…"
        try {
            fresh.open(surface) { message ->
                Handler(Looper.getMainLooper()).post { if (camera === fresh) status = message }
            }
        } catch (error: Exception) {
            status = "Kamera gagal: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    camera?.close(); camera = null; activeSurface = null; status = "Kamera dijeda"
                }
                Lifecycle.Event.ON_RESUME -> texture?.takeIf { it.isAvailable }?.surfaceTexture?.let { openCamera(it) }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer); camera?.close(); camera = null }
    }

    LaunchedEffect(texture) {
        while (true) {
            texture?.takeIf { it.isAvailable }?.getBitmap(160, 120)?.let { bitmap ->
                val bins = IntArray(32)
                for (y in 0 until 120) for (x in 0 until 160) {
                    val c = bitmap.getPixel(x, y)
                    val l = (android.graphics.Color.red(c)*3 + android.graphics.Color.green(c)*6 + android.graphics.Color.blue(c))/10
                    bins[(l/8).coerceIn(0,31)]++
                }
                histogram = bins
                bitmap.recycle()
            }
            delay(500)
        }
    }
    LaunchedEffect(speedTab, iso, focus, wb, busy) {
        camera?.kelvin = wb
        if (!busy) camera?.updatePreview(Speeds[5], iso.toInt(), focus)
    }

    @Composable fun chip(title: String, value: String, selected: Boolean, action: () -> Unit) {
        Column(Modifier.clickable(enabled = !busy, onClick = action).padding(horizontal = 8.dp, vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, color = if (selected) accent else textColor, fontSize = 10.sp, letterSpacing = .5.sp)
            Text(value, color = if (selected) accent else textColor, fontSize = 14.sp)
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            chip("SETELAN", "⚙", settings) { settings = true }
            chip("TIMER", if (timer == 0) "OFF" else "${timer}s", timer > 0) { timer = when(timer) { 0 -> 2; 2 -> 5; 5 -> 10; else -> 0 } }
            chip("FORMAT", if (camera?.raw == true) "DNG" else "RAW", false) { }
            chip("MODE", "UNTRACKED", true) { }
        }

        if (settings) Dialog(onDismissRequest = { settings = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding().verticalScroll(rememberScrollState()).padding(20.dp)) {
                Text("‹  Pengaturan", color = textColor, fontSize = 22.sp, modifier = Modifier.fillMaxWidth().clickable { settings = false }.padding(vertical = 8.dp))
                @Composable fun section(title: String) { Text(title, color = accent, fontSize = 13.sp, modifier = Modifier.padding(top = 24.dp, bottom = 4.dp)) }
                @Composable fun item(title: String, note: String, value: String, action: () -> Unit) {
                    Row(Modifier.fillMaxWidth().clickable(onClick = action).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) { Text(title, color = textColor, fontSize = 16.sp); Text(note, color = textColor.copy(alpha=.55f), fontSize = 12.sp) }
                        Text(value, color = accent, fontSize = 14.sp)
                    }
                }
                section("PEMOTRETAN")
                item("Mode pemotretan", "Satu sesi RAW dengan durasi total maksimal 10 detik", "UNTRACKED") {}
                item("Timer", "Jeda sebelum sesi dimulai", if (timer == 0) "OFF" else "$timer detik") { timer = when(timer) { 0 -> 2; 2 -> 5; 5 -> 10; else -> 0 } }
                item("Penyelarasan bintang", "Aktifkan koreksi pergeseran bintang antar-frame", if (align) "AKTIF" else "MATI") { align = !align }
                section("TAMPILAN")
                item("Grid 3×3", "Garis bantu komposisi", if (grid) "AKTIF" else "MATI") { grid = !grid }
                item("Histogram", "Sebaran terang dan gelap live view", if (histogramVisible) "AKTIF" else "MATI") { histogramVisible = !histogramVisible }
                item("Mode malam", "Warna merah untuk adaptasi mata", if (night) "AKTIF" else "MATI") { night = !night }
                section("KAMERA")
                camera?.let { current -> item("Info perangkat", "RAW: ${if(current.raw) "ya" else "tidak"} • Manual: ${if(current.manual) "ya" else "tidak"} • ISO ${current.minIso}–${current.maxIso} • Shutter maks ${"%.2f".format(current.maxExposure)}s", "") {} }
            }
        }

        Box(Modifier.weight(1f).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.aspectRatio(3f/4f).clip(RoundedCornerShape(20.dp))) {
                AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx ->
                    TextureView(ctx).apply {
                        texture = this
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = openCamera(surface)
                            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
                            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                if (activeSurface === surface) { camera?.close(); camera = null; activeSurface = null }
                                texture = null; status = "Menyiapkan…"; return true
                            }
                            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                        }
                    }
                })
                Canvas(Modifier.fillMaxSize()) {
                    if (grid) for (i in 1..2) {
                        drawLine(textColor.copy(alpha=.25f), Offset(size.width*i/3,0f), Offset(size.width*i/3,size.height))
                        drawLine(textColor.copy(alpha=.25f), Offset(0f,size.height*i/3), Offset(size.width,size.height*i/3))
                    }
                }
                if (histogramVisible) Canvas(Modifier.align(Alignment.TopEnd).padding(12.dp).size(96.dp,40.dp).background(Color(0x88000000))) {
                    val max = histogram.max().coerceAtLeast(1); val bar = size.width/32
                    histogram.forEachIndexed { i,v -> drawRect(accent, Offset(i*bar,size.height-size.height*v/max), androidx.compose.ui.geometry.Size(bar,size.height*v/max)) }
                }
                Text("UNTRACKED  •  10 DETIK  •  DNG", color = accent, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomCenter).padding(10.dp).background(Color(0xCC000000), RoundedCornerShape(8.dp)).padding(horizontal=10.dp, vertical=5.dp))
            }
        }

        Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(topStart=24.dp, topEnd=24.dp)).padding(horizontal=12.dp, vertical=8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(status, color = accent, fontSize = 12.sp, letterSpacing = 1.sp)
            camera?.let { current ->
                val isoValues = (listOf(50,64,80,100,125,160,200,250,320,400,500,640,800,1000,1250,1600,2000,2500,3200,4000,5000,6400,8000,10000,12800).filter { it in current.minIso..current.maxIso } + current.minIso + current.maxIso).distinct().sorted()
                when (speedTab) {
                    "ISO" -> Ruler(isoValues.map { "$it" }, isoValues.indices.minByOrNull { kotlin.math.abs(isoValues[it]-iso.toInt()) } ?: 0, !busy, accent, textColor) { iso = isoValues[it].toFloat() }
                    "FOCUS" -> if (current.minFocus > 0f) Ruler(List(41) { if(it==0) "∞" else "%.2f".format(current.minFocus*it/40) }, (focus/current.minFocus*40).roundToInt().coerceIn(0,40), !busy, accent, textColor) { focus=current.minFocus*it/40 }
                    "WB" -> Ruler((23..100).map { "${it*100}" }, wb/100-23, !busy, accent, textColor) { wb=(it+23)*100 }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.SpaceEvenly) {
                    chip("WB", "$wb K", speedTab=="WB") { speedTab="WB" }
                    chip("SPEED", "10s", speedTab=="SPEED") { speedTab="SPEED" }
                    chip("ISO", "${iso.toInt()}", speedTab=="ISO") { speedTab="ISO" }
                    chip("FOCUS", if(focus==0f) "∞" else "%.1f".format(focus), speedTab=="FOCUS") { speedTab="FOCUS" }
                }
                Text("SESI RAW • MAKSIMAL 10 DETIK • ${if(current.manual) "SENSOR MANUAL" else "KONTROL MANUAL TIDAK TERSEDIA"}", color=textColor, fontSize=11.sp)
            }
            Button(
                enabled = !busy && camera?.raw == true && camera?.manual == true,
                onClick = {
                    val current = camera ?: return@Button
                    busy = true
                    scope.launch {
                        try {
                            for (remaining in timer downTo 1) { status = "Timer $remaining"; delay(1000) }
                            ring.snapTo(0f)
                            val animation = launch { ring.animateTo(1f, tween(10_000, easing=LinearEasing)) }
                            status = withContext(Dispatchers.IO) {
                                current.align = align
                                current.capture(10.0, iso.toInt(), focus, true) { frame,total ->
                                    Handler(Looper.getMainLooper()).post { status = "Frame $frame/$total • jangan gerakkan HP" }
                                }
                            }
                            animation.cancel(); ring.snapTo(0f)
                        } catch (error: Exception) { status = "Gagal: ${error.message ?: "coba lagi"}" }
                        finally { busy=false; ring.snapTo(0f) }
                    }
                },
                modifier = Modifier.fillMaxWidth().height(58.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor=accent, contentColor=Color.Black, disabledContainerColor=Color(0xFF49443A))
            ) { Text(if (busy) "MENGAMBIL SESI RAW…" else "MULAI SESI UNTRACKED 10 DETIK", fontSize=14.sp, letterSpacing=.6.sp) }
            Spacer(Modifier.height(6.dp))
            Box(Modifier.fillMaxWidth().height(5.dp).clip(CircleShape).background(Color(0xFF292B30))) {
                Box(Modifier.fillMaxWidth(ring.value).fillMaxHeight().background(accent, CircleShape))
            }
        }
    }
}

@Composable
private fun Ruler(labels: List<String>, index: Int, enabled: Boolean, accent: Color, text: Color, onIndex: (Int)->Unit) {
    val current by rememberUpdatedState(index)
    val change by rememberUpdatedState(onIndex)
    var drag by remember { mutableFloatStateOf(0f) }
    val step = with(androidx.compose.ui.platform.LocalDensity.current) { 14.dp.toPx() }
    val state = rememberDraggableState { delta ->
        drag -= delta
        val moved = (drag/step).toInt()
        if (moved != 0) { drag -= moved*step; change((current+moved).coerceIn(0,labels.lastIndex)) }
    }
    Column(Modifier.fillMaxWidth().draggable(state, Orientation.Horizontal, enabled), horizontalAlignment=Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.SpaceEvenly) {
            Text(labels.getOrElse(index-5) { "" }, color=text.copy(alpha=.6f), fontSize=13.sp)
            Text(labels[index.coerceIn(labels.indices)], color=accent, fontSize=17.sp)
            Text(labels.getOrElse(index+5) { "" }, color=text.copy(alpha=.6f), fontSize=13.sp)
        }
        Canvas(Modifier.fillMaxWidth().height(40.dp)) {
            val middle=size.width/2
            for (i in labels.indices) {
                val x=middle+(i-index)*step
                if (i!=index && x in 0f..size.width) drawLine(text.copy(alpha=1f-.8f*kotlin.math.abs(x-middle)/middle), Offset(x,size.height*.25f), Offset(x,size.height*.8f), 2.dp.toPx())
            }
            drawLine(accent, Offset(middle,0f), Offset(middle,size.height), 3.dp.toPx())
        }
    }
}
