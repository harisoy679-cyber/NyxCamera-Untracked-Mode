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
import androidx.compose.foundation.border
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

private val Accent = Color(0xFFFFC627)
private val Background = Color(0xFF050505)
private val Panel = Color(0xFF12141B)
private val MainText = Color(0xFFEDEAE3)
private val MutedText = Color(0xFF96989D)

class MainActivity : ComponentActivity() {
    private var granted by mutableStateOf(false)
    private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!granted) ask.launch(Manifest.permission.CAMERA)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Accent,
                onPrimary = Color.Black,
                background = Background,
                surface = Panel
            )) {
                if (granted) UntrackedScreen()
                else Box(Modifier.fillMaxSize().background(Background), contentAlignment = Alignment.Center) {
                    Button(onClick = { ask.launch(Manifest.permission.CAMERA) }) {
                        Text("IZINKAN KAMERA")
                    }
                }
            }
        }
    }
}

@Composable
private fun UntrackedScreen() {
    val scope = rememberCoroutineScope()
    var controller by remember { mutableStateOf<CameraController?>(null) }
    var status by remember { mutableStateOf("Menyiapkan kamera…") }
    var iso by remember { mutableFloatStateOf(800f) }
    var focus by remember { mutableFloatStateOf(0f) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var result by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        onDispose {
            controller?.close()
            controller = null
        }
    }

    Column(
        Modifier.fillMaxSize().background(Background).systemBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("NYXCAMERA", color = MainText, fontSize = 19.sp, letterSpacing = 1.5.sp)
                Text("UNTRACKED MODE", color = Accent, fontSize = 10.sp, letterSpacing = 2.5.sp)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("ASTROPHOTO", color = MutedText, fontSize = 9.sp, letterSpacing = 1.4.sp)
                Text("RAW SESSION", color = Accent, fontSize = 11.sp)
            }
        }

        Box(
            Modifier.fillMaxWidth().aspectRatio(4f / 3f).background(Color.Black, RoundedCornerShape(8.dp))
                .border(1.dp, Color(0xFF292B30), RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center
        ) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).also { view ->
                        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                                try {
                                    val cam = CameraController(ctx)
                                    controller = cam
                                    cam.align = true
                                    cam.open(surface) { message -> status = message }
                                } catch (e: Exception) {
                                    status = "Kamera gagal: ${e.message}"
                                }
                            }
                            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
                            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                controller?.close()
                                controller = null
                                return true
                            }
                            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                        }
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
            Text(
                "LIVE VIEW  •  4:3",
                Modifier.align(Alignment.TopStart).padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(4.dp)).padding(horizontal = 7.dp, vertical = 4.dp),
                color = Color.White.copy(alpha = 0.75f), fontSize = 9.sp, letterSpacing = 1.sp
            )
        }

        Spacer(Modifier.height(10.dp))
        Row(
            Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("MODE PEMOTRETAN", color = MutedText, fontSize = 9.sp, letterSpacing = 1.sp)
                Text("UNTRACKED • 10 DETIK", color = Accent, fontSize = 13.sp)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("FORMAT", color = MutedText, fontSize = 9.sp, letterSpacing = 1.sp)
                Text(when { controller?.raw != true -> "RAW TIDAK TERSEDIA"; controller?.manual != true -> "MANUAL TIDAK DIDUKUNG"; else -> "DNG / RAW" }, color = MainText, fontSize = 11.sp)
            }
        }

        Spacer(Modifier.height(8.dp))
        Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("ISO", color = MainText, fontSize = 12.sp, modifier = Modifier.width(48.dp))
                Slider(
                    value = iso,
                    onValueChange = { iso = it },
                    valueRange = (controller?.minIso ?: 100).toFloat()..(controller?.maxIso ?: 3200).toFloat().coerceAtLeast((controller?.minIso ?: 100).toFloat() + 1f),
                    modifier = Modifier.weight(1f)
                )
                Text(iso.toInt().toString(), color = Accent, fontSize = 12.sp, modifier = Modifier.width(48.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("FOKUS", color = MainText, fontSize = 12.sp, modifier = Modifier.width(48.dp))
                val maxFocus = (controller?.minFocus ?: 0f).coerceAtLeast(0.01f)
                Slider(value = focus.coerceIn(0f, maxFocus), onValueChange = { focus = it }, valueRange = 0f..maxFocus, modifier = Modifier.weight(1f))
                Text(if (focus == 0f) "AF" else "%.1f".format(focus), color = Accent, fontSize = 12.sp, modifier = Modifier.width(48.dp))
            }
        }

        Spacer(Modifier.height(10.dp))
        Button(
            enabled = !busy && controller?.raw == true && controller?.manual == true,
            onClick = {
                val cam = controller ?: return@Button
                busy = true
                result = ""
                progress = "Memulai sesi…"
                scope.launch {
                    val message = withContext(Dispatchers.IO) {
                        cam.capture(10.0, iso.toInt(), focus, true) { frame, total ->
                            scope.launch { progress = "FRAME $frame / $total" }
                        }
                    }
                    result = message
                    progress = ""
                    busy = false
                }
            },
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(8.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Color.Black, disabledContainerColor = Color(0xFF49443A))
        ) {
            Text(if (busy) "MENGAMBIL…  $progress" else "MULAI SESI 10 DETIK", fontSize = 14.sp, letterSpacing = 1.sp)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            when {
                result.isNotBlank() -> result
                status == "Siap" -> "SIAP • KAMERA RAW AKTIF"
                else -> status
            },
            color = if (result.startsWith("Gagal")) Color(0xFFFF7777) else MutedText,
            fontSize = 10.sp,
            maxLines = 2
        )
    }
}
