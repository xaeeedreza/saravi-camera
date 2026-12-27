package com.saravi.camera.core

import kotlin.math.max
import kotlin.math.min

/**
 * Guarantees identical zoom & optical-step UX on BOTH Rear and Front (Selfie) cameras.
 * When hardware SCALER_CROP_REGION / CONTROL_ZOOM_RATIO hits its HAL ceiling (common on selfie sensors),
 * the remaining zoom factor is seamlessly delegated to OpenGL ES 3.0 bicubic/CAS shader magnification.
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
     * Exact same flagship focal-step ladder for rear and selfie.
     * Rear includes 0.5x only when the HAL actually exposes an ultrawide physical lens.
     */
    fun getZoomSteps(frontFacing: Boolean): List<Float> {
        return if (!frontFacing && rearUltra != null) {
            listOf(0.5f, 1.0f, 2.0f, 5.0f, 8.0f)
        } else {
            listOf(1.0f, 2.0f, 5.0f, 8.0f)
        }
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

        // Normalize zoom relative to the active sensor's 1x baseline
        val relativeToSensor = if (sensor.role == LensRole.REAR_ULTRA) {
            (clampedUi / 0.5f).coerceAtLeast(1.0f)
        } else {
            clampedUi.coerceAtLeast(1.0f)
        }

        val hwMax = max(1.0f, sensor.maxHardwareZoom)
        // Prefer clean hardware crop up to 2.5x/hwMax, then hand remaining magnification to GPU CAS shader
        val hardwareZoom = min(relativeToSensor, hwMax)
        val shaderZoom = (relativeToSensor / hardwareZoom).coerceAtLeast(1.0f)

        val baseMm = sensor.equiv35mmFocal.takeIf { it > 8f } ?: if (sensor.isFrontFacing) 26f else 24f
        val equivMm = (baseMm * relativeToSensor).toInt().coerceIn(12, 400)

        return SplitZoomCommand(
            uiZoom = clampedUi,
            hardwareZoom = hardwareZoom,
            shaderZoom = shaderZoom,
            equivMm = equivMm
        )
    }
}
