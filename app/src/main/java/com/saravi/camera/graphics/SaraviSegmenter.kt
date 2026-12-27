package com.saravi.camera.graphics

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real-time on-device AI Person/Subject Segmentation powered by Google ML Kit Selfie Segmentation.
 * Produces compact 0..255 single-channel alpha mattes for edge-accurate portrait & bokeh synthesis
 * on BOTH Rear and Selfie cameras without relying on hardware depth sensors.
 */
class SaraviSegmenter {

    data class MaskResult(
        val alphaBytes: ByteArray,
        val width: Int,
        val height: Int
    )

    private val busy = AtomicBoolean(false)
    private val segmenter: Segmenter? = try {
        val opts = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
            .enableRawSizeMask()
            .build()
        Segmentation.getClient(opts)
    } catch (_: Throwable) {
        null
    }

    val isAvailable: Boolean get() = segmenter != null

    fun processBitmapAsync(bitmap: Bitmap, onMask: (ByteArray, Int, Int) -> Unit) {
        val seg = segmenter ?: return
        if (!busy.compareAndSet(false, true)) return
        try {
            val input = InputImage.fromBitmap(bitmap, 0)
            seg.process(input)
                .addOnSuccessListener { mask ->
                    try {
                        val w = mask.width
                        val h = mask.height
                        val fb = mask.buffer.order(ByteOrder.nativeOrder()).asFloatBuffer()
                        val total = (w * h).coerceAtMost(fb.remaining())
                        val out = ByteArray(w * h)
                        for (i in 0 until total) {
                            val conf = fb.get(i).coerceIn(0f, 1f)
                            out[i] = (conf * 255f).toInt().toByte()
                        }
                        if (w > 0 && h > 0) onMask(out, w, h)
                    } catch (_: Throwable) {
                    } finally {
                        busy.set(false)
                    }
                }
                .addOnFailureListener {
                    busy.set(false)
                }
        } catch (_: Throwable) {
            busy.set(false)
        }
    }

    /**
     * Synchronous mask extraction for off-UI 2K master still capture (bounded timeout = 900ms).
     */
    fun segmentBitmapSync(bitmap: Bitmap, timeoutMs: Long = 900L): MaskResult? {
        val seg = segmenter ?: return null
        return try {
            val scaled = if (maxOf(bitmap.width, bitmap.height) > 512) {
                val s = 512f / maxOf(bitmap.width, bitmap.height).toFloat()
                Bitmap.createScaledBitmap(bitmap, (bitmap.width * s).toInt().coerceAtLeast(32), (bitmap.height * s).toInt().coerceAtLeast(32), true)
            } else bitmap
            val input = InputImage.fromBitmap(scaled, 0)
            val mask = Tasks.await(seg.process(input), timeoutMs, TimeUnit.MILLISECONDS)
            val w = mask.width
            val h = mask.height
            val fb = mask.buffer.order(ByteOrder.nativeOrder()).asFloatBuffer()
            val total = (w * h).coerceAtMost(fb.remaining())
            val out = ByteArray(w * h)
            for (i in 0 until total) {
                out[i] = (fb.get(i).coerceIn(0f, 1f) * 255f).toInt().toByte()
            }
            if (scaled !== bitmap) scaled.recycle()
            if (w > 0 && h > 0) MaskResult(out, w, h) else null
        } catch (_: Throwable) {
            null
        }
    }

    fun close() {
        try { segmenter?.close() } catch (_: Throwable) {}
    }
}
