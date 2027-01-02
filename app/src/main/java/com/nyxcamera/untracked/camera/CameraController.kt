package com.nyxcamera.untracked.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.hardware.camera2.*
import android.media.*
import android.os.*
import android.provider.MediaStore
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import android.util.Size
import android.view.Surface
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.roundToInt

@SuppressLint("MissingPermission")
class CameraController(private val context: Context, lens: Int = 0) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    // Urutkan kamera belakang berdasarkan resolusi RAW tertinggi agar lensa utama
    // beresolusi terbesar menjadi pilihan pertama (default).
    private fun maxOutputArea(cameraId: String): Long {
        val characteristics = manager.getCameraCharacteristics(cameraId)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return 0L
        val rawSizes = (map.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList() ?: emptyList()) +
            (map.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR)?.toList() ?: emptyList())
        val sizes = if (rawSizes.isNotEmpty()) rawSizes else
            (map.getOutputSizes(ImageFormat.JPEG) ?: emptyArray()).toList()
        return sizes.maxOfOrNull { it.width.toLong() * it.height.toLong() } ?: 0L
    }

    private val ids = manager.cameraIdList.filter {
        manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
    }.ifEmpty { manager.cameraIdList.toList() }
        .sortedByDescending { maxOutputArea(it) }
    init { require(ids.isNotEmpty()) { "Perangkat tidak memiliki kamera yang dapat digunakan" } }
    val lenses = ids.size
    private val id = ids[Math.floorMod(lens, ids.size)]
    var kelvin = 5500
    @Volatile var autoWhiteBalance = true
    @Volatile var thumbnail: Bitmap? = null
    // Penyimpanan di latar belakang: maksimal 2 foto menunggu agar memori aman.
    @Volatile var onSaved: ((String) -> Unit)? = null
    private val saver = java.util.concurrent.Executors.newSingleThreadExecutor()
    // Pool permanen untuk merge RAW; setiap worker memiliki rentang baris acc yang terpisah.
    private val mergeCores = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
    private val mergePool = java.util.concurrent.Executors.newFixedThreadPool(mergeCores)
    private val slots = java.util.concurrent.Semaphore(2)
    @Volatile var lastSavedUri: Uri? = null
    private var transform: android.hardware.camera2.params.ColorSpaceTransform? = null
    var align = true
    val force = true
    private var stars = listOf<Pair<Int, Int>>()
    private var dx = 0
    private var dy = 0
    private var rotationRadians = 0.0
    private val chars = manager.getCameraCharacteristics(id)
    private val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
    private val postProcessing = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in caps
    private val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!

    // Derive the guide field of view from the active physical camera, rather than
    // assuming every phone lens has the same 64° × 48° coverage.
    private val measuredFov: Pair<Double, Double> = run {
        val physical = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull()?.toDouble()
        if (physical != null && focal != null && focal > 0.0) {
            fun angle(mm: Double) = Math.toDegrees(2.0 * kotlin.math.atan(mm / (2.0 * focal)))
            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val sensorWidth = physical.width.toDouble()
            val sensorHeight = physical.height.toDouble()
            if (sensorOrientation == 90 || sensorOrientation == 270) {
                angle(sensorHeight) to angle(sensorWidth)
            } else {
                angle(sensorWidth) to angle(sensorHeight)
            }
        } else {
            64.0 to 48.0 // Explicit approximate fallback when metadata is missing.
        }
    }
    val horizontalFieldOfViewDegrees: Double get() = measuredFov.first
    val verticalFieldOfViewDegrees: Double get() = measuredFov.second

    val manual = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps
    private val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    private val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val maxExposure = (expRange?.upper ?: 100_000_000L) / 1e9
    val minIso = isoRange?.lower ?: 100
    val maxIso = isoRange?.upper ?: 800
    val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    // false berarti Kelvin hanya dipetakan ke preset terdekat.
    val exactKelvin get() = postProcessing && chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) != null
    val raw = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps &&
        (map.getOutputSizes(ImageFormat.RAW_SENSOR)?.isNotEmpty() == true ||
            map.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR)?.isNotEmpty() == true)

    private val thread = HandlerThread("cam").apply { start() }
    private val handler = Handler(thread.looper)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var preview: Surface? = null
    @Volatile private var closed = false
    private val images = LinkedBlockingQueue<Image>()

    private var rejected = Double.MAX_VALUE

    fun frames(seconds: Double) = if (manual) ceil(seconds / minOf(maxExposure, 1.0) - 1e-6).toInt().coerceAtLeast(1) else 16

    private var jpegReader: ImageReader? = null
    private val jpegs = LinkedBlockingQueue<Image>()

    fun open(texture: SurfaceTexture, onState: (String) -> Unit) {
        check(!closed) { "CameraController sudah ditutup; buat controller baru" }
        val format = if (raw) ImageFormat.RAW_SENSOR else ImageFormat.JPEG
        // Gunakan ukuran sensor RAW terbesar yang benar-benar dilaporkan perangkat.
        // Gabungkan regular dan high-resolution outputs, lalu hilangkan duplikasi.
        val sizes = ((map.getOutputSizes(format) ?: emptyArray()).toList() +
            (map.getHighResolutionOutputSizes(format) ?: emptyArray()).toList())
            .distinctBy { it.width to it.height }
        // Perkiraan byte per piksel saat stacking: RAW 8, JPEG 20. Sisakan ruang untuk aplikasi.
        val limit = Runtime.getRuntime().maxMemory() * 6 / 10 / (if (raw) 8 else 20)
        val fitting = sizes.filter { it.width.toLong() * it.height <= limit }.ifEmpty { sizes }
        val size = fitting.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: throw IllegalStateException("Ukuran output kamera tidak tersedia untuk format $format")
        val view = map.getOutputSizes(SurfaceTexture::class.java)
            .filter { it.width <= 1920 && it.width * 3 == it.height * 4 }
            .maxByOrNull { it.width } ?: Size(640, 480)
        texture.setDefaultBufferSize(view.width, view.height)
        preview = Surface(texture)
        val standard = (map.getOutputSizes(format) ?: emptyArray()).filter { it.width.toLong() * it.height <= limit }
            .maxByOrNull { it.width.toLong() * it.height }
        var current: Size = size
        fun createReader(target: Size) = ImageReader.newInstance(target.width, target.height, format, 4).apply {
            setOnImageAvailableListener({ r ->
                if (closed) {
                    try { r.acquireNextImage()?.close() } catch (_: Exception) {}
                } else {
                    try {
                        val image = r.acquireNextImage()
                        if (image != null && !images.offer(image)) image.close()
                    } catch (_: IllegalStateException) {}
                }
            }, handler)
        }
        reader = createReader(size)
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (closed) {
                    camera.close()
                    return
                }
                device = camera
                fun configure() {
                    @Suppress("DEPRECATION")
                    camera.createCaptureSession(listOfNotNull(preview, reader?.surface, jpegReader?.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (closed || device !== camera) {
                            s.close()
                            return
                        }
                        session = s
                        Handler(Looper.getMainLooper()).post { onState("Siap") }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        // Bila tiga output tidak didukung, ulangi tanpa output burst.
                        if (jpegReader != null) {
                            jpegReader?.close()
                            jpegReader = null
                            configure()
                        } else if (standard != null && standard != current) {
                            // Resolusi tinggi ditolak sesi: turun ke resolusi standar.
                            reader?.close()
                            current = standard
                            reader = createReader(standard)
                            configure()
                        } else Handler(Looper.getMainLooper()).post { onState("Konfigurasi kamera gagal") }
                    }
                }, handler)
                }
                configure()
            }
            override fun onDisconnected(camera: CameraDevice) {
                if (device === camera) {
                    session?.close()
                    session = null
                    device = null
                }
                camera.close()
                Handler(Looper.getMainLooper()).post {
                    if (!closed) onState("Kamera terputus")
                }
            }
            override fun onError(camera: CameraDevice, error: Int) {
                if (device === camera) {
                    session?.close()
                    session = null
                    device = null
                }
                camera.close()
                Handler(Looper.getMainLooper()).post {
                    if (!closed) onState("Kamera error $error")
                }
            }
        }, handler)
    }

    private fun CaptureRequest.Builder.apply(exposureNs: Long, iso: Int, focus: Float, clamp: Boolean = true) {
        whiteBalance()
        // Data tambahan untuk DNG: peta vignetting dan koreksi hot pixel.
        if (raw) set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        if (chars.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES)?.contains(CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY) == true)
            set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
        if (raw && chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_HOT_PIXEL_MAP_MODES)?.contains(true) == true)
            set(CaptureRequest.STATISTICS_HOT_PIXEL_MAP_MODE, true)
        if (minFocus > 0f) {
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
        }
        if (manual) {
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val e = if (clamp) exposureNs.coerceIn(expRange!!.lower, expRange.upper) else exposureNs
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, e)
            set(CaptureRequest.SENSOR_FRAME_DURATION, e)
            set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(minIso, maxIso))
        }
    }

    /**
     * Ambil dark frame RAW dengan lensa tertutup. Disimpan sebagai sampel sensor
     * packed 16-bit untuk eksposur per-segmen (maksimum 30 detik), ISO, dan lensa ini.
     */
    fun captureDarkFrame(seconds: Double, iso: Int, focus: Float): String {
        if (!raw || !manual) return "Dark frame memerlukan kamera RAW dan kontrol manual"
        val s = session ?: return "Kamera belum siap"
        val output = reader ?: return "Kamera RAW belum siap"
        val parts = kotlin.math.ceil(seconds / 30.0).toInt().coerceAtLeast(1)
        val segmentSeconds = seconds / parts
        val exposureNs = (segmentSeconds * 1e9).toLong().coerceIn(expRange!!.lower, expRange.upper)
        val actualIso = iso.coerceIn(minIso, maxIso)
        return try {
            s.stopRepeating()
            while (true) (images.poll() ?: break).close()
            val request = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(output.surface)
                apply(exposureNs, actualIso, focus, false)
            }.build()
            val results = LinkedBlockingQueue<TotalCaptureResult>()
            s.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) { results.put(t) }
            }, handler)
            val wait = (segmentSeconds * 2 + 10).toLong()
            val result = results.poll(wait, TimeUnit.SECONDS)
                ?: throw IllegalStateException("Metadata dark frame tidak diterima")
            val stamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
            var image: Image
            while (true) {
                image = images.poll(wait, TimeUnit.SECONDS)
                    ?: throw IllegalStateException("Dark frame tidak diterima")
                if (stamp == null || image.timestamp == stamp) break
                image.close()
            }
            image.use {
                val plane = it.planes[0]
                val data = plane.buffer.duplicate().order(ByteOrder.nativeOrder())
                val path = darkFrameFile(segmentSeconds, actualIso, it.width, it.height)
                val temp = File(path.parentFile, path.name + ".tmp")
                java.io.DataOutputStream(temp.outputStream().buffered()).use { out ->
                    for (y in 0 until it.height) for (x in 0 until it.width) {
                        val offset = data.position() + y * plane.rowStride + x * plane.pixelStride
                        out.writeShort(data.getShort(offset).toInt() and 0xffff)
                    }
                }
                if (path.exists()) path.delete()
                if (!temp.renameTo(path)) throw IllegalStateException("Dark frame gagal disimpan")
                "Kalibrasi dark frame tersimpan • $segmentSeconds detik • ISO $actualIso"
            }
        } catch (e: Throwable) {
            try { s.abortCaptures() } catch (_: Exception) {}
            "Gagal mengambil dark frame: ${e.message}"
        }
    }

    private fun darkFrameFile(seconds: Double, iso: Int, width: Int, height: Int): File {
        val key = "${id}_${width}x${height}_${iso}_${(seconds * 1e9).toLong()}"
            .replace(Regex("[^A-Za-z0-9_.-]"), "_")
        return File(context.filesDir, "darkframe_$key.raw")
    }

    private fun loadDarkFrame(seconds: Double, iso: Int, width: Int, height: Int): ShortArray? {
        val file = darkFrameFile(seconds, iso, width, height)
        if (!file.isFile || file.length() != width.toLong() * height * 2L) return null
        return try {
            val values = ShortArray(width * height)
            java.io.DataInputStream(file.inputStream().buffered()).use { input ->
                for (i in values.indices) values[i] = input.readUnsignedShort().toShort()
            }
            values
        } catch (_: Exception) { null }
    }

    /** Burst cepat hanya bila satu eksposur cukup, tanpa stacking. */
    fun canSnap(seconds: Double) = !manual || seconds <= minOf(maxExposure, 30.0)

    /** Satu foto dengan pengaturan Pro: DNG bila HP mendukung RAW. Live view tetap berjalan. */
    fun snap(seconds: Double, iso: Int, focus: Float): String {
        val s = session ?: return "Gagal: kamera belum siap"
        val output = reader ?: return "Gagal: kamera belum siap"
        return try {
            while (true) (images.poll() ?: break).close()
            val request = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(output.surface)
                apply((seconds * 1e9).toLong(), iso, focus)
                if (!raw) set(CaptureRequest.JPEG_ORIENTATION, chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0)
            }.build()
            val results = LinkedBlockingQueue<TotalCaptureResult>()
            s.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) { results.put(t) }
            }, handler)
            val wait = (maxExposure * 2 + 5).toLong()
            val result = results.poll(wait, TimeUnit.SECONDS) ?: throw IllegalStateException("metadata tidak diterima")
            val stamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
            var image: Image
            while (true) {
                image = images.poll(wait, TimeUnit.SECONDS) ?: throw IllegalStateException("foto tidak diterima")
                if (stamp == null || image.timestamp == stamp) break
                image.close()
            }
            saveLater(image, result)
        } catch (e: Throwable) {
            "Gagal: ${e.message}"
        }
    }

    /**
     * Gabungkan peta cacat dari sensor dengan deteksi outlier spasial pada RAW.
     * Pembanding selalu memakai sampel CFA/Bayer sewarna (jarak 2 piksel), bukan
     * piksel RGB hasil demosaic. Kandidat yang memiliki dukungan terang di sekitar
     * langsung dilindungi agar detail/bintang tidak mudah dianggap hot pixel.
     */
    private fun hotPixelIndices(
        width: Int,
        height: Int,
        result: TotalCaptureResult,
        pixelAt: (Int, Int) -> Int,
        blackAt: (Int, Int) -> Int
    ): Set<Int> {
        val indices = HashSet<Int>()
        val points = result.get(CaptureResult.STATISTICS_HOT_PIXEL_MAP)
        val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        if (points != null && sensorSize != null && sensorSize.width > 0 && sensorSize.height > 0) {
            for (point in points) {
                val x = (point.x.toLong() * width / sensorSize.width).toInt()
                val y = (point.y.toLong() * height / sensorSize.height).toInt()
                if (x in 2 until width - 2 && y in 2 until height - 2)
                    indices.add(y * width + x)
            }
            // Bila kamera menyediakan peta resmi (termasuk peta kosong), percayai
            // metadata sensor. Hindari pemindaian jutaan piksel yang memperlambat DNG.
            return indices
        }

        // Tanpa peta dari sensor, andalkan koreksi hot pixel hardware agar simpan tetap cepat.
        return indices
    }

    /**
     * Jalur cepat foto tunggal: serahkan Image RAW langsung ke implementasi native
     * DngCreator. Hindari pemindaian/interpolasi jutaan piksel pada thread kamera.
     * Koreksi hot-pixel hardware tetap diminta pada CaptureRequest.
     */
    private fun saveSingleDng(image: Image, result: TotalCaptureResult): String {
        val rotation = when (chars.get(CameraCharacteristics.SENSOR_ORIENTATION)) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
        // Thumbnail hanya mengambil sebagian kecil piksel, jadi cepat.
        val plane = image.planes[0]
        val data = plane.buffer.duplicate().order(ByteOrder.nativeOrder())
        val pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)!!
        // Gunakan level per-frame untuk thumbnail agar preview DNG mengikuti kondisi sensor
        // pada eksposur ini; metadata RAW aslinya tetap ditulis oleh DngCreator.
        val dynamicBlack = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val black = FloatArray(4) {
            dynamicBlack?.get(it) ?: pattern.getOffsetForIndex(it % 2, it / 2).toFloat()
        }
        val white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)!!
        val small = makeRawThumbnail(image.width, image.height,
            { i -> data.getShort(i / image.width * plane.rowStride + i % image.width * plane.pixelStride).toInt() and 0xffff },
            black, white, result)
        val saved = save("dng", "image/x-adobe-dng") { stream ->
            DngCreator(chars, result).use { creator ->
                creator.setOrientation(rotation)
                // Simpan preview kecil di dalam DNG tanpa mengubah sampel RAW sensor.
                val dngPreview = makeDngThumbnail(small)
                try {
                    creator.setThumbnail(dngPreview)
                    creator.writeImage(stream, image)
                } finally {
                    dngPreview.recycle()
                }
            }
        }
        thumbnail = rotateThumbnail(small)
        return saved
    }

    /** Rana langsung bebas; file ditulis oleh thread terpisah. */
    private fun saveLater(image: Image, result: TotalCaptureResult): String {
        slots.acquire()
        val job = Runnable {
            val message = try {
                val start = SystemClock.elapsedRealtime()
                val saved = image.use { if (raw) saveSingleDng(it, result) else saveSingleJpeg(it) }
                saved + " • disimpan %.1fs".format((SystemClock.elapsedRealtime() - start) / 1000.0)
            } catch (e: Throwable) {
                "Gagal menyimpan: ${e.message}"
            } finally {
                slots.release()
            }
            onSaved?.invoke(message)
        }
        if (saver.isShutdown) job.run() else saver.execute(job)
        return "Foto diambil, menyimpan…"
    }

    /** Simpan hasil stacking di worker agar UI dan preview tidak menunggu penulisan DNG. */
    private fun saveStackLater(
        sum: IntArray,
        width: Int,
        height: Int,
        frameCount: Int,
        brighten: Boolean,
        result: TotalCaptureResult,
        exposedNs: Long,
        requestedSeconds: Double
    ): String {
        slots.acquire()
        val job = Runnable {
            val message = try {
                val start = SystemClock.elapsedRealtime()
                val saved = saveDng(sum, width, height, frameCount, brighten, result)
                saved + " %.1f MP".format(width * height / 1e6) +
                    " (${frameCount} frame, total sensor ${"%.1f".format(exposedNs / 1e9)}s dari ${"%.1f".format(requestedSeconds)}s)" +
                    " • disimpan %.1fs".format((SystemClock.elapsedRealtime() - start) / 1000.0)
            } catch (e: Throwable) {
                "Gagal menyimpan DNG: ${e.message}"
            } finally {
                slots.release()
            }
            onSaved?.invoke(message)
        }
        if (saver.isShutdown) job.run() else saver.execute(job)
        return "Foto diambil • menyimpan DNG di latar belakang…"
    }

    private fun saveSingleJpeg(image: Image): String {
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
        val saved = save("jpg", "image/jpeg") { it.write(bytes) }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = 8 })
            ?.let { thumbnail = rotateThumbnail(it) }
        return saved
    }

    /** Gain putih untuk suhu tertentu, dari kalibrasi warna sensor (metode DNG). Null bila tidak tersedia. */
    private fun sensorGains(k: Int): Pair<Float, Float>? {
        val first = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) ?: return null
        val second = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)
        fun kelvinOf(light: Int?) = when (light) {
            3, 17 -> 2856.0
            23 -> 5003.0
            20 -> 5503.0
            22 -> 7504.0
            else -> 6504.0
        }
        val t1 = kelvinOf(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1))
        val t2 = kelvinOf(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt())
        // Bobot matriks kedua, diinterpolasi terhadap 1/Kelvin.
        val weight = if (second == null || t1 == t2) 0.0 else ((1.0 / k - 1 / t1) / (1 / t2 - 1 / t1)).coerceIn(0.0, 1.0)

        // Titik putih benda hitam (pendekatan Kim dkk.) dalam xy, lalu XYZ.
        val t = k.toDouble()
        val x = if (t <= 4000) -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910
            else -3.0258469e9 / (t * t * t) + 2.1070379e6 / (t * t) + 0.2226347e3 / t + 0.240390
        val y = when {
            t <= 2222 -> -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
            t <= 4000 -> -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
            else -> 3.0817580 * x * x * x - 5.87338670 * x * x + 3.75112997 * x - 0.37001483
        }
        val xyz = doubleArrayOf(x / y, 1.0, (1 - x - y) / y)

        fun multiply(m: android.hardware.camera2.params.ColorSpaceTransform, v: DoubleArray) =
            DoubleArray(3) { row -> (0..2).sumOf { m.getElement(it, row).toDouble() * v[it] } }
        fun neutralFor(m: android.hardware.camera2.params.ColorSpaceTransform,
                       calibration: android.hardware.camera2.params.ColorSpaceTransform?): DoubleArray {
            val reference = multiply(m, xyz)
            return if (calibration == null) reference else multiply(calibration, reference)
        }
        val n1 = neutralFor(first, chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1))
        val n2 = if (second == null) n1 else neutralFor(second, chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2))
        val neutral = DoubleArray(3) { n1[it] * (1 - weight) + n2[it] * weight }
        if (neutral.any { it <= 0.01 }) return null
        return (neutral[1] / neutral[0]).toFloat() to (neutral[1] / neutral[2]).toFloat()
    }

    private fun CaptureRequest.Builder.whiteBalance() {
        if (autoWhiteBalance) {
            val modes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
            if (modes.contains(CaptureRequest.CONTROL_AWB_MODE_AUTO)) {
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                return
            }
        }
        val matrix = transform
        val gains = sensorGains(kelvin)
        if (postProcessing && matrix != null && gains != null) {
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, matrix)
            // Gain terkecil dijaga 1.0 sesuai syarat Camera2.
            val (red, blue) = gains
            val base = minOf(1f, red, blue)
            set(CaptureRequest.COLOR_CORRECTION_GAINS, android.hardware.camera2.params.RggbChannelVector(
                red / base, 1f / base, 1f / base, blue / base))
        } else {
            val mode = if (postProcessing && gains != null) CaptureRequest.CONTROL_AWB_MODE_AUTO
                else if (kelvin < 3500) CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
                else if (kelvin < 4500) CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
                else if (kelvin < 6000) CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
                else CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
            if (chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.contains(mode) == true) {
                set(CaptureRequest.CONTROL_AWB_MODE, mode)
            }
        }
    }

    fun updatePreview(seconds: Double, iso: Int, focus: Float) {
        try {
            val b = device?.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW) ?: return
            b.addTarget(preview!!)
            b.apply(100_000_000L, iso, focus)
            if (manual) {
                val sensor = minOf(12000, maxIso)
                if (android.os.Build.VERSION.SDK_INT >= 24) chars.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)?.let {
                    b.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, (1_200_000 / sensor).coerceIn(it.lower, it.upper))
                }
            }
            session?.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) {
                    if (transform == null && postProcessing) {
                        transform = t.get(CaptureResult.COLOR_CORRECTION_TRANSFORM) ?: return
                        updatePreview(seconds, iso, focus)
                    }
                }
            }, handler)
        } catch (_: Exception) {}
    }

    fun capture(seconds: Double, iso: Int, focus: Float, brighten: Boolean, requireManualForLongExposure: Boolean = false, onProgress: (Int, Int) -> Unit): String {
        val s = session ?: return "Kamera belum siap"
        if (!seconds.isFinite() || seconds <= 0.0)
            return "Durasi eksposur tidak valid"
        if (requireManualForLongExposure && seconds > 10.0 && !manual)
            return "Durasi panjang memerlukan kontrol manual pada kamera untuk stacking yang akurat"

        // Never silently clamp the requested integration time. A capped frame
        // count would otherwise make a 240 s session save only a fraction of
        // the selected duration on devices with short sensor exposure limits.
        val segmentExposure = if (manual) minOf(maxExposure, 1.0) else seconds / 16.0
        if (manual && (!segmentExposure.isFinite() || segmentExposure <= 0.0))
            return "Batas shutter sensor tidak valid"
        val requiredFrames = if (manual) ceil(seconds / segmentExposure).toInt() else frames(seconds)
        if (manual && requiredFrames > 600)
            return "Durasi " + seconds.toInt() + "s memerlukan " + requiredFrames + " subframe; batas sesi saat ini 600. Kurangi durasi atau gunakan kamera dengan shutter maksimum lebih panjang."
        var total = requiredFrames.coerceAtLeast(1)
        stars = emptyList()
        dx = 0
        dy = 0
        rotationRadians = 0.0
        var sum: IntArray? = null
        var jpegPixels: IntArray? = null
        var w = 0
        var h = 0
        var last: TotalCaptureResult? = null
        var darkFrame: ShortArray? = null
        try {
            s.stopRepeating()
            // Hindari System.gc() paksa: jeda GC penuh dapat terjadi tepat sebelum
            // eksposur panjang dan tidak membebaskan buffer yang masih direferensikan.
            while (true) (images.poll() ?: break).close()
            val request = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader!!.surface)
                apply((seconds / total * 1e9).toLong().coerceAtMost((maxExposure * 1e9).toLong()), iso, focus)
            }.build()
            fun shot(req: CaptureRequest, wait: Long): Pair<Image, TotalCaptureResult>? {
                val results = LinkedBlockingQueue<TotalCaptureResult>()
                val failed = java.util.concurrent.atomic.AtomicBoolean(false)
                s.capture(req, object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) { results.put(t) }
                    override fun onCaptureFailed(cs: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) { failed.set(true) }
                }, handler)
                val deadline = SystemClock.elapsedRealtime() + wait * 1000
                fun alive() = !closed && !failed.get() && SystemClock.elapsedRealtime() < deadline
                var result: TotalCaptureResult? = null
                while (result == null) {
                    if (!alive()) return null
                    result = results.poll(200, TimeUnit.MILLISECONDS)
                }
                val stamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
                while (alive()) {
                    val image = images.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    // Gambar sisa frame lain dibuang agar tidak tertukar.
                    if (stamp == null || image.timestamp == stamp) return image to result
                    image.close()
                }
                return null
            }

            var direct: Pair<Image, TotalCaptureResult>? = null
            var active = request
            var wait = (maxExposure * 2 + 10).toLong()
            var sumLight = brighten
            // Di atas 30 detik dibagi menjadi potongan maks. 30 detik (45 = 2x22,5; 60 = 2x30).
            val parts = kotlin.math.ceil(seconds / 30.0).toInt().coerceAtLeast(1)
            val chunk = seconds / parts
            if (false && force && manual && (total > 1 || parts > 1) && chunk < rejected) {
                val ns = (chunk * 1e9).toLong()
                val start = SystemClock.elapsedRealtime()
                try {
                    val long = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(reader!!.surface)
                        apply(ns, iso, focus, false)
                    }.build()
                    direct = shot(long, (chunk * 3 + 10).toLong())
                    active = long
                } catch (_: Exception) {}
                // Sensor harus melaporkan durasi yang diminta DAN waktu nyata harus cukup.
                val actual = direct?.second?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                if (actual >= ns * 9 / 10 && SystemClock.elapsedRealtime() - start >= chunk * 900) {
                    total = parts
                    wait = (chunk * 3 + 10).toLong()
                    // Potongan harus dijumlahkan agar terangnya setara durasi penuh.
                    if (parts > 1) sumLight = true
                } else {
                    rejected = chunk
                    active = request
                    direct?.first?.close()
                    direct = null
                    s.abortCaptures()
                    Thread.sleep(500)
                    while (true) (images.poll() ?: break).close()
                }
            }
            var exposed = 0L
            for (n in 1..total) {
                val first = direct
                direct = null
                val (image, result) = first ?: shot(active, wait) ?: throw IllegalStateException("frame $n tidak diterima")
                exposed += result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                if (raw && total == 1 && !darkFrameFile(chunk, iso, image.width, image.height).isFile)
                    return saveLater(image, result)
                image.use {
                    w = it.width
                    h = it.height
                    val plane = it.planes[0]
                    if (raw) {
                        val acc = sum ?: newBuffer(w.toLong() * h, (darkFrame?.size?.toLong() ?: 0L) * 2L).also { a -> sum = a }
                        val data = plane.buffer.duplicate().order(ByteOrder.nativeOrder())
                        val base = data.position()
                        val rowStride = plane.rowStride
                        val pixelStride = plane.pixelStride
                        if (darkFrame == null) {
                            val partsForDark = kotlin.math.ceil(seconds / 30.0).toInt().coerceAtLeast(1)
                            darkFrame = loadDarkFrame(seconds / partsForDark, iso, w, h)
                        }
                        val darkValues = darkFrame
                        val blackPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
                        val black00 = blackPattern?.getOffsetForIndex(0, 0)?.toInt() ?: 0
                        val black10 = blackPattern?.getOffsetForIndex(1, 0)?.toInt() ?: 0
                        val black01 = blackPattern?.getOffsetForIndex(0, 1)?.toInt() ?: 0
                        val black11 = blackPattern?.getOffsetForIndex(1, 1)?.toInt() ?: 0
                        fun px(x: Int, y: Int): Int {
                            val offset = base + y * rowStride + x * pixelStride
                            require(offset >= base && offset + 1 < data.limit()) { "Buffer RAW tidak lengkap" }
                            val rawValue = data.getShort(offset).toInt() and 0xffff
                            val dark = darkValues?.get(y * w + x)?.toInt()?.and(0xffff) ?: return rawValue
                            val blackLevel = when {
                                (y and 1) == 0 && (x and 1) == 0 -> black00
                                (y and 1) == 0 -> black10
                                (x and 1) == 0 -> black01
                                else -> black11
                            }
                            return (rawValue - (dark - blackLevel).coerceAtLeast(0)).coerceAtLeast(blackLevel)
                        }
                        if (align) { if (n == 1) stars = findStars(w, h, ::px) else track(w, h, ::px) }

                        // Jalur merge utama dibuat inline agar tidak memanggil fungsi px()
                        // dan CameraCharacteristics untuk setiap sampel RAW (jutaan kali).
                        val maxOffset = data.limit() - 2
                        val centerX = (w - 1) / 2.0
                        val centerY = (h - 1) / 2.0
                        val cosR = cos(rotationRadians)
                        val sinR = sin(rotationRadians)
                        val rowTasks = (0 until mergeCores).map { part ->
                            java.util.concurrent.Callable {
                                val firstRow = h * part / mergeCores
                                val lastRow = h * (part + 1) / mergeCores
                                for (y in firstRow until lastRow) {
                                    val targetRow = y * w
                                    for (x in 0 until w) {
                                val rx = x - centerX
                                val ry = y - centerY
                                var sourceX = (centerX + rx * cosR - ry * sinR + dx).roundToInt()
                                var sourceY = (centerY + rx * sinR + ry * cosR + dy).roundToInt()
                                if (sourceX !in 0 until w || sourceY !in 0 until h) continue

                                // RAW_SENSOR masih berupa mosaik Bayer. Rotasi subpiksel
                                // dapat memindahkan sampel R ke posisi G/B (atau sebaliknya),
                                // sehingga stacking menghasilkan warna palsu. Paksa koordinat
                                // sumber tetap pada fase CFA yang sama dengan piksel tujuan.
                                if ((sourceX and 1) != (x and 1)) {
                                    sourceX += if (sourceX + 1 < w) 1 else -1
                                }
                                if ((sourceY and 1) != (y and 1)) {
                                    sourceY += if (sourceY + 1 < h) 1 else -1
                                }
                                if (sourceX !in 0 until w || sourceY !in 0 until h) continue
                                val sourceRow = base + sourceY * rowStride
                                val offset = sourceRow + sourceX * pixelStride
                                if (offset < base || offset > maxOffset)
                                    throw IllegalStateException("Buffer RAW tidak lengkap")
                                val rawValue = data.getShort(offset).toInt() and 0xffff
                                val index = sourceY * w + sourceX
                                val dark = darkValues?.get(index)
                                val value = if (dark == null) rawValue else {
                                    val blackLevel = when {
                                        (sourceY and 1) == 0 && (sourceX and 1) == 0 -> black00
                                        (sourceY and 1) == 0 -> black10
                                        (sourceX and 1) == 0 -> black01
                                        else -> black11
                                    }
                                    (rawValue - ((dark.toInt() and 0xffff) - blackLevel).coerceAtLeast(0))
                                        .coerceAtLeast(blackLevel)
                                }
                                    acc[targetRow + x] += value
                                    }
                                }
                            }
                        }
                        // Tunggu semua part selesai sebelum Image ditutup atau frame berikutnya diproses.
                        mergePool.invokeAll(rowTasks).forEach { it.get() }
                    } else {
                        val bytes = ByteArray(plane.buffer.remaining()).also { b -> plane.buffer.get(b) }
                        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            ?: throw IllegalStateException("JPEG dari kamera tidak bisa dibaca")
                        // Account for the decoded bitmap and reusable pixel buffer while aligned.
                        val extraBytes = w.toLong() * h * (if (align) 8L else 4L)
                        val acc = sum ?: newBuffer(w.toLong() * h * 3, extraBytes).also { a -> sum = a }
                        val pixelBuffer: IntArray? = if (align) {
                            val pixelCount = w * h
                            val reusable = jpegPixels
                            val selected = if (reusable != null && reusable.size == pixelCount) reusable
                                else IntArray(pixelCount).also { jpegPixels = it }
                            bitmap.getPixels(selected, 0, w, 0, 0, w, h)
                            selected
                        } else null
                        if (pixelBuffer != null) {
                            // Reuse the existing RAW star tracker on JPEG luminance.
                            fun luminance(x: Int, y: Int): Int {
                                val color = pixelBuffer[y * w + x]
                                val red = (color shr 16) and 0xff
                                val green = (color shr 8) and 0xff
                                val blue = color and 0xff
                                return (red * 77 + green * 150 + blue * 29) shr 8
                            }
                            if (n == 1) stars = findStars(w, h, ::luminance)
                            else track(w, h, ::luminance)

                            val centerX = (w - 1) / 2.0
                            val centerY = (h - 1) / 2.0
                            val cosR = cos(rotationRadians)
                            val sinR = sin(rotationRadians)
                            for (y in 0 until h) {
                                val ry = y - centerY
                                val targetRow = y * w * 3
                                for (x in 0 until w) {
                                    val rx = x - centerX
                                    val sourceX = (centerX + rx * cosR - ry * sinR + dx).roundToInt()
                                    val sourceY = (centerY + rx * sinR + ry * cosR + dy).roundToInt()
                                    if (sourceX !in 0 until w || sourceY !in 0 until h) continue
                                    val color = pixelBuffer[sourceY * w + sourceX]
                                    val index = targetRow + x * 3
                                    acc[index] += (color shr 16) and 0xff
                                    acc[index + 1] += (color shr 8) and 0xff
                                    acc[index + 2] += color and 0xff
                                }
                            }
                        } else {
                            val row = IntArray(w)
                            for (y in 0 until h) {
                                bitmap.getPixels(row, 0, w, 0, y, w, 1)
                                for (x in 0 until w) {
                                    val color = row[x]
                                    val index = (y * w + x) * 3
                                    acc[index] += (color shr 16) and 0xff
                                    acc[index + 1] += (color shr 8) and 0xff
                                    acc[index + 2] += color and 0xff
                                }
                            }
                        }
                        bitmap.recycle()
                    }
                }
                last = result
                onProgress(n, total)
            }
            // Pulihkan live preview sebelum pekerjaan berat menulis file hasil stacking.
            updatePreview(seconds, iso, focus)
            if (raw) {
                return saveStackLater(sum!!, w, h, total, sumLight, last!!, exposed, seconds)
            }
            val saved = saveJpeg(sum!!, w, h, total, sumLight)
            return saved + " %.1f MP".format(w * h / 1e6) + " (${total} frame, total sensor ${"%.1f".format(exposed / 1e9)}s dari ${"%.1f".format(seconds)}s)"
        } catch (e: Throwable) {
            try { s.abortCaptures() } catch (_: Exception) {}
            while (true) (images.poll() ?: break).close()
            return "Gagal: ${e.message}"
        } finally {
            // Pastikan preview kembali walaupun capture gagal di tengah jalan.
            if (!closed && session === s) updatePreview(seconds, iso, focus)
        }
    }

    private fun block(x: Int, y: Int, px: (Int, Int) -> Int) =
        minOf(minOf(px(x, y), px(x + 1, y)), minOf(px(x, y + 1), px(x + 1, y + 1)))

    private fun neighboursForStar(x: Int, y: Int, px: (Int, Int) -> Int): Int {
        return (block(x - 2, y, px) + block(x + 2, y, px) +
            block(x, y - 2, px) + block(x, y + 2, px)) / 4
    }

    private fun findStars(w: Int, h: Int, px: (Int, Int) -> Int): List<Pair<Int, Int>> {
        if (w < 160 || h < 160) return emptyList()
        // Estimate sky background and noise using sparse 2×2 image samples.
        // Median absolute deviation adapts the threshold to dark and noisy sensors.
        val background = ArrayList<Int>()
        for (y in 8 until h - 8 step 24) for (x in 8 until w - 8 step 24)
            background.add(block(x, y, px))
        if (background.isEmpty()) return emptyList()
        background.sort()
        val median = background[background.size / 2]
        val deviations = background.map { kotlin.math.abs(it - median) }.sorted()
        val mad = deviations[deviations.size / 2]
        val noiseFloor = maxOf(3, (mad * 1.4826).toInt())
        val threshold = median + maxOf(8, noiseFloor * 4)
        val candidates = ArrayList<Triple<Int, Int, Int>>()
        for (y in 8 until h - 8 step 2) for (x in 8 until w - 8 step 2) {
            val value = block(x, y, px)
            if (value <= threshold) continue
            // A star candidate must be a local peak, not merely a bright patch
            // caused by a gradient, cloud edge, or sensor glow.
            val neighbours = intArrayOf(
                block(x - 2, y, px), block(x + 2, y, px),
                block(x, y - 2, px), block(x, y + 2, px)
            )
            if (neighbours.all { value >= it } &&
                value - neighbours.average() >= maxOf(4.0, noiseFloor * 1.5))
                candidates.add(Triple(x, y, value))
        }
        // Non-maximum suppression prevents one extended/defocused star from
        // becoming many reference points and dominating the registration.
        val selected = ArrayList<Pair<Int, Int>>()
        for ((x, y, value) in candidates.sortedByDescending { it.third }) {
            if (selected.size >= 240) break
            if (selected.none { kotlin.math.abs(it.first - x) < 10 && kotlin.math.abs(it.second - y) < 10 }) {
                // Require a compact stellar footprint. Very bright
                // saturated stars remain eligible even when their profile is flat.
                val support = neighboursForStar(x, y, px)
                if (support >= median + noiseFloor * 2 ||
                    value >= median + noiseFloor * 12)
                    selected.add(x to y)
            }
        }
        return selected
    }

    private fun track(w: Int, h: Int, px: (Int, Int) -> Int) {
        if (stars.size < 8) return
        val centerX = (w - 1) / 2.0
        val centerY = (h - 1) / 2.0
        val c = cos(rotationRadians)
        val s = sin(rotationRadians)

        // Match each reference star near its last predicted position. Searching
        // locally rather than rescanning only ±10 px allows cumulative drift to
        // be followed without losing the original reference coordinate system.
        val matches = ArrayList<DoubleArray>()
        for ((refX, refY) in stars) {
            val rx = refX - centerX
            val ry = refY - centerY
            val predictedX = centerX + rx * c - ry * s + dx
            val predictedY = centerY + rx * s + ry * c + dy
            val px0 = predictedX.roundToInt()
            val py0 = predictedY.roundToInt()
            var bestX = -1
            var bestY = -1
            var bestValue = Int.MIN_VALUE
            for (oy in -20..20 step 2) for (ox in -20..20 step 2) {
                val x = px0 + ox
                val y = py0 + oy
                if (x < 6 || y < 6 || x >= w - 6 || y >= h - 6) continue
                val value = block(x, y, px)
                if (value > bestValue) {
                    bestValue = value
                    bestX = x
                    bestY = y
                }
            }
            if (bestX < 0) continue

            // Sub-pixel centroid from a small local neighbourhood. A local
            // floor suppresses background while retaining faint stellar profiles.
            val samples = ArrayList<Triple<Double, Double, Double>>()
            val floor = minOf(
                block(bestX - 4, bestY, px), block(bestX + 4, bestY, px),
                block(bestX, bestY - 4, px), block(bestX, bestY + 4, px)
            )
            var weightSum = 0.0
            var centroidX = 0.0
            var centroidY = 0.0
            for (oy in -4..4 step 2) for (ox in -4..4 step 2) {
                val x = bestX + ox
                val y = bestY + oy
                val weight = (block(x, y, px) - floor).coerceAtLeast(0).toDouble()
                if (weight > 0.0) {
                    weightSum += weight
                    centroidX += x * weight
                    centroidY += y * weight
                }
            }
            if (weightSum > 0.0 && bestValue > floor + 5) {
                val observedX = centroidX / weightSum
                val observedY = centroidY / weightSum
                // Avoid assigning two reference stars to the same bright peak.
                // This is especially important in crowded Milky Way fields.
                if (matches.none {
                        kotlin.math.hypot(it[2] - observedX, it[3] - observedY) < 7.0
                    }) {
                    matches.add(doubleArrayOf(refX.toDouble(), refY.toDouble(),
                        observedX, observedY))
                }
            }
        }
        if (matches.size < 8) return

        // Robust 2-D similarity fit (rotation + translation). Trim mismatches
        // after a first fit so clouds, hot pixels, and false peaks cannot pull
        // the whole stack away from the true stellar field.
        fun fit(points: List<DoubleArray>): DoubleArray? {
            if (points.size < 6) return null
            val mx = points.map { it[0] }.average()
            val my = points.map { it[1] }.average()
            val nx = points.map { it[2] }.average()
            val ny = points.map { it[3] }.average()
            var aa = 0.0
            var bb = 0.0
            var denom = 0.0
            for (p in points) {
                val x = p[0] - mx
                val y = p[1] - my
                val u = p[2] - nx
                val v = p[3] - ny
                aa += x * u + y * v
                bb += x * v - y * u
                denom += x * x + y * y
            }
            if (denom < 1.0) return null
            aa /= denom
            bb /= denom
            val scale = kotlin.math.sqrt(aa * aa + bb * bb)
            if (!scale.isFinite() || scale !in 0.97..1.03) return null
            aa /= scale
            bb /= scale
            val tx = nx - (aa * mx - bb * my)
            val ty = ny - (bb * mx + aa * my)
            return doubleArrayOf(aa, bb, tx, ty)
        }
        fun residual(p: DoubleArray, model: DoubleArray): Double {
            val x = model[0] * p[0] - model[1] * p[1] + model[2]
            val y = model[1] * p[0] + model[0] * p[1] + model[3]
            return kotlin.math.hypot(x - p[2], y - p[3])
        }

        // RANSAC: jangan biarkan beberapa peak salah/hot pixel menggeser
        // estimasi awal. Setiap pasangan korespondensi menghasilkan kandidat
        // transformasi similarity; kandidat dinilai terhadap seluruh match.
        // Spread hypotheses across the field instead of testing every possible
        // pair. This keeps RANSAC practical on entry-level phones while retaining
        // spatial coverage; scoring still uses every accepted match.
        val sample = if (matches.size <= 64) matches else
            (0 until 64).map { matches[it * (matches.size - 1) / 63] }
        var bestInliers = emptyList<DoubleArray>()
        var bestError = Double.POSITIVE_INFINITY
        for (i in 0 until sample.size) {
            for (j in i + 1 until sample.size) {
                val p = sample[i]
                val q = sample[j]
                val rx = q[0] - p[0]
                val ry = q[1] - p[1]
                val denominator = rx * rx + ry * ry
                if (denominator < 64.0) continue
                val ux = q[2] - p[2]
                val uy = q[3] - p[3]
                val a = (rx * ux + ry * uy) / denominator
                val b = (rx * uy - ry * ux) / denominator
                val scale = kotlin.math.sqrt(a * a + b * b)
                if (!scale.isFinite() || scale !in 0.97..1.03) continue
                val tx = p[2] - (a * p[0] - b * p[1])
                val ty = p[3] - (b * p[0] + a * p[1])
                val candidate = doubleArrayOf(a, b, tx, ty)
                val inliers = matches.filter { residual(it, candidate) <= 3.5 }
                if (inliers.size < bestInliers.size) continue
                val error = inliers.sumOf { residual(it, candidate) }
                if (inliers.size > bestInliers.size ||
                    (inliers.size == bestInliers.size && error < bestError)) {
                    bestInliers = inliers
                    bestError = error
                }
            }
        }
        if (bestInliers.size < maxOf(8, stars.size / 4)) return
        val initial = fit(bestInliers) ?: return
        val errors = bestInliers.map { residual(it, initial) }.sorted()
        val medianError = errors[errors.size / 2]
        val cutoff = maxOf(2.5, medianError * 2.5)
        val inliers = bestInliers.filter { residual(it, initial) <= cutoff }
        val model = fit(inliers) ?: return
        if (inliers.size < maxOf(8, stars.size / 4)) return

        val fittedScale = kotlin.math.sqrt(model[0] * model[0] + model[1] * model[1])
        if (fittedScale !in 0.97..1.03) return
        rotationRadians = kotlin.math.atan2(model[1], model[0])
        dx = (model[0] * centerX - model[1] * centerY + model[2] - centerX).roundToInt()
        dy = (model[1] * centerX + model[0] * centerY + model[3] - centerY).roundToInt()
    }

    private fun saveDng(sum: IntArray, w: Int, h: Int, n: Int, brighten: Boolean, result: TotalCaptureResult): String {
        val pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)!!
        // Level per frame lebih akurat daripada nilai statis, bila perangkat melaporkannya.
        val dynamic = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val black = FloatArray(4) { dynamic?.get(it) ?: pattern.getOffsetForIndex(it % 2, it / 2).toFloat() }
        val white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)!!
        fun baseValue(i: Int): Int {
            val v = if (brighten) sum[i] - Math.round(black[(i / w % 2) * 2 + i % w % 2] * (n - 1))
                else (sum[i] + n / 2) / n
            return v.coerceIn(0, white)
        }
        val hotPixels = hotPixelIndices(w, h, result, { x, y -> baseValue(y * w + x) }) { x, y ->
            black[(y and 1) * 2 + (x and 1)].toInt()
        }
        fun value(i: Int): Int {
            val x = i % w
            val y = i / w
            if (hotPixels.isEmpty() || i !in hotPixels || x < 2 || y < 2 || x >= w - 2 || y >= h - 2)
                return baseValue(i)
            val neighbors = intArrayOf(baseValue(i - 2), baseValue(i + 2), baseValue(i - 2 * w), baseValue(i + 2 * w))
            neighbors.sort()
            return (neighbors[1] + neighbors[2]) / 2
        }
        val rotation = when (chars.get(CameraCharacteristics.SENSOR_ORIENTATION)) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
        val small = makeRawThumbnail(w, h, ::value, black, white, result)
        val saved = save("dng", "image/x-adobe-dng") { stream ->
            DngCreator(chars, result).use { creator ->
                creator.setOrientation(rotation)
                // Preview DNG hanya metadata tampilan; data Bayer 16-bit tetap ditulis apa adanya.
                val dngPreview = makeDngThumbnail(small)
                try {
                    creator.setThumbnail(dngPreview)
                    // Piksel dibuat saat ditulis, jadi tidak perlu salinan seukuran gambar di RAM.
                    var position = 0L
                val pixels = object : java.io.InputStream() {
                    override fun read(): Int {
                        if (position >= w * h * 2L) return -1
                        val v = value((position / 2).toInt())
                        // Urutan byte native (little endian), sama seperti buffer sensor.
                        val byte = if (position % 2 == 0L) v and 255 else v shr 8
                        position++
                        return byte
                    }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (position >= w * h * 2L) return -1
                        if (len == 0) return 0
                        val count = minOf(len.toLong(), w * h * 2L - position).toInt()
                        val end = off + count
                        var out = off
                        while (out + 1 < end) {
                            val v = value((position / 2).toInt())
                            b[out++] = (v and 255).toByte()
                            b[out++] = (v ushr 8).toByte()
                            position += 2
                        }
                        if (out < end) {
                            val v = value((position / 2).toInt())
                            b[out] = (v and 255).toByte()
                            position++
                        }
                        return count
                    }
                }
                    creator.writeInputStream(stream, Size(w, h), pixels, 0)
                } finally {
                    dngPreview.recycle()
                }
            }
        }
        thumbnail = rotateThumbnail(small)
        return saved
    }

    private fun saveJpeg(sum: IntArray, w: Int, h: Int, n: Int, brighten: Boolean): String {
        val d = if (brighten) 1 else n
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = (y * w + x) * 3
                row[x] = Color.rgb(minOf(sum[i] / d, 255), minOf(sum[i + 1] / d, 255), minOf(sum[i + 2] / d, 255))
            }
            bitmap.setPixels(row, 0, w, 0, y, w, 1)
        }
        val saved = save("jpg", "image/jpeg") { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        val scaled = Bitmap.createScaledBitmap(bitmap, 640, (640.0 * h / w).toInt().coerceAtLeast(1), true)
        thumbnail = rotateThumbnail(scaled)
        bitmap.recycle()
        return saved
    }


    private fun makeRawThumbnail(w: Int, h: Int, value: (Int) -> Int, black: FloatArray, white: Int, result: TotalCaptureResult): Bitmap {
        val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
        val rx = cfa % 2
        val ry = cfa / 2 % 2
        val neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        fun gain(i: Int) = neutral?.let { it[1].toDouble() / it[i].toDouble().coerceAtLeast(0.05) } ?: 1.0
        val redGain = gain(0)
        val blueGain = gain(2)
        val step = maxOf(2, (w / 640 / 2) * 2)
        val outW = (w / step).coerceAtLeast(1)
        val outH = (h / step).coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        fun sample(x: Int, y: Int, gain: Double = 1.0): Int {
            val rawValue = value(y * w + x)
            val blackLevel = black[(y and 1) * 2 + (x and 1)].toInt()
            val range = (white - blackLevel).coerceAtLeast(1)
            val linear = ((rawValue - blackLevel).toDouble() / range * gain).coerceIn(0.0, 1.0)
            return (Math.pow(linear, 1.0 / 2.2) * 255.0).toInt()
        }
        for (j in 0 until outH) for (i in 0 until outW) {
            val x = (i * step).coerceAtMost(w - 2)
            val y = (j * step).coerceAtMost(h - 2)
            bitmap.setPixel(i, j, Color.rgb(sample(x + rx, y + ry, redGain),
                (sample(x + 1 - rx, y + ry) + sample(x + rx, y + 1 - ry)) / 2,
                sample(x + 1 - rx, y + 1 - ry, blueGain)))
        }
        return bitmap
    }

    /** Preview DNG dibatasi 256 px agar metadata tidak membengkakkan file. */
    private fun makeDngThumbnail(bitmap: Bitmap): Bitmap {
        val maxSide = maxOf(bitmap.width, bitmap.height)
        if (maxSide <= 256) return bitmap.copy(Bitmap.Config.ARGB_8888, false)
        val scale = 256.0 / maxSide
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    private fun rotateThumbnail(bitmap: Bitmap): Bitmap {
        val degrees = (chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0).toFloat()
        if (degrees == 0f) return bitmap
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).also {
            if (it !== bitmap) bitmap.recycle()
        }
    }

    private fun newBuffer(count: Long, extra: Long): IntArray {
        val runtime = Runtime.getRuntime()
        val free = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        // Sisakan 32 MB untuk preview dan tampilan.
        if (count > Int.MAX_VALUE || count * 4 + extra + 32_000_000L > free)
            throw IllegalStateException("Memori HP tidak cukup untuk resolusi ini")
        return IntArray(count.toInt())
    }

    private fun save(ext: String, mime: String, write: (OutputStream) -> Unit): String {
        val name = "Nyx_${System.currentTimeMillis()}.$ext"
        var writtenBytes = 0L
        class CountingOutputStream(private val target: OutputStream) : OutputStream() {
            override fun write(value: Int) {
                target.write(value)
                writtenBytes++
            }
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                target.write(buffer, offset, length)
                writtenBytes += length
            }
            override fun flush() = target.flush()
            override fun close() = target.close()
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/NyxCamera Untracked")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
            try {
                val output = context.contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Berkas tidak dapat dibuka")
                CountingOutputStream(output).use(write)
            } catch (e: Throwable) {
                context.contentResolver.delete(uri, null, null)
                throw e
            }
            lastSavedUri = uri
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
                ?: context.filesDir
            if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("Folder penyimpanan tidak dapat dibuat")
            val file = File(dir, name)
            try {
                CountingOutputStream(file.outputStream()).use(write)
            } catch (e: Throwable) {
                file.delete()
                throw e
            }
            lastSavedUri = Uri.fromFile(file)
        }
        val sizeMb = writtenBytes / (1024.0 * 1024.0)
        return "Tersimpan: $name • %.1f MB".format(sizeMb)
    }

    fun close() {
        if (closed) return
        closed = true
        val oldSession = session
        val oldDevice = device
        val oldReader = reader
        val oldPreview = preview
        try { jpegReader?.close() } catch (_: Exception) {}
        jpegReader = null
        session = null
        device = null
        reader = null
        preview = null
        try { oldSession?.stopRepeating() } catch (_: Exception) {}
        try { oldSession?.close() } catch (_: Exception) {}
        try { oldDevice?.close() } catch (_: Exception) {}
        while (true) {
            val image = images.poll() ?: break
            try { image.close() } catch (_: Exception) {}
        }
        saver.execute { try { oldReader?.close() } catch (_: Exception) {} }
        saver.shutdown()
        mergePool.shutdown()
        try { oldPreview?.release() } catch (_: Exception) {}
        thread.quitSafely()
    }
}
