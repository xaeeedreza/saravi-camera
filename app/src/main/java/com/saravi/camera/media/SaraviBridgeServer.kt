package com.saravi.camera.media

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Log
import com.saravi.camera.camera.SaraviYuvRingBuffer
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight local MJPEG HTTP server (port 8765) allowing Saravi Windows
 * to pull live frames directly from Galaxy A07 over Wi-Fi LAN or `adb forward tcp:8765 tcp:8765`.
 * Only runs when the user explicitly toggles the BRIDGE button.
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
            val out: OutputStream = socket.getOutputStream()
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
            val jpegOut = ByteArrayOutputStream(256 * 1024)
            while (running.get() && !socket.isClosed) {
                val latest = ringBuffer.snapshotLatest(1).firstOrNull()
                if (latest == null || latest.timestampNs == lastTs) {
                    Thread.sleep(20)
                    continue
                }
                lastTs = latest.timestampNs
                val nv21 = packNv21(latest.width, latest.height, latest.yPlane, latest.uPlane, latest.vPlane)
                jpegOut.reset()
                val yuv = YuvImage(nv21, ImageFormat.NV21, latest.width, latest.height, null)
                yuv.compressToJpeg(Rect(0, 0, latest.width, latest.height), 82, jpegOut)
                val jpg = jpegOut.toByteArray()

                val partHeader = (
                    "--saravi\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpg.size}\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII)
                out.write(partHeader)
                out.write(jpg)
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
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

    private fun packNv21(w: Int, h: Int, y: ByteArray, u: ByteArray, v: ByteArray): ByteArray {
        val ySize = w * h
        val uvCount = ((w + 1) / 2) * ((h + 1) / 2)
        val out = ByteArray(ySize + uvCount * 2)
        System.arraycopy(y, 0, out, 0, minOf(y.size, ySize))
        var dst = ySize
        for (i in 0 until uvCount) {
            if (dst + 1 >= out.size) break
            out[dst++] = if (i < v.size) v[i] else 128.toByte()
            out[dst++] = if (i < u.size) u[i] else 128.toByte()
        }
        return out
    }

    companion object {
        private const val TAG = "SaraviBridgeServer"
    }
}
