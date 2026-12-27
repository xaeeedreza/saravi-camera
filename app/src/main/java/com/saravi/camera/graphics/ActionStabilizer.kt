package com.saravi.camera.graphics

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs

/**
 * Gyro-assisted Action Mode stabilizer driving smooth UV offset inside Saravi's GLSL vertex shader.
 * Gracefully degrades to zero offset if a budget device lacks a gyroscope.
 */
class ActionStabilizer(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    val hasGyroscope: Boolean get() = gyro != null

    @Volatile
    var enabled: Boolean = false
        set(value) {
            field = value
            if (!value) {
                offsetX = 0f
                offsetY = 0f
                velocityX = 0f
                velocityY = 0f
            }
        }

    @Volatile
    var offsetX: Float = 0f
        private set

    @Volatile
    var offsetY: Float = 0f
        private set

    private var velocityX = 0f
    private var velocityY = 0f
    private var lastTimestampNs = 0L
    private val maxOffset = 0.048f

    fun start() {
        gyro?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        lastTimestampNs = 0L
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!enabled || event.sensor.type != Sensor.TYPE_GYROSCOPE) return
        if (lastTimestampNs == 0L) {
            lastTimestampNs = event.timestamp
            return
        }
        val dt = ((event.timestamp - lastTimestampNs) / 1_000_000_000f).coerceIn(0f, 0.08f)
        lastTimestampNs = event.timestamp

        // Deadzone filters micro sensor bias drift
        val wx = if (abs(event.values[0]) < 0.02f) 0f else event.values[0]
        val wy = if (abs(event.values[1]) < 0.02f) 0f else event.values[1]

        // High-pass leaky integrator counteracts rapid handshake
        velocityX = velocityX * 0.86f + (-wy * dt * 0.35f)
        velocityY = velocityY * 0.86f + (wx * dt * 0.35f)

        offsetX = velocityX.coerceIn(-maxOffset, maxOffset)
        offsetY = velocityY.coerceIn(-maxOffset, maxOffset)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
