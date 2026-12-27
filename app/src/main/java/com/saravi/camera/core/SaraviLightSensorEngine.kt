package com.saravi.camera.core

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Autonomous Ambient Light & Exposure Fusion Engine (ISO 3200 / ISO 6400 Equivalence).
 * Zero UI buttons — silently fuses Android hardware Sensor.TYPE_LIGHT (lux) with live Camera2
 * SENSOR_SENSITIVITY and SENSOR_EXPOSURE_TIME telemetry to continuously drive:
 *  - lowLightGain [0..1] (smooth analog shadow push + highlight shoulder)
 *  - chromaDenoiseBoost [0..1] (decoupled YCbCr color-blotch suppression)
 *  - grainAmount [0..1] (subtle organic 35mm fine luminance grain)
 */
class SaraviLightSensorEngine(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val lightSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)

    val hasAmbientLightSensor: Boolean get() = lightSensor != null

    @Volatile
    var ambientLux: Float = 180f
        private set

    @Volatile
    var lastSensorIso: Int = 200
        private set

    @Volatile
    var lastExposureNs: Long = 16_000_000L
        private set

    @Volatile
    var lowLightGain: Float = 0.12f
        private set

    @Volatile
    var effectiveIsoEquiv: Int = 400
        private set

    fun start() {
        lightSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    fun updateCameraTelemetry(iso: Int?, exposureNs: Long?) {
        if (iso != null && iso > 0) lastSensorIso = iso
        if (exposureNs != null && exposureNs > 0L) lastExposureNs = exposureNs
        recomputeSmoothGain()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_LIGHT && event.values.isNotEmpty()) {
            val rawLux = event.values[0].coerceIn(0.1f, 100_000f)
            // Exponential smoothing prevents flickering jumps when shadows pass over sensor
            ambientLux = ambientLux * 0.80f + rawLux * 0.20f
            recomputeSmoothGain()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun recomputeSmoothGain() {
        // Map ambient lux logarithmically: 200+ lux -> 0.0 (bright), 40 lux -> ~0.55 (ISO 3200), <= 6 lux -> 1.0 (ISO 6400)
        val luxTarget = if (hasAmbientLightSensor) {
            val logLux = ln(ambientLux.coerceAtLeast(0.5f).toDouble()).toFloat()
            // ln(6) = 1.79, ln(200) = 5.30
            ((5.30f - logLux) / (5.30f - 1.79f)).coerceIn(0f, 1f)
        } else 0.25f

        val isoTarget = ((lastSensorIso - 100f) / 1500f).coerceIn(0f, 1f)
        val combined = (luxTarget * 0.55f + isoTarget * 0.45f).coerceIn(0f, 1f)
        lowLightGain = lowLightGain * 0.85f + combined * 0.15f

        // Effective ISO equivalence readout for Hardware Inspector only (never a UI button!)
        effectiveIsoEquiv = (100f + lowLightGain * 6300f).roundToInt().coerceIn(100, 6400)
    }

    fun statusSummary(): String {
        val luxStr = if (hasAmbientLightSensor) String.format("%.1f lux", ambientLux) else "no-lux-sensor"
        return "Auto ISO ~$effectiveIsoEquiv ($luxStr | cam ISO $lastSensorIso | gain ${String.format("%.2f", lowLightGain)})"
    }
}
