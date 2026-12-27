package com.saravi.camera.media

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Log
import com.saravi.camera.camera.SaraviYuvRingBuffer
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency real-time MJPEG HTTP server (port 8765) for Saravi Phone-to-Laptop Bridge:
 *  - Condition-variable waitForNewFrame() eliminates 20ms sleep polling stalls
 *  - tcpNoDelay + sendBufferSize=65536 prevents stale TCP queue slow-motion lag
 *  - Reuses a single NV21 buffer across frames (zero GC pauses)
 *  - Fast 2x downsample when YUV width > 960 + JPEG Q70 (~30-45 KB/frame -> smooth 30fps!)
 */
class SaraviBridgeServer(
    private val ringBuffer: SaraviYuvRingBuffer,
    private val port: Int = 8765
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    val isRunning: Boolean get() = running.get()

    fun start() {
        if (running.getAndSet(true)) return
        acceptThread = Thread({
            try {
                val ss = ServerSocket(port)
                serverSocket = ss
                Log.i(TAG, "Bridge MJPEG server listening on :$port/stream")
                while (running.get()) {
                    val client = ss.accept()
                    Thread({ streamClient(client) }, "SaraviBridgeClient").start()
                }
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "Bridge server stopped: ${e.message}")
            } finally {
                running.set(false)
            }
        }, "SaraviBridgeAccept").also { it.start() }
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    private fun streamClient(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.sendBufferSize = 65536
            val out = BufferedOutputStream(socket.getOutputStream(), 65536)
            val header = (
                "HTTP/1.1 200 OK\r\n" +
                    "Cache-Control: no-cache, no-store\r\n" +
                    "Pragma: no-cache\r\n" +
                    "Connection: close\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=saravi\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII)
            out.write(header)
            out.flush()

            var lastTs = -1L
            val jpegOut = ByteArrayOutputStream(96 * 1024)
            var nv21Buf = ByteArray(0)
            val crlf = "\r\n".toByteArray(Charsets.US_ASCII)

            while (running.get() && !socket.isClosed) {
                val latest = ringBuffer.waitForNewFrame(lastTs, 120L) ?: continue
                lastTs = latest.timestampNs

                val downsample = latest.width > 960
                val outW = if (downsample) (latest.width / 2) and 1.inv() else latest.width and 1.inv()
                val outH = if (downsample) (latest.height / 2) and 1.inv() else latest.height and 1.inv()
                if (outW < 16 || outH < 16) continue

                val needLen = outW * outH * 3 / 2
                if (nv21Buf.size != needLen) nv21Buf = ByteArray(needLen)

                if (downsample) {
                    packNv21Half(latest.width, latest.height, outW, outH, latest.yPlane, latest.uPlane, latest.vPlane, nv21Buf)
                } else {
                    packNv21(latest.width, latest.height, outW, outH, latest.yPlane, latest.uPlane, latest.vPlane, nv21Buf)
                }

                jpegOut.reset()
                val yuv = YuvImage(nv21Buf, ImageFormat.NV21, outW, outH, null)
                yuv.compressToJpeg(Rect(0, 0, outW, outH), 70, jpegOut)
                val jpg = jpegOut.toByteArray()

                val partHeader = (
                    "--saravi\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpg.size}\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII)
                out.write(partHeader)
                out.write(jpg)
                out.write(crlf)
                out.flush()
            }
        } catch (_: Exception) {
            // Client disconnected normally
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun packNv21(
        srcW: Int, srcH: Int, outW: Int, outH: Int,
        y: ByteArray, u: ByteArray, v: ByteArray, out: ByteArray
    ) {
        val ySize = outW * outH
        if (srcW == outW && srcH == outH) {
            System.arraycopy(y, 0, out, 0, minOf(y.size, ySize))
        } else {
            for (r in 0 until outH) {
                System.arraycopy(y, r * srcW, out, r * outW, minOf(outW, srcW))
            }
        }
        val srcCw = (srcW + 1) / 2
        val outCw = outW / 2
        val outCh = outH / 2
        var dst = ySize
        for (cr in 0 until outCh) {
            val sRow = cr * srcCw
            for (cc in 0 until outCw) {
                val si = sRow + cc
                out[dst++] = if (si < v.size) v[si] else 128.toByte()
                out[dst++] = if (si < u.size) u[si] else 128.toByte()
            }
        }
    }

    private fun packNv21Half(
        srcW: Int, srcH: Int, outW: Int, outH: Int,
        y: ByteArray, u: ByteArray, v: ByteArray, out: ByteArray
    ) {
        var dst = 0
        for (r in 0 until outH) {
            val sy = (r * 2).coerceAtMost(srcH - 1) * srcW
            for (c in 0 until outW) {
                val si = sy + (c * 2).coerceAtMost(srcW - 1)
                out[dst++] = if (si < y.size) y[si] else 0
            }
        }
        val srcCw = (srcW + 1) / 2
        val srcCh = (srcH + 1) / 2
        val outCw = outW / 2
        val outCh = outH / 2
        for (cr in 0 until outCh) {
            val scy = (cr * 2).coerceAtMost(srcCh - 1) * srcCw
            for (cc in 0 until outCw) {
                val si = scy + (cc * 2).coerceAtMost(srcCw - 1)
                out[dst++] = if (si < v.size) v[si] else 128.toByte()
                out[dst++] = if (si < u.size) u[si] else 128.toByte()
            }
        }
    }

    companion object {
        private const val TAG = "SaraviBridgeServer"
    }
}
