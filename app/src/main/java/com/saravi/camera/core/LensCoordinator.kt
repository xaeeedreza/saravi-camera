package com.saravi.camera.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Guarantees identical Canon 18-55mm IS STM focal zoom UX on BOTH Rear and Front (Selfie) cameras.
 * v2.0.0 REBOOT GUARD: Hardware ISP zoom is strictly clamped to SaraviQuirks.maxSafeHardwareZoom (2.0f)
 * so Galaxy A07 Helio G99 never hits kernel/ISP reboot at >5x. Everything from 2.0x to 10.0x runs
 * smoothly in the GPU Optical MTF + Bicubic + CAS shader!
 */
data class SplitZoomCommand(
    val uiZoom: Float,
    val hardwareZoom: Float,
    val shaderZoom: Float,
    val equivMm: Int
)

class LensCoordinator(private val sensors: List<CameraSensorProfile>) {

    val rearMain: CameraSensorProfile? =
        sensors.firstOrNull { it.role == LensRole.REAR_MAIN }
            ?: sensors.firstOrNull { !it.isFrontFacing }

    val rearUltra: CameraSensorProfile? =
        sensors.firstOrNull { it.role == LensRole.REAR_ULTRA }

    val frontSelfie: CameraSensorProfile? =
        sensors.firstOrNull { it.role == LensRole.FRONT_SELFIE }
            ?: sensors.firstOrNull { it.isFrontFacing }

    fun getPrimarySensor(frontFacing: Boolean): CameraSensorProfile? {
        return if (frontFacing) frontSelfie ?: rearMain else rearMain ?: frontSelfie
    }

    /**
     * Always-on Canon EF-S 18-55mm IS STM barrel stops + extended 5x/8x super-tele reach.
     * Identical across Rear and Selfie (0.5x prepended only if physical ultrawide exists).
     */
    fun getLensFocalStops(frontFacing: Boolean): List<Pair<Float, String>> {
        val stops = mutableListOf<Pair<Float, String>>()
        if (!frontFacing && rearUltra != null) {
            stops.add(0.5f to "0.5x")
        }
        stops.add(1.0f to "18mm")
        stops.add(1.33f to "24mm")
        stops.add(1.94f to "35mm")
        stops.add(3.05f to "55mm")
        stops.add(5.0f to "5x")
        stops.add(8.0f to "8x")
        return stops
    }

    fun resolveSensorForZoom(frontFacing: Boolean, uiZoom: Float): CameraSensorProfile? {
        if (frontFacing) return frontSelfie ?: rearMain
        if (uiZoom < 0.95f && rearUltra != null) return rearUltra
        return rearMain ?: frontSelfie
    }

    fun splitZoom(
        sensor: CameraSensorProfile,
        requestedUiZoom: Float,
        maxVirtualZoom: Float = SaraviQuirks.activeProfile.defaultMaxVirtualZoom
    ): SplitZoomCommand {
        val minZoom = if (sensor.role == LensRole.REAR_ULTRA) 0.5f else 1.0f
        val clampedUi = requestedUiZoom.coerceIn(minZoom, maxVirtualZoom)

        val relativeToSensor = if (sensor.role == LensRole.REAR_ULTRA) {
            (clampedUi / 0.5f).coerceAtLeast(1.0f)
        } else {
            clampedUi.coerceAtLeast(1.0f)
        }

        // CRITICAL REBOOT GUARD: Never push > maxSafeHardwareZoom (2.0f) to hardware ISP!
        val safeHwCap = SaraviQuirks.activeProfile.maxSafeHardwareZoom.coerceAtLeast(1.0f)
        val safeHwMax = min(max(1.0f, sensor.maxHardwareZoom), safeHwCap)
        val hardwareZoom = min(relativeToSensor, safeHwMax)
        val shaderZoom = (relativeToSensor / hardwareZoom).coerceAtLeast(1.0f)

        // Canon EF-S 18-55mm IS STM barrel focal mapping: 1.0x = 18mm, 3.05x = 55mm, 10.0x = 180mm
        val equivMm = (18.0f * clampedUi).roundToInt().coerceIn(9, 200)

        return SplitZoomCommand(
            uiZoom = clampedUi,
            hardwareZoom = hardwareZoom,
            shaderZoom = shaderZoom,
            equivMm = equivMm
        )
    }
}
