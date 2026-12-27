package com.saravi.camera.graphics

import com.saravi.camera.camera.SaraviCameraEngine

/**
 * Apple Cinematic Mode-inspired rack-focus engine.
 * Tracks detected faces (Rear AND Selfie mirror-corrected), locks onto the tapped or primary face,
 * and smoothly interpolates focal center + bokeh radii so focus pulls feel organic instead of snapping.
 */
class CinematicFocusEngine {

    data class FocusKeyframe(
        val timeMs: Long,
        val x: Float,
        val y: Float,
        val apertureF: Float
    )

    var targetX = 0.5f
        private set
    var targetY = 0.44f
        private set
    var currentX = 0.5f
        private set
    var currentY = 0.44f
        private set
    var radiusX = 0.24f
        private set
    var radiusY = 0.30f
        private set

    var apertureF: Float = 2.8f
        set(value) {
            field = value.coerceIn(1.4f, 16.0f)
        }

    var lockedManualTap = false
        private set
    var activeFaceIndex = 0
        private set

    val recordedKeyframes = mutableListOf<FocusKeyframe>()
    private var recordingStartMs = 0L

    val bokehStrength: Float
        get() = ((16.0f - apertureF) / (16.0f - 1.4f)).coerceIn(0f, 1f)

    fun startRecording() {
        recordedKeyframes.clear()
        recordingStartMs = System.currentTimeMillis()
        recordedKeyframes.add(FocusKeyframe(0L, currentX, currentY, apertureF))
    }

    fun onTapFocus(normX: Float, normY: Float, faces: List<SaraviCameraEngine.NormalizedFace>) {
        lockedManualTap = true
        val hitIdx = faces.indexOfFirst { normX in it.left..it.right && normY in it.top..it.bottom }
        if (hitIdx >= 0) {
            activeFaceIndex = hitIdx
            val f = faces[hitIdx]
            targetX = (f.left + f.right) * 0.5f
            targetY = (f.top + f.bottom) * 0.5f
            radiusX = ((f.right - f.left) * 0.85f).coerceIn(0.14f, 0.45f)
            radiusY = ((f.bottom - f.top) * 1.15f).coerceIn(0.18f, 0.52f)
        } else {
            targetX = normX.coerceIn(0.08f, 0.92f)
            targetY = normY.coerceIn(0.08f, 0.92f)
            radiusX = 0.22f
            radiusY = 0.26f
        }
        if (recordingStartMs > 0L) {
            recordedKeyframes.add(
                FocusKeyframe(System.currentTimeMillis() - recordingStartMs, targetX, targetY, apertureF)
            )
        }
    }

    fun updateFaces(faces: List<SaraviCameraEngine.NormalizedFace>) {
        if (faces.isEmpty()) return
        if (!lockedManualTap) {
            val best = faces.indices.maxByOrNull { i ->
                val f = faces[i]
                (f.right - f.left) * (f.bottom - f.top)
            } ?: 0
            activeFaceIndex = best
            val f = faces[best]
            targetX = (f.left + f.right) * 0.5f
            targetY = (f.top + f.bottom) * 0.5f
            radiusX = ((f.right - f.left) * 0.85f).coerceIn(0.14f, 0.45f)
            radiusY = ((f.bottom - f.top) * 1.15f).coerceIn(0.18f, 0.52f)
        }
    }

    fun tickSmoothing(alpha: Float = 0.16f) {
        currentX += (targetX - currentX) * alpha
        currentY += (targetY - currentY) * alpha
    }

    fun unlockAutoTracking() {
        lockedManualTap = false
    }

    fun stopRecording() {
        recordingStartMs = 0L
    }
}
