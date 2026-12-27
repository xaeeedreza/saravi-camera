package com.saravi.camera.camera

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.TonemapCurve
import android.os.Build
import com.saravi.camera.core.CameraSensorProfile
import com.saravi.camera.core.CaptureMode
import com.saravi.camera.core.FlashMode
import com.saravi.camera.core.SaraviQuirks
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Root replacement for CameraX's default CaptureRequestConfig / ExposureControl / ZoomControl.
 * Directly overrides HAL edge sharpening, noise reduction, tonemap curve, and zoom mapping
 * so Saravi owns image character instead of Samsung/Google defaults.
 */
object SaraviRequestTuner {

    private val LOG_CURVE_POINTS = floatArrayOf(
        0.00f, 0.06f,
        0.10f, 0.19f,
        0.25f, 0.36f,
        0.50f, 0.57f,
        0.75f, 0.77f,
        0.90f, 0.88f,
        1.00f, 0.96f
    )

    private val FILMIC_CURVE_POINTS = floatArrayOf(
        0.00f, 0.00f,
        0.12f, 0.10f,
        0.30f, 0.29f,
        0.55f, 0.58f,
        0.80f, 0.84f,
        0.93f, 0.94f,
        1.00f, 0.99f
    )

    data class CaptureTuning(
        val mode: CaptureMode,
        val hardwareZoom: Float,
        val flashMode: FlashMode,
        val evCompIndex: Int = 0,
        val isLogFlat: Boolean = false,
        val actionMode: Boolean = false,
        val manualIso: Int? = null,
        val manualExposureNs: Long? = null,
        val meteringRect: MeteringRectangle? = null,
        val lockAeAwb: Boolean = false
    )

    fun apply(
        builder: CaptureRequest.Builder,
        sensor: CameraSensorProfile,
        characteristics: CameraCharacteristics,
        tuning: CaptureTuning,
        isStillCapture: Boolean
    ) {
        val quirks = SaraviQuirks.activeProfile

        // 1. Suppress harsh default HAL oversharpening / watercolor denoising
        val edgeModes = characteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        if (edgeModes != null && quirks.preferMinimalHalSharpening) {
            val targetEdge = when {
                isStillCapture && edgeModes.contains(CaptureRequest.EDGE_MODE_HIGH_QUALITY) && !tuning.isLogFlat ->
                    CaptureRequest.EDGE_MODE_HIGH_QUALITY
                edgeModes.contains(CaptureRequest.EDGE_MODE_FAST) ->
                    CaptureRequest.EDGE_MODE_FAST
                edgeModes.contains(CaptureRequest.EDGE_MODE_OFF) ->
                    CaptureRequest.EDGE_MODE_OFF
                else -> CaptureRequest.EDGE_MODE_FAST
            }
            builder.set(CaptureRequest.EDGE_MODE, targetEdge)
        }

        val nrModes = characteristics.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        if (nrModes != null && quirks.preferMinimalHalDenoise) {
            val targetNr = when {
                tuning.mode == CaptureMode.NIGHT && nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY) ->
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) ->
                    CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST) ->
                    CaptureRequest.NOISE_REDUCTION_MODE_FAST
                else -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
            }
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, targetNr)
        }

        // 2. Optional custom Log-Flat / Filmic highlight rolloff tonemap curve (when HAL allows CONTRAST_CURVE)
        val tonemapModes = characteristics.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
        if (tonemapModes != null && tonemapModes.contains(CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)) {
            val pts = if (tuning.isLogFlat) LOG_CURVE_POINTS else FILMIC_CURVE_POINTS
            val curve = TonemapCurve(pts, pts, pts)
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
            builder.set(CaptureRequest.TONEMAP_CURVE, curve)
        }

        // 3. Hardware Zoom (CONTROL_ZOOM_RATIO on API 30+, SCALER_CROP_REGION fallback for API 26-29)
        val clampedZoom = tuning.hardwareZoom.coerceIn(1.0f, max(1.0f, sensor.maxHardwareZoom))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && sensor.supportsZoomRatioApi) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom)
        } else {
            val activeRect = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (activeRect != null) {
                val cropW = (activeRect.width() / clampedZoom).roundToInt().coerceAtLeast(1)
                val cropH = (activeRect.height() / clampedZoom).roundToInt().coerceAtLeast(1)
                val left = activeRect.left + (activeRect.width() - cropW) / 2
                val top = activeRect.top + (activeRect.height() - cropH) / 2
                builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
            }
        }

        // 4. Stabilization (OIS / EIS)
        val isVideoMode = tuning.mode == CaptureMode.VIDEO || tuning.mode == CaptureMode.CINEMATIC
        if (sensor.supportsOis) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }
        if (sensor.supportsEis) {
            val enableEis = isVideoMode && tuning.actionMode
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (enableEis) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }

        // 5. Face Detection (drives Apple Cinematic yellow/gray focus boxes on BOTH Rear and Selfie)
        if (sensor.supportsFaceDetect) {
            val faceModes = characteristics.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
            val bestFaceMode = when {
                faceModes?.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL) == true ->
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL
                faceModes?.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE) == true ->
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE
                else -> CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
            }
            builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, bestFaceMode)
        }

        // 6. Focus Mode
        val afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        if (afModes != null) {
            val preferredAf = if (isVideoMode) {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            } else {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            }
            when {
                afModes.contains(preferredAf) -> builder.set(CaptureRequest.CONTROL_AF_MODE, preferredAf)
                afModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO) ->
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                else -> builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            }
        }

        // 7. Manual Pro Overrides vs Smart Auto-Exposure + Bracketing
        if (tuning.mode == CaptureMode.PRO && sensor.supportsManualSensor &&
            tuning.manualIso != null && tuning.manualExposureNs != null
        ) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, tuning.manualIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, tuning.manualExposureNs)
        } else {
            val aeMode = when {
                !sensor.supportsFlash -> CaptureRequest.CONTROL_AE_MODE_ON
                tuning.flashMode == FlashMode.AUTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                tuning.flashMode == FlashMode.ON && isStillCapture -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else -> CaptureRequest.CONTROL_AE_MODE_ON
            }
            builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
            if (sensor.supportsFlash) {
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    if (tuning.flashMode == FlashMode.TORCH) CaptureRequest.FLASH_MODE_TORCH
                    else CaptureRequest.FLASH_MODE_OFF
                )
            }
            sensor.aeCompRange?.let { range ->
                val clampedEv = tuning.evCompIndex.coerceIn(range.lower, range.upper)
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clampedEv)
            }
        }

        // 8. Lock AE/AWB for consistent cinematic/pro recording
        builder.set(CaptureRequest.CONTROL_AE_LOCK, tuning.lockAeAwb)
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, tuning.lockAeAwb)

        // 9. Tap-to-focus / Metering rectangle (Rear + Front mirror-adjusted upstream)
        tuning.meteringRect?.let { rect ->
            val maxAfRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAeRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            if (maxAfRegions > 0) {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
            }
            if (maxAeRegions > 0) {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
            }
        }

        // 10. Frame rate lock for smooth cinema rhythm
        if (isVideoMode && sensor.maxFpsRange != null) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, sensor.maxFpsRange)
        }

        // 11. High-quality JPEG when still path is used
        if (isStillCapture) {
            builder.set(CaptureRequest.JPEG_QUALITY, 98.toByte())
        }
    }
}
