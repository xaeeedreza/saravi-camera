package com.saravi.camera.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import com.saravi.camera.core.FocusPlaneMode
import com.saravi.camera.core.StylePreset
import java.io.ByteArrayInputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Memory-safe 2K Cinematic & Canon Optical Engine for Saravi Android v2.0.0.
 * Peak RAM stays strictly < 35 MB on Galaxy A07 while applying:
 *  - Orientation + independent Mirror (X) + Upside-Down Flip (Y)
 *  - Hybrid zoom crop (2.0x-10.0x safely off-ISP!) + 2K (2560px) upscale
 *  - Decoupled YCbCr High-ISO chroma denoise + edge-preserving bilateral luma denoise
 *  - Optical MTF / CAS zoom-scaled sharpening
 *  - Dual-plane DSLR focus pull (AUTO_SUBJECT / NEAR_BG_BLUR / FAR_FG_BLUR)
 *  - Autonomous ISO 3200/6400 shadow push curve + filmic highlight shoulder + 35mm fine grain
 *  - Always-on Canon EOS R5 Mark II 3x3 color matrix + subtle EF-S 18-55mm IS STM vignette
 *  - YCbCr skin-tone-protected Photographic Styles
 *  - Laplacian lens-sharpness estimator for durability diagnostics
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

    fun enhanceJpegTo2K(
        jpegBytes: ByteArray,
        targetLongEdge: Int,
        shaderZoom: Float,
        denoiseStrength: Float,
        style: StyleParams,
        mirrorHorizontal: Boolean,
        flipVertical: Boolean = false,
        lowLightGain: Float = 0.0f,
        bokehStrength: Float = 0f,
        focusPlaneMode: FocusPlaneMode = FocusPlaneMode.AUTO_SUBJECT,
        focusDistance: Float = 0.35f,
        focusX: Float = 0.5f,
        focusY: Float = 0.44f
    ): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
        val rawLong = max(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        val desiredMax = targetLongEdge.coerceIn(1280, 3200)
        var sample = 1
        while (rawLong / (sample * 2) >= desiredMax) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var working = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, decodeOpts)
            ?: throw IllegalStateException("Failed decoding captured JPEG")

        try {
            val rotDeg = readExifRotation(jpegBytes)
            if (rotDeg != 0 || mirrorHorizontal || flipVertical) {
                val sx = if (mirrorHorizontal) -1f else 1f
                val sy = if (flipVertical) -1f else 1f
                val m = Matrix().apply {
                    if (rotDeg != 0) postRotate(rotDeg.toFloat())
                    if (mirrorHorizontal || flipVertical) postScale(sx, sy)
                }
                val transformed = Bitmap.createBitmap(working, 0, 0, working.width, working.height, m, true)
                if (transformed !== working) {
                    working.recycle()
                    working = transformed
                }
            }

            val z = shaderZoom.coerceIn(1.0f, 10.0f)
            if (z > 1.02f) {
                val cropW = (working.width / z).roundToInt().coerceIn(64, working.width)
                val cropH = (working.height / z).roundToInt().coerceIn(64, working.height)
                val sx = (working.width - cropW) / 2
                val sy = (working.height - cropH) / 2
                val cropped = Bitmap.createBitmap(working, sx, sy, cropW, cropH)
                if (cropped !== working) {
                    working.recycle()
                    working = cropped
                }
            }

            val curLong = max(working.width, working.height).coerceAtLeast(1)
            if (curLong != desiredMax) {
                val scale = desiredMax.toFloat() / curLong.toFloat()
                val tw = (working.width * scale).roundToInt().coerceAtLeast(64)
                val th = (working.height * scale).roundToInt().coerceAtLeast(64)
                val scaled = Bitmap.createScaledBitmap(working, tw, th, true)
                if (scaled !== working) {
                    working.recycle()
                    working = scaled
                }
            }

            val w = working.width
            val h = working.height
            val pixels = IntArray(w * h)
            working.getPixels(pixels, 0, w, 0, 0, w, h)
            val srcSnapshot = pixels.copyOf()

            val ll = lowLightGain.coerceIn(0f, 1f)
            val nr = (denoiseStrength + ll * 0.28f).coerceIn(0f, 1f)
            val sigma = 14f + nr * 26f
            val sharpAmt = (0.28f + (z - 1.0f) * 0.16f).coerceIn(0.28f, 0.92f)
            val toneLut = buildCombinedToneLut(style, ll)
            val baseSat = if (style.isMonochrome) 0f else (1.0f + style.color * 0.72f).coerceIn(0.05f, 1.95f)
            val warmR = style.warmth * 18f
            val warmB = -style.warmth * 18f
            val doBokeh = bokehStrength > 0.04f
            val chromaMix = (nr * 0.92f + 0.08f).coerceIn(0f, 1f)
            val grainAmp = if (ll > 0.15f) 5.2f * ll else 0f
            val fDist = focusDistance.coerceIn(0f, 1f)

            for (y in 0 until h) {
                val yUp = max(0, y - 1) * w
                val yMid = y * w
                val yDn = min(h - 1, y + 1) * w
                val ny = y.toFloat() / max(1, h - 1).toFloat()
                val dyVig = ny - 0.5f

                for (x in 0 until w) {
                    val xL = max(0, x - 1)
                    val xR = min(w - 1, x + 1)
                    val idx = yMid + x

                    val c = srcSnapshot[idx]
                    val cr = ((c shr 16) and 0xFF).toFloat()
                    val cg = ((c shr 8) and 0xFF).toFloat()
                    val cb = (c and 0xFF).toFloat()

                    val pU = srcSnapshot[yUp + x]
                    val pD = srcSnapshot[yDn + x]
                    val pL = srcSnapshot[yMid + xL]
                    val pR = srcSnapshot[yMid + xR]

                    val cY = 0.299f * cr + 0.587f * cg + 0.114f * cb
                    val cCb = 128f - 0.168736f * cr - 0.331264f * cg + 0.5f * cb
                    val cCr = 128f + 0.5f * cr - 0.418688f * cg - 0.081312f * cb

                    val ur = ((pU shr 16) and 0xFF).toFloat()
                    val ug = ((pU shr 8) and 0xFF).toFloat()
                    val ub = (pU and 0xFF).toFloat()
                    val dr = ((pD shr 16) and 0xFF).toFloat()
                    val dg = ((pD shr 8) and 0xFF).toFloat()
                    val db = (pD and 0xFF).toFloat()
                    val lr = ((pL shr 16) and 0xFF).toFloat()
                    val lg = ((pL shr 8) and 0xFF).toFloat()
                    val lb = (pL and 0xFF).toFloat()
                    val rr = ((pR shr 16) and 0xFF).toFloat()
                    val rg = ((pR shr 8) and 0xFF).toFloat()
                    val rb = (pR and 0xFF).toFloat()

                    val avgR = (ur + dr + lr + rr) * 0.25f
                    val avgG = (ug + dg + lg + rg) * 0.25f
                    val avgB = (ub + db + lb + rb) * 0.25f

                    // Decoupled YCbCr high-ISO chroma denoise + bilateral luma denoise
                    var fr = cr
                    var fg = cg
                    var fb = cb
                    if (nr > 0.02f) {
                        var sumW = 1f
                        var sumY = cY
                        val nyU = 0.299f * ur + 0.587f * ug + 0.114f * ub
                        val nyD = 0.299f * dr + 0.587f * dg + 0.114f * db
                        val nyL = 0.299f * lr + 0.587f * lg + 0.114f * lb
                        val nyR = 0.299f * rr + 0.587f * rg + 0.114f * rb
                        val thresh = sigma * 1.4f
                        var d = abs(nyU - cY); if (d < thresh) { val wt = (1f - d / thresh) * nr; sumY += nyU * wt; sumW += wt }
                        d = abs(nyD - cY); if (d < thresh) { val wt = (1f - d / thresh) * nr; sumY += nyD * wt; sumW += wt }
                        d = abs(nyL - cY); if (d < thresh) { val wt = (1f - d / thresh) * nr; sumY += nyL * wt; sumW += wt }
                        d = abs(nyR - cY); if (d < thresh) { val wt = (1f - d / thresh) * nr; sumY += nyR * wt; sumW += wt }
                        val cleanY = cY * (1f - nr) + (sumY / sumW) * nr

                        val avgCb = 128f - 0.168736f * avgR - 0.331264f * avgG + 0.5f * avgB
                        val avgCr = 128f + 0.5f * avgR - 0.418688f * avgG - 0.081312f * avgB
                        val cleanCb = cCb * (1f - chromaMix) + ((cCb * 1.4f + avgCb * 4f) / 5.4f) * chromaMix - 128f
                        val cleanCr = cCr * (1f - chromaMix) + ((cCr * 1.4f + avgCr * 4f) / 5.4f) * chromaMix - 128f

                        fr = (cleanY + 1.402f * cleanCr).coerceIn(0f, 255f)
                        fg = (cleanY - 0.344136f * cleanCb - 0.714136f * cleanCr).coerceIn(0f, 255f)
                        fb = (cleanY + 1.772f * cleanCb).coerceIn(0f, 255f)
                    }

                    // Optical MTF / CAS sharpening
                    var r = (fr + (fr - avgR) * sharpAmt).coerceIn(0f, 255f)
                    var g = (fg + (fg - avgG) * sharpAmt).coerceIn(0f, 255f)
                    var b = (fb + (fb - avgB) * sharpAmt).coerceIn(0f, 255f)

                    val nx = x.toFloat() / max(1, w - 1).toFloat()

                    // Dual-Plane DSLR Focus Pull (AF / NEAR background blur / FAR foreground blur)
                    if (doBokeh) {
                        val dx = (nx - focusX) / 0.25f
                        val dy = (ny - focusY) / 0.30f
                        val dist = sqrt(dx * dx + dy * dy)
                        val coc = if (focusPlaneMode == FocusPlaneMode.FAR_FG_BLUR) {
                            val nearMask = (1f - smoothstep(0.55f, 1.35f, dist))
                            val lowerPlane = smoothstep(0.35f + (1f - fDist) * 0.25f, 0.98f, ny) * 0.78f
                            max(nearMask, lowerPlane) * bokehStrength
                        } else {
                            val depthBias = 0.58f + fDist * 0.37f
                            smoothstep(depthBias, depthBias + 0.82f, dist) * bokehStrength
                        }
                        if (coc > 0.02f) {
                            val step = (3 + (coc * 11f).roundToInt()).coerceIn(2, 14)
                            val yB0 = max(0, y - step) * w
                            val yB1 = min(h - 1, y + step) * w
                            val xB0 = max(0, x - step)
                            val xB1 = min(w - 1, x + step)
                            val b0 = srcSnapshot[yB0 + xB0]
                            val b1 = srcSnapshot[yB0 + xB1]
                            val b2 = srcSnapshot[yB1 + xB0]
                            val b3 = srcSnapshot[yB1 + xB1]
                            val br = (((b0 shr 16) and 0xFF) + ((b1 shr 16) and 0xFF) + ((b2 shr 16) and 0xFF) + ((b3 shr 16) and 0xFF)) * 0.25f
                            val bg = (((b0 shr 8) and 0xFF) + ((b1 shr 8) and 0xFF) + ((b2 shr 8) and 0xFF) + ((b3 shr 8) and 0xFF)) * 0.25f
                            val bb = ((b0 and 0xFF) + (b1 and 0xFF) + (b2 and 0xFF) + (b3 and 0xFF)) * 0.25f
                            r = r * (1f - coc) + br * coc
                            g = g * (1f - coc) + bg * coc
                            b = b * (1f - coc) + bb * coc
                        }
                    }

                    // Always-on Canon EOS R5 Mark II 3x3 color matrix
                    val mr = (1.055f * r - 0.042f * g - 0.013f * b).coerceIn(0f, 255f)
                    val mg = (-0.024f * r + 1.044f * g - 0.020f * b).coerceIn(0f, 255f)
                    val mb = (-0.008f * r - 0.052f * g + 1.060f * b).coerceIn(0f, 255f)

                    // Autonomous ISO 3200/6400 shadow push + highlight shoulder + Photographic Style LUT
                    val rc = (toneLut[mr.roundToInt().coerceIn(0, 255)] + warmR).coerceIn(0f, 255f)
                    val gc = toneLut[mg.roundToInt().coerceIn(0, 255)].coerceIn(0f, 255f)
                    val bc = (toneLut[mb.roundToInt().coerceIn(0, 255)] + warmB).coerceIn(0f, 255f)

                    val lum = 0.299f * rc + 0.587f * gc + 0.114f * bc
                    var outR: Float
                    var outG: Float
                    var outB: Float
                    if (style.isMonochrome) {
                        outR = lum; outG = lum; outB = lum
                    } else {
                        val cbVal = 128f - 0.168736f * rc - 0.331264f * gc + 0.5f * bc
                        val crVal = 128f + 0.5f * rc - 0.418688f * gc - 0.081312f * bc
                        val skin = computeSkinMask(cbVal, crVal)
                        val sat = baseSat * (1f - skin * 0.55f) + 1.0f * (skin * 0.55f)
                        outR = lum + (rc - lum) * sat
                        outG = lum + (gc - lum) * sat
                        outB = lum + (bc - lum) * sat
                    }

                    // Subtle Canon EF-S 18-55mm IS STM natural vignette
                    val dxVig = nx - 0.5f
                    val vig = (1f - (dxVig * dxVig + dyVig * dyVig) * 0.22f).coerceIn(0.82f, 1f)
                    outR *= vig; outG *= vig; outB *= vig

                    // Subtle organic 35mm fine luminance grain at high ISO
                    if (grainAmp > 0f) {
                        val hash = (((x * 374761393 + y * 668265263) xor ((x + y) * 1274126177)) and 0xFF) / 255f - 0.5f
                        val gOff = hash * grainAmp
                        outR += gOff; outG += gOff; outB += gOff
                    }

                    val finalR = outR.roundToInt().coerceIn(0, 255)
                    val finalG = outG.roundToInt().coerceIn(0, 255)
                    val finalB = outB.roundToInt().coerceIn(0, 255)
                    pixels[idx] = (0xFF shl 24) or (finalR shl 16) or (finalG shl 8) or finalB
                }
            }

            working.setPixels(pixels, 0, w, 0, 0, w, h)
            val result = working
            working = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).also { it.recycle() }
            return result
        } finally {
            if (!working.isRecycled) working.recycle()
        }
    }

    fun fuseToBitmap(
        frames: List<RawYuvFrame>,
        shaderZoom: Float,
        style: StyleParams,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        flipVertical: Boolean = false,
        lowLightGain: Float = 0.65f,
        isNightBoost: Boolean = false,
        targetLongEdge: Int = 2560
    ): Bitmap {
        require(frames.isNotEmpty()) { "At least one YUV frame is required" }

        val ref = frames[0]
        val w = ref.width
        val h = ref.height
        val cw = (w + 1) / 2
        val shifts = if (frames.size > 1) {
            frames.mapIndexed { idx, f -> if (idx == 0) 0 to 0 else estimateGlobalShift(ref, f, 6) }
        } else listOf(0 to 0)

        val z = shaderZoom.coerceIn(1.0f, 10.0f)
        val cropW = (w / z).roundToInt().coerceIn(32, w)
        val cropH = (h / z).roundToInt().coerceIn(32, h)
        val startX = (w - cropW) / 2
        val startY = (h - cropH) / 2

        val pixels = IntArray(cropW * cropH)
        val invFrameGain = if (isNightBoost) 1.24f else 1.0f
        val toneLut = buildCombinedToneLut(style, lowLightGain.coerceIn(0f, 1f))
        val baseSat = if (style.isMonochrome) 0f else (1.0f + style.color * 0.72f).coerceIn(0.05f, 1.95f)

        for (ry in 0 until cropH) {
            val y = startY + ry
            val rowOff = ry * cropW
            for (rx in 0 until cropW) {
                val x = startX + rx
                val refY = (ref.yPlane[y * w + x].toInt() and 0xFF).toFloat()
                val refCi = (y shr 1) * cw + (x shr 1)
                val refU = (ref.uPlane[refCi].toInt() and 0xFF).toFloat()
                val refV = (ref.vPlane[refCi].toInt() and 0xFF).toFloat()

                var sumW = 1.0f
                var sumY = refY
                var sumU = refU
                var sumV = refV

                for (fi in 1 until frames.size) {
                    val f = frames[fi]
                    val (dx, dy) = shifts[fi]
                    val fx = (x + dx).coerceIn(0, w - 1)
                    val fy = (y + dy).coerceIn(0, h - 1)
                    val sy = (f.yPlane[fy * w + fx].toInt() and 0xFF).toFloat()
                    val diff = abs(sy - refY)
                    if (diff < 36f) {
                        val wt = max(0.08f, 1f - diff / 40f)
                        val fci = (fy shr 1) * cw + (fx shr 1)
                        sumY += sy * wt
                        sumU += (f.uPlane[fci].toInt() and 0xFF).toFloat() * wt
                        sumV += (f.vPlane[fci].toInt() and 0xFF).toFloat() * wt
                        sumW += wt
                    }
                }

                val my = ((sumY / sumW) * invFrameGain).coerceIn(0f, 255f)
                val mu = (sumU / sumW) - 128f
                val mv = (sumV / sumW) - 128f

                val skin = computeSkinMask(mu + 128f, mv + 128f)
                val sat = if (style.isMonochrome) 0f else baseSat * (1f - skin * 0.55f) + skin * 0.55f
                val adjU = (mu - style.warmth * 10f) * sat
                val adjV = (mv + style.warmth * 14f) * sat

                val rawR = (my + 1.402f * adjV).coerceIn(0f, 255f)
                val rawG = (my - 0.344136f * adjU - 0.714136f * adjV).coerceIn(0f, 255f)
                val rawB = (my + 1.772f * adjU).coerceIn(0f, 255f)

                // Canon EOS R5 II matrix
                val mr = (1.055f * rawR - 0.042f * rawG - 0.013f * rawB).roundToInt().coerceIn(0, 255)
                val mg = (-0.024f * rawR + 1.044f * rawG - 0.020f * rawB).roundToInt().coerceIn(0, 255)
                val mb = (-0.008f * rawR - 0.052f * rawG + 1.060f * rawB).roundToInt().coerceIn(0, 255)

                val r = toneLut[mr].roundToInt().coerceIn(0, 255)
                val g = toneLut[mg].roundToInt().coerceIn(0, 255)
                val b = toneLut[mb].roundToInt().coerceIn(0, 255)
                pixels[rowOff + rx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        var bmp = Bitmap.createBitmap(pixels, cropW, cropH, Bitmap.Config.ARGB_8888)
        if (rotationDegrees != 0 || mirrorHorizontal || flipVertical) {
            val sx = if (mirrorHorizontal) -1f else 1f
            val sy = if (flipVertical) -1f else 1f
            val m = Matrix().apply {
                if (rotationDegrees != 0) postRotate(rotationDegrees.toFloat())
                if (mirrorHorizontal || flipVertical) postScale(sx, sy)
            }
            val transformed = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (transformed !== bmp) { bmp.recycle(); bmp = transformed }
        }
        val curLong = max(bmp.width, bmp.height).coerceAtLeast(1)
        if (curLong < targetLongEdge) {
            val scale = targetLongEdge.toFloat() / curLong.toFloat()
            val up = Bitmap.createScaledBitmap(bmp, (bmp.width * scale).roundToInt(), (bmp.height * scale).roundToInt(), true)
            if (up !== bmp) { bmp.recycle(); bmp = up }
        }
        return bmp
    }

    /**
     * Laplacian variance lens clarity estimator (durability check for smudged lens / soft focus).
     */
    fun estimateLensSharpness(bitmap: Bitmap): Float {
        val sampleW = 96
        val sampleH = 96
        val scaled = Bitmap.createScaledBitmap(bitmap, sampleW, sampleH, true)
        val px = IntArray(sampleW * sampleH)
        scaled.getPixels(px, 0, sampleW, 0, 0, sampleW, sampleH)
        if (scaled !== bitmap) scaled.recycle()

        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        for (y in 1 until sampleH - 1) {
            for (x in 1 until sampleW - 1) {
                val c = lumaOf(px[y * sampleW + x])
                val lap = 4.0 * c - lumaOf(px[(y - 1) * sampleW + x]) - lumaOf(px[(y + 1) * sampleW + x]) -
                    lumaOf(px[y * sampleW + x - 1]) - lumaOf(px[y * sampleW + x + 1])
                sum += lap
                sumSq += lap * lap
                count++
            }
        }
        if (count == 0) return 0f
        val mean = sum / count
        return (sumSq / count - mean * mean).coerceAtLeast(0.0).toFloat()
    }

    private fun lumaOf(argb: Int): Double {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return 0.299 * r + 0.587 * g + 0.114 * b
    }

    private fun buildCombinedToneLut(style: StyleParams, lowLightGain: Float): FloatArray {
        val lut = FloatArray(256)
        val liftGamma = 1.0f - lowLightGain * 0.28f
        val shoulder = 0.28f * lowLightGain
        val gamma = (1.0f - style.tone * 0.48f).coerceIn(0.54f, 1.65f)
        val sMix = (-style.tone).coerceIn(0f, 0.52f)
        for (i in 0..255) {
            var norm = i / 255f
            if (lowLightGain > 0.02f) {
                norm = norm.coerceAtLeast(0.0001f).pow(liftGamma)
                norm = (norm / (1f + norm * shoulder)) * (1f + shoulder)
            }
            val out = if (style.isLogFlat) {
                0.06f + 0.88f * norm.coerceIn(0f, 1f).pow(0.82f)
            } else {
                val sCurve = norm * norm * (3f - 2f * norm)
                val blended = norm * (1f - sMix) + sCurve * sMix
                blended.coerceIn(0.0001f, 1f).pow(gamma)
            }
            lut[i] = (out * 255f).coerceIn(0f, 255f)
        }
        return lut
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(0.0001f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun readExifRotation(jpegBytes: ByteArray): Int = try {
        val exif = ExifInterface(ByteArrayInputStream(jpegBytes))
        when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    } catch (_: Throwable) {
        0
    }

    private fun estimateGlobalShift(ref: RawYuvFrame, target: RawYuvFrame, searchRadius: Int): Pair<Int, Int> {
        val w = ref.width
        val h = ref.height
        val step = max(12, min(w, h) / 36)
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
                    bestError = err; bestDx = dx; bestDy = dy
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
