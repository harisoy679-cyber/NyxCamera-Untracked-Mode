package com.nyxcamera.untracked

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.nyxcamera.untracked.camera.CameraController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Gold = Color(0xFFE4B84B)
private val Bg = Color(0xFF090B10)

class MainActivity : ComponentActivity() {
    private var granted by mutableStateOf(false)
    private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!granted) ask.launch(Manifest.permission.CAMERA)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Gold, background = Bg, surface = Color(0xFF171A22))) {
                if (granted) UntrackedScreen() else Box(Modifier.fillMaxSize().background(Bg), Alignment.Center) {
                    Button(onClick = { ask.launch(Manifest.permission.CAMERA) }) { Text("Izinkan kamera") }
                }
            }
        }
    }
}

@Composable
private fun UntrackedScreen() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var controller by remember { mutableStateOf<CameraController?>(null) }
    var texture by remember { mutableStateOf<TextureView?>(null) }
    var status by remember { mutableStateOf("Menyiapkan kamera…") }
    var iso by remember { mutableFloatStateOf(800f) }
    var focus by remember { mutableFloatStateOf(0f) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var result by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        onDispose { controller?.close(); controller = null }
    }
    Column(Modifier.fillMaxSize().background(Bg).padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("NYXCAMERA", color = Color.White, fontSize = 21.sp)
        Text("UNTRACKED MODE", color = Gold, fontSize = 12.sp, letterSpacing = 3.sp)
        Spacer(Modifier.height(12.dp))
        AndroidView(
            factory = { ctx ->
                TextureView(ctx).also { view ->
                    texture = view
                    view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                            try {
                                val cam = CameraController(ctx)
                                controller = cam
                                cam.align = true
                                cam.open(surface) { msg -> status = msg }
                            } catch (e: Exception) { status = "Kamera gagal: ${e.message}" }
                        }
                        override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
                        override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean {
                            controller?.close(); controller = null
                            return true
                        }
                        override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
                    }
                }
            },
            modifier = Modifier.fillMaxWidth().weight(1f).background(Color.Black),
            update = {}
        )
        Spacer(Modifier.height(10.dp))
        Text("Sesi tetap: 10 detik maksimum", color = Gold, fontSize = 14.sp)
        Text("RAW/DNG: ${if (controller?.raw == true) "tersedia" else "tidak didukung"}  •  ISO ${iso.toInt()}", color = Color.LightGray, fontSize = 12.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("ISO", color = Color.White, modifier = Modifier.width(40.dp))
            Slider(value = iso, onValueChange = { iso = it }, valueRange = (controller?.minIso ?: 100).toFloat()..(controller?.maxIso ?: 3200).toFloat(), modifier = Modifier.weight(1f))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Fokus", color = Color.White, modifier = Modifier.width(40.dp))
            Slider(value = focus, onValueChange = { focus = it }, valueRange = 0f..(controller?.minFocus ?: 0f).coerceAtLeast(0.01f), modifier = Modifier.weight(1f))
        }
        Button(
            enabled = !busy && controller != null,
            onClick = {
                val cam = controller ?: return@Button
                busy = true; result = ""; progress = "Mulai sesi…"
                scope.launch {
                    val message = withContext(Dispatchers.IO) {
                        if (!cam.raw) "Perangkat tidak menyediakan RAW/DNG"
                        else cam.capture(10.0, iso.toInt(), focus, true) { n, total ->
                            progress = "Frame $n/$total"
                        }
                    }
                    result = message
                    progress = ""
                    busy = false
                }
            },
            modifier = Modifier.fillMaxWidth().height(54.dp),
            shape = RoundedCornerShape(14.dp)
        ) { Text(if (busy) "MENGAMBIL… $progress" else "MULAI SESI 10 DETIK", fontSize = 15.sp) }
        Text(if (result.isNotBlank()) result else status, color = if (result.startsWith("Gagal")) Color(0xFFFF7777) else Color.LightGray, fontSize = 11.sp)
    }
}
