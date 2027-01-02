package com.nyxcamera.untracked

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager

/**
 * Orientation source for Sky Guide. Rotation vector is preferred when present;
 * otherwise azimuth and pitch are derived from accelerometer + magnetometer.
 * The fallback intentionally does not require a gyroscope.
 */
class SkyOrientationSensor(
    context: Context,
    private val onOrientation: (azimuthDegrees: Float, altitudeDegrees: Float, accuracy: Int) -> Unit,
    private val onTilt: (altitudeDegrees: Float, rollDegrees: Float) -> Unit = { _, _ -> }
) : SensorEventListener {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotation = FloatArray(9)
    private val orientation = FloatArray(3)
    private val gravity = FloatArray(3)
    private val magnetic = FloatArray(3)
    private var hasGravity = false
    private var hasMagnetic = false
    private var accuracy = SensorManager.SENSOR_STATUS_UNRELIABLE
    private var hasFilteredOrientation = false
    private var filteredAzimuth = 0f
    private var filteredAltitude = 0f
    private val gyroscope = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val rotationVector = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    // This virtual sensor fuses accelerometer + magnetometer and does not need a gyroscope.
    private val geomagneticRotationVector = manager.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
    private val accelerometer = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val magnetometer = manager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
    @Suppress("DEPRECATION")
    private val legacyOrientation = manager.getDefaultSensor(Sensor.TYPE_ORIENTATION)
    // On phones without a gyroscope, prefer the explicitly geomagnetic vector.
    // It is designed to work from accelerometer + magnetometer alone.
    // Absolute azimuth is unavailable without a magnetic-field sensor.
    private val selectedVector = if (magnetometer == null) null else if (gyroscope == null) {
        geomagneticRotationVector
    } else rotationVector ?: geomagneticRotationVector
    val available: Boolean get() = magnetometer != null &&
        (selectedVector != null || accelerometer != null)
    val usingFallback: Boolean get() = available && gyroscope == null
    val diagnostic: String get() = buildList {
        add(if (gyroscope != null) "GYRO" else "NO-GYRO")
        add(if (rotationVector != null) "ROT" else "NO-ROT")
        add(if (geomagneticRotationVector != null) "GEO" else "NO-GEO")
        add(if (accelerometer != null) "ACC" else "NO-ACC")
        add(if (magnetometer != null) "MAG" else "NO-MAG")
        add(if (legacyOrientation != null) "ORI" else "NO-ORI")
    }.joinToString(" ")

    fun start(): Boolean {
        // Try the best fused source first. If registration fails, do not give up:
        // explicitly register accelerometer + magnetometer as the no-gyro path.
        if (selectedVector != null && manager.registerListener(
                this, selectedVector, SensorManager.SENSOR_DELAY_GAME
            )) return true

        manager.unregisterListener(this)
        if (accelerometer != null && magnetometer != null) {
            val a = manager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_GAME)
            val m = manager.registerListener(this, magnetometer, SensorManager.SENSOR_DELAY_GAME)
            if (a && m) return true
            manager.unregisterListener(this)
        }

        // On magnetometer-free devices, keep the accelerometer active for camera
        // altitude and roll. It does not provide absolute azimuth, so available
        // remains false and the visual star-pattern solver stays enabled.
        if (accelerometer != null && magnetometer == null) {
            return manager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_GAME)
        }
        return false
    }

    fun stop() { manager.unregisterListener(this) }

    override fun onAccuracyChanged(sensor: Sensor?, value: Int) { accuracy = value }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> {
                if (magnetometer == null) return
                SensorManager.getRotationMatrixFromVector(rotation, event.values)
                publish()
            }
            @Suppress("DEPRECATION")
            Sensor.TYPE_ORIENTATION -> {
                var azimuth = event.values[0]
                if (azimuth < 0f) azimuth += 360f
                onOrientation(azimuth, event.values[1].coerceIn(-90f, 90f), accuracy)
            }
            Sensor.TYPE_ACCELEROMETER -> {
                smooth(gravity, event.values)
                hasGravity = true
                if (magnetometer == null) {
                    val norm = kotlin.math.sqrt(
                        gravity[0] * gravity[0] +
                            gravity[1] * gravity[1] +
                            gravity[2] * gravity[2]
                    ).coerceAtLeast(0.001f)
                    val altitude = Math.toDegrees(
                        kotlin.math.asin((-gravity[2] / norm).coerceIn(-1f, 1f).toDouble())
                    ).toFloat().coerceIn(-90f, 90f)
                    val roll = Math.toDegrees(
                        kotlin.math.atan2(gravity[0].toDouble(), gravity[1].toDouble())
                    ).toFloat()
                    SkyAzimuthSolver.rollDegrees = roll
                    onTilt(altitude, roll)
                }
                calculateFallback()
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                smooth(magnetic, event.values)
                hasMagnetic = true
                calculateFallback()
            }
        }
    }

    private fun calculateFallback() {
        if (hasGravity && hasMagnetic && SensorManager.getRotationMatrix(rotation, null, gravity, magnetic)) publish()
    }

    private fun publish() {
        /*
         * Sky Guide is drawn over the REAR camera preview. The old implementation
         * used getOrientation()[0..1], which describes the phone's top edge/pitch,
         * not the direction the rear camera is pointing. A phone can therefore be
         * aimed at the sky while the catalogue is projected around the wrong
         * azimuth/altitude and appear empty or detached from the view.
         *
         * Android's rotation matrix maps device axes into the east/north/up world
         * frame. The rear camera optical axis is device -Z (the screen-facing
         * direction is +Z), so transform that vector using the third matrix column.
         * This works with both rotation-vector and accelerometer+magnetometer paths
         * and does not require a gyroscope.
         */
        val east = -rotation[2].toDouble()
        val north = -rotation[5].toDouble()
        val up = -rotation[8].toDouble()
        var azimuth = Math.toDegrees(kotlin.math.atan2(east, north)).toFloat()
        if (azimuth < 0f) azimuth += 360f
        val altitude = Math.toDegrees(kotlin.math.asin(up.coerceIn(-1.0, 1.0)))
            .toFloat().coerceIn(-90f, 90f)
        if (!hasFilteredOrientation) {
            filteredAzimuth = azimuth
            filteredAltitude = altitude
            hasFilteredOrientation = true
        } else {
            // Smooth the shortest circular azimuth path so crossing north (359° → 0°)
            // does not cause a long spin or a sudden jump in the sky overlay.
            val delta = ((azimuth - filteredAzimuth + 540f) % 360f) - 180f
            filteredAzimuth = (filteredAzimuth + 0.22f * delta + 360f) % 360f
            filteredAltitude += 0.22f * (altitude - filteredAltitude)
        }
        onOrientation(filteredAzimuth, filteredAltitude, accuracy)
    }

    private fun smooth(target: FloatArray, values: FloatArray) {
        val alpha = 0.18f
        for (i in 0..2) target[i] = if (target[i] == 0f) values[i] else target[i] + alpha * (values[i] - target[i])
    }
}
