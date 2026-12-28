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
import com.saravi.camera.core.FocusPlaneMode
import com.saravi.camera.core.SaraviQuirks
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Root replacement for CameraX's CaptureRequestConfig / ExposureControl / ZoomControl (v3.0.0):
 *  - Double-locks hardware zoom <= SaraviQuirks.maxSafeHardwareZoom (2.0f) preventing Galaxy A07 >5x reboot!
 *  - Respects afLockActive so repeating requests NEVER clobber Samsung/MediaTek LIMITED tap-focus lock.
 *  - Supports 24/30/60 fps targets, 50/60Hz anti-banding, hardware manual focus distance, & PRO ISO/Shutter.
 */
object SaraviRequestTuner {

    private const val TAG = "SaraviRequestTuner"

    private val LOG_CURVE_POINTS = floatArrayOf(
        0.00f, 0.06f, 0.10f, 0.19f, 0.25f, 0.36f, 0.50f, 0.57f, 0.75f, 0.77f, 0.90f, 0.88f, 1.00f, 0.96f
    )
    private val FILMIC_CURVE_POINTS = floatArrayOf(
        0.00f, 0.00f, 0.12f, 0.10f, 0.30f, 0.29f, 0.55f, 0.58f, 0.80f, 0.84f, 0.93f, 0.94f, 1.00f, 0.99f
    )

    data class CaptureTuning(
        val mode: CaptureMode,
        val hardwareZoom: Float,
        val flashMode: FlashMode,
        val evCompIndex: Int = 0,
        val isLogFlat: Boolean = false,
        val actionMode: Boolean = false,
        val targetFps: Int = 60,
        val antiBanding50Hz: Boolean = true,
        val focusPlaneMode: FocusPlaneMode = FocusPlaneMode.AUTO_SUBJECT,
        val focusDistanceNorm: Float = 0.35f,
        val manualFocusOverride: Boolean = false,
        val afLockActive: Boolean = false,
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

        // 1. Edge mode
        safeSet {
            val edgeModes = characteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            if (edgeModes != null) {
                val targetEdge = when {
                    isStillCapture && edgeModes.contains(CaptureRequest.EDGE_MODE_HIGH_QUALITY) && !tuning.isLogFlat ->
                        CaptureRequest.EDGE_MODE_HIGH_QUALITY
                    edgeModes.contains(CaptureRequest.EDGE_MODE_FAST) -> CaptureRequest.EDGE_MODE_FAST
                    else -> null
                }
                if (targetEdge != null) builder.set(CaptureRequest.EDGE_MODE, targetEdge)
            }
        }

        // 2. Noise reduction mode
        safeSet {
            val nrModes = characteristics.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            if (nrModes != null) {
                val targetNr = when {
                    (isStillCapture || tuning.mode == CaptureMode.NIGHT) &&
                        nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY) ->
                        CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                    nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST) ->
                        CaptureRequest.NOISE_REDUCTION_MODE_FAST
                    else -> null
                }
                if (targetNr != null) builder.set(CaptureRequest.NOISE_REDUCTION_MODE, targetNr)
            }
        }

        // 3. Hardware Tonemap Curve ONLY on FULL/LEVEL_3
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

        // 4. Anti-banding (50Hz/60Hz)
        safeSet {
            val abModes = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)
            if (abModes != null) {
                val desired = if (tuning.antiBanding50Hz) CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_50HZ
                else CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_60HZ
                val chosen = when {
                    abModes.contains(desired) -> desired
                    abModes.contains(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO) ->
                        CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO
                    else -> null
                }
                if (chosen != null) builder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, chosen)
            }
        }

        // 5. HARD-LOCKED SAFE HARDWARE ZOOM (<= 2.0f prevents Galaxy A07 Helio G99 ISP reboot!)
        safeSet {
            val safeCap = min(max(1.0f, sensor.maxHardwareZoom), quirks.maxSafeHardwareZoom)
            val clampedZoom = tuning.hardwareZoom.coerceIn(1.0f, safeCap)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && sensor.supportsZoomRatioApi) {
                val range = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                if (range != null) {
                    val safeZoom = clampedZoom.coerceIn(range.lower, min(range.upper, quirks.maxSafeHardwareZoom))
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

        // 6. Stabilization (OIS / EIS)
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

        // 7. Face Detection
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

        // 8. Focus Mode — Respects tap-focus lock (afLockActive), hardware manual focus, and continuous AF
        safeSet {
            val afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            if (afModes != null) {
                // Ban CONTROL_AF_MODE_OFF on LIMITED/LEGACY HALs (Galaxy A07 LENS_FOCUS_DISTANCE is uncalibrated
                // and optically defocuses the entire frame before the GPU shader runs!).
                val wantManualFocus = isFullOrLevel3 &&
                    tuning.manualFocusOverride &&
                    sensor.minFocusDistance > 0.1f &&
                    afModes.contains(CaptureRequest.CONTROL_AF_MODE_OFF)
                if (wantManualFocus) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    val diopters = (1.0f - tuning.focusDistanceNorm.coerceIn(0f, 1f)) * sensor.minFocusDistance
                    builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters)
                } else if (tuning.afLockActive && afModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO)) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                } else {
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
        }

        // 9. Exposure / Flash / Manual Pro ISO & Shutter
        safeSet {
            if (tuning.mode == CaptureMode.PRO && sensor.supportsManualSensor &&
                tuning.manualIso != null && tuning.manualExposureNs != null
            ) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                val isoR = sensor.isoRange
                val expR = sensor.exposureTimeRangeNs
                val isoVal = if (isoR != null) tuning.manualIso.coerceIn(isoR.lower, isoR.upper) else tuning.manualIso
                val expVal = if (expR != null) tuning.manualExposureNs.coerceIn(expR.lower, expR.upper) else tuning.manualExposureNs
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, isoVal)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expVal)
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

        safeSet {
            builder.set(CaptureRequest.CONTROL_AE_LOCK, tuning.lockAeAwb)
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, tuning.lockAeAwb)
        }

        // Always pair AF + AE metering rectangles on Samsung/MediaTek LIMITED HAL
        tuning.meteringRect?.let { rect ->
            safeSet {
                val maxAfRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
                val maxAeRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
                if (maxAfRegions > 0) builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                if (maxAeRegions > 0) builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
            }
        }

        // 10. Target FPS (24 / 30 / 60 in video, keep smooth 12..30+ ceiling in photo/portrait indoors)
        safeSet {
            val available = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            if (!available.isNullOrEmpty()) {
                val chosen = if (isVideoMode) {
                    when {
                        tuning.targetFps >= 60 && sensor.fps60Range != null -> sensor.fps60Range
                        tuning.targetFps <= 24 -> available.minByOrNull { abs(it.upper - 24) * 10 + abs(it.lower - 24) }
                        else -> sensor.maxFpsRange
                    }
                } else {
                    available.filter { it.upper >= 30 && it.lower >= 10 }
                        .maxByOrNull { it.lower * 10 + it.upper }
                        ?: sensor.maxFpsRange
                }
                if (chosen != null && available.contains(chosen)) {
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, chosen)
                }
            }
        }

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
