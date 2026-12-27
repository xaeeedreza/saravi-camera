package com.saravi.camera.camera

import android.graphics.Bitmap
import android.graphics.Matrix
import com.saravi.camera.core.StylePreset
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin computational photography engine for Saravi.
 * Bypasses missing native RAW/DNG on LIMITED Samsung HALs by aligning & merging multiple
 * YUV_420_888 burst frames, applying highlight/shadow HDR fusion, YCbCr skin-tone-aware
 * Apple-style Photographic Styles, digital-zoom crop with CAS sharpening, and Selfie mirroring.
 */
object MultiFrameEngine {

    data class StyleParams(
        val tone: Float,
        val color: Float,
        val warmth: Float,
        val isLogFlat: Boolean = false,
        val isMonochrome: Boolean = false
    ) {
        companion object {
            fun fromPreset(p: StylePreset) = StyleParams(
                tone = p.tone,
                color = p.color,
                warmth = p.warmth,
                isLogFlat = p.isLogFlat,
                isMonochrome = p.isMonochrome
            )
        }
    }

    /**
     * Merges a list of packed YUV frames into a sharpened, tone-mapped ARGB Bitmap.
     * Supports arbitrary shaderZoom (> 1.0x) on both Rear and Front Selfie cameras!
     */
    fun fuseToBitmap(
        frames: List<RawYuvFrame>,
        shaderZoom: Float,
        style: StyleParams,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        isNightBoost: Boolean = false
    ): Bitmap {
        require(frames.isNotEmpty()) { "At least one YUV frame is required" }

        val ref = frames[0]
        val w = ref.width
        val h = ref.height
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2

        val shifts = if (frames.size > 1) {
            frames.mapIndexed { idx, f ->
                if (idx == 0) 0 to 0 else estimateGlobalShift(ref, f, searchRadius = 8)
            }
        } else {
            listOf(0 to 0)
        }

        // Determine crop rectangle for shader zoom magnification
        val z = shaderZoom.coerceIn(1.0f, 10.0f)
        val cropW = (w / z).roundToInt().coerceIn(32, w)
        val cropH = (h / z).roundToInt().coerceIn(32, h)
        val startX = (w - cropW) / 2
        val startY = (h - cropH) / 2

        val mergedY = FloatArray(cropW * cropH)
        val mergedU = FloatArray(cropW * cropH)
        val mergedV = FloatArray(cropW * cropH)

        // Robust ghost-free weighted fusion across aligned frames
        val invFrameGain = if (isNightBoost) 1.28f else 1.0f
        for (ry in 0 until cropH) {
            val y = startY + ry
            val rowOffset = ry * cropW
            for (rx in 0 until cropW) {
                val x = startX + rx
                val refIdx = y * w + x
                val refY = (ref.yPlane[refIdx].toInt() and 0xFF).toFloat()

                val refCIdx = (y shr 1) * cw + (x shr 1)
                val refU = (ref.uPlane[refCIdx].toInt() and 0xFF).toFloat()
                val refV = (ref.vPlane[refCIdx].toInt() and 0xFF).toFloat()

                var sumW = 1.0f
                var sumY = refY
                var sumU = refU
                var sumV = refV

                for (fIdx in 1 until frames.size) {
                    val f = frames[fIdx]
                    val (dx, dy) = shifts[fIdx]
                    val fx = (x + dx).coerceIn(0, w - 1)
                    val fy = (y + dy).coerceIn(0, h - 1)
                    val sy = (f.yPlane[fy * w + fx].toInt() and 0xFF).toFloat()
                    val diff = abs(sy - refY)
                    // Suppress moving ghosts while keeping static shadows/highlights
                    if (diff < 38f) {
                        val wMotion = 1.0f - (diff / 42f)
                        val wExpo = 1.0f - abs((sy - 128f) / 145f) * 0.45f
                        val weight = max(0.05f, wMotion * wExpo)
                        val fcIdx = (fy shr 1) * cw + (fx shr 1)
                        sumY += sy * weight
                        sumU += (f.uPlane[fcIdx].toInt() and 0xFF).toFloat() * weight
                        sumV += (f.vPlane[fcIdx].toInt() and 0xFF).toFloat() * weight
                        sumW += weight
                    }
                }

                val outIdx = rowOffset + rx
                mergedY[outIdx] = (sumY / sumW) * invFrameGain
                mergedU[outIdx] = sumU / sumW
                mergedV[outIdx] = sumV / sumW
            }
        }

        // Contrast-Adaptive Sharpening strength increases gently with digital zoom factor
        val sharpenStrength = (0.28f + (z - 1.0f) * 0.14f).coerceIn(0.28f, 0.85f)
        val pixels = IntArray(cropW * cropH)

        for (ry in 0 until cropH) {
            val yUp = max(0, ry - 1) * cropW
            val yMid = ry * cropW
            val yDn = min(cropH - 1, ry + 1) * cropW
            for (rx in 0 until cropW) {
                val xL = max(0, rx - 1)
                val xR = min(cropW - 1, rx + 1)
                val idx = yMid + rx

                val c = mergedY[idx]
                val avgN = (mergedY[yUp + rx] + mergedY[yDn + rx] + mergedY[yMid + xL] + mergedY[yMid + xR]) * 0.25f
                val sharpY = (c + (c - avgN) * sharpenStrength).coerceIn(0f, 255f)
                val uVal = mergedU[idx] - 128f
                val vVal = mergedV[idx] - 128f

                // Skin-tone protection mask in YCbCr (Apple Photographic Styles concept)
                val skinMask = computeSkinMask(uVal + 128f, vVal + 128f)
                val satGain = if (style.isMonochrome) 0f else {
                    val baseSat = (1.0f + style.color * 0.65f).coerceIn(0.1f, 1.9f)
                    baseSat * (1f - skinMask * 0.55f) + 1.0f * (skinMask * 0.55f)
                }

                // Tone shift (shadow/contrast curve)
                val normY = sharpY / 255f
                val tonedY = if (style.isLogFlat) {
                    (0.06f + normY * 0.88f).coerceIn(0f, 1f)
                } else {
                    val gamma = (1.0f - style.tone * 0.45f).coerceIn(0.55f, 1.65f)
                    val sCurve = normY * normY * (3f - 2f * normY)
                    val mixAmt = (-style.tone).coerceIn(0f, 0.45f)
                    val curved = normY * (1f - mixAmt) + sCurve * mixAmt
                    Math.pow(curved.toDouble().coerceIn(0.0, 1.0), gamma.toDouble()).toFloat()
                } * 255f

                val adjU = (uVal - style.warmth * 10f) * satGain
                val adjV = (vVal + style.warmth * 14f) * satGain

                val r = (tonedY + 1.402f * adjV).roundToInt().coerceIn(0, 255)
                val g = (tonedY - 0.344136f * adjU - 0.714136f * adjV).roundToInt().coerceIn(0, 255)
                val b = (tonedY + 1.772f * adjU).roundToInt().coerceIn(0, 255)

                pixels[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val rawBmp = Bitmap.createBitmap(pixels, cropW, cropH, Bitmap.Config.ARGB_8888)
        if (rotationDegrees == 0 && !mirrorHorizontal && cropW == w && cropH == h) {
            return rawBmp
        }

        val matrix = Matrix().apply {
            if (rotationDegrees != 0) postRotate(rotationDegrees.toFloat())
            if (mirrorHorizontal) postScale(-1f, 1f)
        }
        val transformed = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true)
        if (transformed !== rawBmp) rawBmp.recycle()
        return transformed
    }

    /**
     * Fast subsampled luminance SAD alignment for handheld burst stability.
     */
    private fun estimateGlobalShift(ref: RawYuvFrame, target: RawYuvFrame, searchRadius: Int): Pair<Int, Int> {
        val w = ref.width
        val h = ref.height
        val step = max(12, min(w, h) / 48)
        val margin = searchRadius + 2
        var bestDx = 0
        var bestDy = 0
        var bestError = Long.MAX_VALUE

        for (dy in -searchRadius..searchRadius step 2) {
            for (dx in -searchRadius..searchRadius step 2) {
                var err = 0L
                var y = margin
                while (y < h - margin) {
                    var x = margin
                    while (x < w - margin) {
                        val a = ref.yPlane[y * w + x].toInt() and 0xFF
                        val b = target.yPlane[(y + dy) * w + (x + dx)].toInt() and 0xFF
                        err += abs(a - b)
                        x += step
                    }
                    y += step
                }
                if (err < bestError) {
                    bestError = err
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return bestDx to bestDy
    }

    private fun computeSkinMask(cb: Float, cr: Float): Float {
        val dCb = (cb - 108f) / 22f
        val dCr = (cr - 150f) / 22f
        val dist2 = dCb * dCb + dCr * dCr
        return if (dist2 >= 2.2f) 0f else (1f - dist2 / 2.2f).coerceIn(0f, 1f)
    }
}
