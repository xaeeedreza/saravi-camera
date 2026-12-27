package com.saravi.camera.core

import android.os.Build

/**
 * Root-owned device quirk and tuning table replacing opaque CameraX defaults.
 * v2.0.0 CRITICAL FIX: Hard-caps maxSafeHardwareZoom = 2.0f across Samsung Galaxy A07 (Helio G99)
 * and generic devices so Camera2 ISP never receives >4x-5x hardware crop (prevents kernel reboot!).
 * All zoom beyond 2.0x (full Canon 18-55mm IS STM barrel up to 10x / 180mm) executes safely in GPU shader.
 */
object SaraviQuirks {

    data class TuningProfile(
        val profileName: String,
        val extraProbeCameraIds: List<String>,
        val forceYuvBurstOverHighResJpeg: Boolean,
        val preferMinimalHalSharpening: Boolean,
        val preferMinimalHalDenoise: Boolean,
        val targetVideoBitrateBps: Int,
        val targetVideoFps: Int,
        val maxYuvBufferImages: Int,
        val defaultDenoiseStrength: Float,
        val target2KLongEdge: Int,
        val maxSafeHardwareZoom: Float,
        val selfieRetinaFlashBoost: Float,
        val defaultMaxVirtualZoom: Float,
        val cropStabilizationMargin: Float,
        val allowHevcIfSupported: Boolean,
        val mirrorSelfieOutputByDefault: Boolean
    )

    val activeProfile: TuningProfile by lazy {
        val model = Build.MODEL.uppercase()
        val device = Build.DEVICE.uppercase()
        val manufacturer = Build.MANUFACTURER.uppercase()

        when {
            model.contains("A075") || model.contains("A076") || device.contains("A07") -> TuningProfile(
                profileName = "Galaxy A07 (Helio G99 • Canon 18-55 IS STM • Safe 2K)",
                extraProbeCameraIds = listOf("2", "3", "4", "20", "21", "50", "52"),
                forceYuvBurstOverHighResJpeg = false,
                preferMinimalHalSharpening = true,
                preferMinimalHalDenoise = false,
                targetVideoBitrateBps = 44_000_000,
                targetVideoFps = 60,
                maxYuvBufferImages = 4,
                defaultDenoiseStrength = 0.72f,
                target2KLongEdge = 2560,
                maxSafeHardwareZoom = 2.0f,
                selfieRetinaFlashBoost = 1.0f,
                defaultMaxVirtualZoom = 10.0f,
                cropStabilizationMargin = 0.12f,
                allowHevcIfSupported = true,
                mirrorSelfieOutputByDefault = true
            )

            model.contains("A750") || model.contains("A720") || model.contains("A710") -> TuningProfile(
                profileName = "Galaxy A7 Series (Canon 18-55 IS STM • Safe 2K)",
                extraProbeCameraIds = listOf("2", "3", "50", "52", "53"),
                forceYuvBurstOverHighResJpeg = false,
                preferMinimalHalSharpening = true,
                preferMinimalHalDenoise = false,
                targetVideoBitrateBps = 36_000_000,
                targetVideoFps = 30,
                maxYuvBufferImages = 3,
                defaultDenoiseStrength = 0.72f,
                target2KLongEdge = 2560,
                maxSafeHardwareZoom = 2.0f,
                selfieRetinaFlashBoost = 1.0f,
                defaultMaxVirtualZoom = 8.0f,
                cropStabilizationMargin = 0.12f,
                allowHevcIfSupported = false,
                mirrorSelfieOutputByDefault = true
            )

            manufacturer.contains("SAMSUNG") -> TuningProfile(
                profileName = "Samsung Generic (Canon 18-55 IS STM • Safe 2K)",
                extraProbeCameraIds = listOf("2", "3", "4", "20", "21", "50", "52", "53"),
                forceYuvBurstOverHighResJpeg = false,
                preferMinimalHalSharpening = true,
                preferMinimalHalDenoise = false,
                targetVideoBitrateBps = 42_000_000,
                targetVideoFps = 60,
                maxYuvBufferImages = 4,
                defaultDenoiseStrength = 0.70f,
                target2KLongEdge = 2560,
                maxSafeHardwareZoom = 2.0f,
                selfieRetinaFlashBoost = 1.0f,
                defaultMaxVirtualZoom = 10.0f,
                cropStabilizationMargin = 0.12f,
                allowHevcIfSupported = true,
                mirrorSelfieOutputByDefault = true
            )

            else -> TuningProfile(
                profileName = "Android Generic (Canon 18-55 IS STM • Safe 2K)",
                extraProbeCameraIds = listOf("2", "3", "4"),
                forceYuvBurstOverHighResJpeg = false,
                preferMinimalHalSharpening = true,
                preferMinimalHalDenoise = false,
                targetVideoBitrateBps = 42_000_000,
                targetVideoFps = 60,
                maxYuvBufferImages = 4,
                defaultDenoiseStrength = 0.70f,
                target2KLongEdge = 2560,
                maxSafeHardwareZoom = 2.0f,
                selfieRetinaFlashBoost = 1.0f,
                defaultMaxVirtualZoom = 10.0f,
                cropStabilizationMargin = 0.12f,
                allowHevcIfSupported = true,
                mirrorSelfieOutputByDefault = true
            )
        }
    }
}
