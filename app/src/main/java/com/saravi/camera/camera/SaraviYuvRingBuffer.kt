package com.saravi.camera.camera

import android.media.Image
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Compact owned copy of a raw YUV_420_888 camera frame extracted cleanly before releasing
 * the HAL ImageReader slot back to MediaTek/Samsung ISP. Prevents pipeline stalls on LIMITED HALs.
 */
data class RawYuvFrame(
    val width: Int,
    val height: Int,
    val timestampNs: Long,
    val yPlane: ByteArray,
    val uPlane: ByteArray,
    val vPlane: ByteArray
)

/**
 * Thread-safe fixed-capacity ring buffer for multi-frame HDR, Night, and Super-Res burst fusion.
 * Works identically for BOTH Rear 50MP/12.5MP and Front Selfie cameras.
 */
class SaraviYuvRingBuffer(private val capacity: Int = 6) {

    private val lock = ReentrantLock()
    private val frameReadyCond = lock.newCondition()
    private val ring = arrayOfNulls<RawYuvFrame>(capacity.coerceAtLeast(2))
    private var writeIndex = 0
    private var count = 0

    fun push(image: Image) {
        val w = image.width
        val h = image.height
        val y = extractPackedPlane(image.planes[0], w, h)
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        val u = extractPackedPlane(image.planes[1], cw, ch)
        val v = extractPackedPlane(image.planes[2], cw, ch)
        val frame = RawYuvFrame(
            width = w,
            height = h,
            timestampNs = image.timestamp,
            yPlane = y,
            uPlane = u,
            vPlane = v
        )
        lock.withLock {
            ring[writeIndex] = frame
            writeIndex = (writeIndex + 1) % ring.size
            if (count < ring.size) count++
            frameReadyCond.signalAll()
        }
    }

    /** Zero-polling event wait returning the newest frame as soon as ISP delivers it. */
    fun waitForNewFrame(lastTimestampNs: Long, timeoutMs: Long = 100L): RawYuvFrame? = lock.withLock {
        val latest = if (count > 0) ring[(writeIndex - 1 + ring.size) % ring.size] else null
        if (latest != null && latest.timestampNs != lastTimestampNs) return latest
        try {
            frameReadyCond.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            return null
        }
        val after = if (count > 0) ring[(writeIndex - 1 + ring.size) % ring.size] else null
        if (after != null && after.timestampNs != lastTimestampNs) after else null
    }

    fun snapshotLatest(maxFrames: Int): List<RawYuvFrame> = lock.withLock {
        val take = maxFrames.coerceAtMost(count)
        if (take <= 0) return emptyList()
        val out = ArrayList<RawYuvFrame>(take)
        for (i in 0 until take) {
            val idx = (writeIndex - 1 - i + ring.size) % ring.size
            ring[idx]?.let { out.add(it) }
        }
        out
    }

    fun clear() = lock.withLock {
        for (i in ring.indices) ring[i] = null
        writeIndex = 0
        count = 0
    }

    private fun extractPackedPlane(plane: Image.Plane, width: Int, height: Int): ByteArray {
        val buffer = plane.buffer.duplicate()
        buffer.rewind()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val out = ByteArray(width * height)

        if (pixelStride == 1 && rowStride == width) {
            val toRead = minOf(out.size, buffer.remaining())
            buffer.get(out, 0, toRead)
            return out
        }

        // Fast bulk row copy when pixelStride == 1 with row padding (no byte-by-byte loop!)
        if (pixelStride == 1) {
            val limit = buffer.limit()
            for (r in 0 until height) {
                val pos = r * rowStride
                if (pos >= limit) break
                val len = minOf(width, limit - pos)
                buffer.position(pos)
                buffer.get(out, r * width, len)
            }
            return out
        }

        val rowBytes = ByteArray(rowStride)
        var dst = 0
        for (r in 0 until height) {
            val remaining = buffer.remaining()
            if (remaining <= 0) break
            val readLen = minOf(rowStride, remaining)
            buffer.get(rowBytes, 0, readLen)
            var src = 0
            for (c in 0 until width) {
                out[dst++] = if (src < readLen) rowBytes[src] else 0
                src += pixelStride
            }
        }
        return out
    }
}
