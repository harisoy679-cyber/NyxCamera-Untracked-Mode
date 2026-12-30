package com.nyxcamera.untracked

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.PI

/**
 * Orientation source for the in-camera sky guide.
 *
 * Prefer the fused rotation-vector sensor when the device exposes it. On
 * phones without a gyroscope, fall back to the accelerometer + magnetometer
 * rotation matrix. The fallback is intentionally supported rather than
 * treating a missing gyroscope as a fatal capability.
 */
internal class SkyOrientationTracker(
    context: Context,
    private val onOrientation: (azimuthDegrees: Float, altitudeDegrees: Float, accuracy: Int) -> Unit
) : SensorEventListener {

    private val manager = context.applicationContext
        .getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotationVector = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val accelerometer = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val magnetometer = manager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

    private val gravity = FloatArray(3)
    private val magnetic = FloatArray(3)
    private val rotation = FloatArray(9)
    private val orientation = FloatArray(3)
    private var hasGravity = false
    private var hasMagnetic = false
    private var accuracy = SensorManager.SENSOR_STATUS_UNRELIABLE

    val usesGyroscopeAssistedSensor: Boolean
        get() = rotationVector != null

    val isAvailable: Boolean
        get() = rotationVector != null || (accelerometer != null && magnetometer != null)

    fun start() {
        rotationVector?.let {
            manager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        } ?: run {
            accelerometer?.let { manager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
            magnetometer?.let { manager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        }
    }

    fun stop() {
        manager.unregisterListener(this)
    }

    override fun onAccuracyChanged(sensor: Sensor?, value: Int) {
        if (sensor?.type == Sensor.TYPE_MAGNETIC_FIELD ||
            sensor?.type == Sensor.TYPE_ROTATION_VECTOR) {
            accuracy = value
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(rotation, event.values)
            publish()
            return
        }

        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                event.values.copyInto(gravity, endIndex = 3)
                hasGravity = true
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                event.values.copyInto(magnetic, endIndex = 3)
                hasMagnetic = true
            }
        }

        if (hasGravity && hasMagnetic &&
            SensorManager.getRotationMatrix(rotation, null, gravity, magnetic)) {
            publish()
        }
    }

    private fun publish() {
        SensorManager.getOrientation(rotation, orientation)
        val azimuth = ((orientation[0] * 180f / PI.toFloat()) + 360f) % 360f
        // Positive altitude means the top of the phone is tilted toward the sky.
        val altitude = orientation[1] * 180f / PI.toFloat()
        onOrientation(azimuth, altitude, accuracy)
    }
}
