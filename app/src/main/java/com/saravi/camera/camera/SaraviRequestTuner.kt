package com.saravi.camera.camera

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.TonemapCurve
import android.os.Build
import android.util.Log
import com.saravi.camera.core.CameraSensorProfile
import com.saravi.camera.core.CaptureMode
import com.saravi.camera.core.FlashMode
import com.saravi.camera.core.SaraviQuirks
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Root replacement for CameraX's default CaptureRequestConfig / ExposureControl / ZoomControl.
 * Hardened for MediaTek Helio G99 & Samsung LIMITED HALs (Android 15):
 *  - Every optional key is guarded so unsupported vendor keys NEVER kill the repeating preview.
 *  - TONEMAP_MODE_CONTRAST_CURVE is ONLY enabled on FULL/LEVEL_3 devices (GPU shader handles Log/Filmic on LIMITED).
 */
object SaraviRequestTuner {

    private const val TAG = "SaraviRequestTuner"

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
        val isFullOrLevel3 = sensor.hardwareLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL ||
            sensor.hardwareLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3

        // 1. Edge sharpening — safe modes only on LIMITED HALs
        safeSet {
            val edgeModes = characteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            if (edgeModes != null) {
                val targetEdge = when {
                    isStillCapture && edgeModes.contains(CaptureRequest.EDGE_MODE_HIGH_QUALITY) && !tuning.isLogFlat ->
                        CaptureRequest.EDGE_MODE_HIGH_QUALITY
                    quirks.preferMinimalHalSharpening && edgeModes.contains(CaptureRequest.EDGE_MODE_FAST) ->
                        CaptureRequest.EDGE_MODE_FAST
                    edgeModes.contains(CaptureRequest.EDGE_MODE_FAST) ->
                        CaptureRequest.EDGE_MODE_FAST
                    else -> null
                }
                if (targetEdge != null) builder.set(CaptureRequest.EDGE_MODE, targetEdge)
            }
        }

        // 2. Hardware noise reduction — prioritize clean LOW-NOISE output for 2K quality
        safeSet {
            val nrModes = characteristics.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            if (nrModes != null) {
                val targetNr = when {
                    isStillCapture && nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY) ->
                        CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                    tuning.mode == CaptureMode.NIGHT && nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY) ->
                        CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                    nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST) ->
                        CaptureRequest.NOISE_REDUCTION_MODE_FAST
                    else -> null
                }
                if (targetNr != null) builder.set(CaptureRequest.NOISE_REDUCTION_MODE, targetNr)
            }
        }

        // 3. Hardware Tonemap Curve ONLY on FULL / LEVEL_3 (avoids black frames on MediaTek LIMITED HALs!)
        if (isFullOrLevel3) {
            safeSet {
                val tonemapModes = characteristics.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
                if (tonemapModes != null && tonemapModes.contains(CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)) {
                    val pts = if (tuning.isLogFlat) LOG_CURVE_POINTS else FILMIC_CURVE_POINTS
                    val curve = TonemapCurve(pts, pts, pts)
                    builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                    builder.set(CaptureRequest.TONEMAP_CURVE, curve)
                }
            }
        }

        // 4. Hardware Zoom (guarded for API 30+ minZoomRatio / SCALER_CROP_REGION fallback)
        safeSet {
            val clampedZoom = tuning.hardwareZoom.coerceIn(1.0f, max(1.0f, sensor.maxHardwareZoom))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && sensor.supportsZoomRatioApi) {
                val range = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                if (range != null) {
                    val safeZoom = clampedZoom.coerceIn(range.lower, range.upper)
                    builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, safeZoom)
                }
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
        }

        // 5. Stabilization (OIS / EIS)
        val isVideoMode = tuning.mode == CaptureMode.VIDEO || tuning.mode == CaptureMode.CINEMATIC
        safeSet {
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
        }

        // 6. Face Detection (drives Cinematic yellow/gray focus boxes on Rear & Selfie)
        safeSet {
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
        }

        // 7. Focus Mode
        safeSet {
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
        }

        // 8. Exposure / Flash / Manual Pro
        safeSet {
            if (tuning.mode == CaptureMode.PRO && sensor.supportsManualSensor &&
                tuning.manualIso != null && tuning.manualExposureNs != null
            ) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, tuning.manualIso)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, tuning.manualExposureNs)
            } else {
                val aeModes = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)
                val aeMode = when {
                    !sensor.supportsFlash -> CaptureRequest.CONTROL_AE_MODE_ON
                    tuning.flashMode == FlashMode.AUTO && aeModes?.contains(CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH) == true ->
                        CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                    tuning.flashMode == FlashMode.ON && isStillCapture && aeModes?.contains(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH) == true ->
                        CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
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
                    if (range.lower < range.upper) {
                        val clampedEv = tuning.evCompIndex.coerceIn(range.lower, range.upper)
                        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clampedEv)
                    }
                }
            }
        }

        // 9. Lock AE/AWB during Pro recording
        safeSet {
            builder.set(CaptureRequest.CONTROL_AE_LOCK, tuning.lockAeAwb)
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, tuning.lockAeAwb)
        }

        // 10. Metering rect
        tuning.meteringRect?.let { rect ->
            safeSet {
                val maxAfRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
                val maxAeRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
                if (maxAfRegions > 0) builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                if (maxAeRegions > 0) builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
            }
        }

        // 11. FPS range ONLY on video modes when confirmed supported
        if (isVideoMode && sensor.maxFpsRange != null) {
            safeSet {
                val available = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                if (available != null && available.contains(sensor.maxFpsRange)) {
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, sensor.maxFpsRange)
                }
            }
        }

        // 12. High-quality JPEG on still capture
        if (isStillCapture) {
            safeSet { builder.set(CaptureRequest.JPEG_QUALITY, 98.toByte()) }
        }
    }

    private inline fun safeSet(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.w(TAG, "Skipped unsupported Camera2 key: ${t.message}")
        }
    }
}
