package com.saravi.camera.core

import android.os.Build

/**
 * Root-owned device quirk and tuning table replacing opaque CameraX defaults.
 * Specifically tuned for Samsung Galaxy A07 (SM-A075 / Helio G99 / Mali-G57 MC2 / 50MP)
 * while preserving clean compatibility with Galaxy A7 (SM-A750 / SM-A720) and generic Android devices.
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
                profileName = "Samsung Galaxy A07 (Saravi Helio G99 Tuned)",
                extraProbeCameraIds = listOf("2", "3", "4", "20", "21", "50", "52"),
                forceYuvBurstOverHighResJpeg = false,
                preferMinimalHalSharpening = true,
                preferMinimalHalDenoise = true,
                targetVideoBitrateBps = 36_000_000,
                targetVideoFps = 30,
                maxYuvBufferImages = 6,
                selfieRetinaFlashBoost = 1.0f,
                defaultMaxVirtualZoom = 10.0f,
                cropStabilizationMargin = 0.12f,
                allowHevcIfSupported = true,
                mirrorSelfieOutputByDefault = true
            )

            model.contains("A750") || model.contains("A720") || model.contains("A710") -> TuningProfile(
                profileName = "Samsung Galaxy A7 Series (Saravi Legacy Tuned)",
                extraProbeCameraIds = listOf("2", "3", "50", "52", "53"),
                forceYuvBurstOverHighResJpeg = false,
                preferMinimalHalSharpening = true,
                preferMinimalHalDenoise = true,
                targetVideoBitrateBps = 28_000_000,
                targetVideoFps = 30,
                maxYuvBufferImages = 5,
                selfieRetinaFlashBoost = 1.0f,
                defaultMaxVirtualZoom = 8.0f,
                cropStabilizationMargin = 0.12f,
                allowHevcIfSupported = false,
                mirrorSelfieOutputByDefault = true
            )

            manufacturer.contains("SAMSUNG") -> TuningProfile(
                profileName = "Samsung Generic (Saravi Tuned)",
                extraProbeCameraIds = listOf("2", "3", "4", "20", "21", "50", "52", "53"),
                forceYuvBurstOverHighResJpeg = false,
                preferMinimalHalSharpening = true,
                preferMinimalHalDenoise = true,
                targetVideoBitrateBps = 32_000_000,
                targetVideoFps = 30,
                maxYuvBufferImages = 6,
                selfieRetinaFlashBoost = 1.0f,
                defaultMaxVirtualZoom = 10.0f,
                cropStabilizationMargin = 0.12f,
                allowHevcIfSupported = true,
                mirrorSelfieOutputByDefault = true
            )

            else -> TuningProfile(
                profileName = "Android Generic (Saravi Root Engine)",
                extraProbeCameraIds = listOf("2", "3", "4"),
                forceYuvBurstOverHighResJpeg = false,
                preferMinimalHalSharpening = true,
                preferMinimalHalDenoise = true,
                targetVideoBitrateBps = 32_000_000,
                targetVideoFps = 30,
                maxYuvBufferImages = 6,
                selfieRetinaFlashBoost = 1.0f,
                defaultMaxVirtualZoom = 10.0f,
                cropStabilizationMargin = 0.12f,
                allowHevcIfSupported = true,
                mirrorSelfieOutputByDefault = true
            )
        }
    }
}
