package com.saravi.camera.core

import android.util.Range
import android.util.Size

enum class LensRole {
    REAR_ULTRA,
    REAR_MAIN,
    REAR_TELE,
    FRONT_SELFIE
}

enum class CaptureMode {
    CINEMATIC,
    VIDEO,
    PHOTO,
    PORTRAIT,
    PRO,
    NIGHT
}

enum class FlashMode {
    OFF,
    AUTO,
    ON,
    TORCH
}

enum class FocusPlaneMode(val shortLabel: String) {
    AUTO_SUBJECT("AF"),
    NEAR_BG_BLUR("BG"),
    FAR_FG_BLUR("FG"),
    TILT_PLANE("TILT")
}

enum class VideoFpsMode(val fps: Int) {
    FPS_24(24),
    FPS_30(30),
    FPS_60(60)
}

enum class GridOverlayMode(val shortLabel: String) {
    OFF("GRID:OFF"),
    THIRDS("3x3"),
    GOLDEN("GOLD"),
    CROSSHAIR("CROSS")
}

enum class TimerMode(val seconds: Int, val shortLabel: String) {
    OFF(0, "T:OFF"),
    SEC_3(3, "3s"),
    SEC_5(5, "5s"),
    SEC_10(10, "10s")
}

enum class VideoSpeedMode(val factor: Int, val shortLabel: String) {
    NORMAL_1X(1, "1x"),
    TIMELAPSE_2X(2, "TL:2x"),
    TIMELAPSE_5X(5, "TL:5x")
}

enum class StylePreset(
    val id: String,
    val label: String,
    val tone: Float,
    val color: Float,
    val warmth: Float,
    val isLogFlat: Boolean = false,
    val isMonochrome: Boolean = false
) {
    STANDARD("standard", "Canon R5", 0.0f, 0.0f, 0.0f),
    RICH_CONTRAST("rich", "Rich", -0.35f, 0.12f, 0.0f),
    VIBRANT("vibrant", "Vibrant", 0.05f, 0.45f, 0.04f),
    DRAMATIC("dramatic", "Dramatic", -0.55f, -0.15f, -0.05f),
    WARM_GOLD("warm", "Gold", 0.08f, 0.22f, 0.35f),
    COOL_ROSE("rose", "Rose", 0.10f, 0.10f, -0.25f),
    SARAVI_LOG("log", "C-Log", 0.30f, -0.55f, 0.0f, isLogFlat = true),
    MONO_NOIR("noir", "Noir", -0.40f, -1.0f, 0.0f, isMonochrome = true)
}

data class CameraSensorProfile(
    val cameraId: String,
    val role: LensRole,
    val isFrontFacing: Boolean,
    val sensorOrientation: Int,
    val hardwareLevel: Int,
    val hardwareLevelName: String,
    val focalLengthMm: Float,
    val equiv35mmFocal: Float,
    val physicalWidthMm: Float,
    val physicalHeightMm: Float,
    val maxJpegSize: Size,
    val highResJpegSize: Size?,
    val bestYuvBurstSize: Size,
    val bestPreviewSize: Size,
    val bestVideoSize: Size,
    val bestDirectVideoSize: Size = bestVideoSize,
    val maxHardwareZoom: Float,
    val supportsZoomRatioApi: Boolean,
    val supportsRaw: Boolean,
    val supportsEis: Boolean,
    val supportsOis: Boolean,
    val supportsFlash: Boolean,
    val supportsFaceDetect: Boolean,
    val supportsManualSensor: Boolean,
    val isoRange: Range<Int>?,
    val exposureTimeRangeNs: Range<Long>?,
    val aeCompRange: Range<Int>?,
    val aeCompStep: Float,
    val maxFpsRange: Range<Int>?,
    val fps60Range: Range<Int>? = null,
    val minFocusDistance: Float = 0f,
    val supportedExtensions: List<String> = emptyList()
) {
    val maxMegapixels: Float
        get() {
            val target = highResJpegSize ?: maxJpegSize
            return (target.width.toLong() * target.height.toLong()) / 1_000_000f
        }
}
