package com.saravi.camera.media

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.util.Log
import android.view.Surface
import com.saravi.camera.core.SaraviQuirks
import com.saravi.camera.graphics.CinematicFocusEngine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * High-bitrate MediaCodec + MediaMuxer recorder pulling frames directly from SaraviGlEngine.
 * Writes Cinematic focus/aperture keyframes into a companion .saravi.json sidecar for non-destructive review.
 */
class SaraviVideoRecorder(private val context: Context) {

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null

    private var inputSurface: Surface? = null
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false

    private val isRecording = AtomicBoolean(false)
    private var drainThread: Thread? = null
    private var audioThread: Thread? = null
    private var outputFile: File? = null

    var activeBitrateBps: Int = SaraviQuirks.activeProfile.targetVideoBitrateBps
        private set
    var activeCodecMime: String = MediaFormat.MIMETYPE_VIDEO_AVC
        private set

    @Volatile
    var lastAudioLevel: Float = 0f
        private set

    @SuppressLint("MissingPermission")
    fun start(
        width: Int,
        height: Int,
        fps: Int = SaraviQuirks.activeProfile.targetVideoFps,
        rotationHint: Int = 0
    ): Surface? {
        if (isRecording.get()) return inputSurface

        val tempDir = File(context.cacheDir, "recordings").also { it.mkdirs() }
        val file = File(tempDir, "SARAVI_${System.currentTimeMillis()}.mp4")
        outputFile = file

        val quirks = SaraviQuirks.activeProfile
        activeCodecMime = if (quirks.allowHevcIfSupported && isHevcEncoderAvailable()) {
            MediaFormat.MIMETYPE_VIDEO_HEVC
        } else {
            MediaFormat.MIMETYPE_VIDEO_AVC
        }
        activeBitrateBps = quirks.targetVideoBitrateBps

        return try {
            val videoFormat = MediaFormat.createVideoFormat(activeCodecMime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, activeBitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val vc = MediaCodec.createEncoderByType(activeCodecMime)
            vc.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surf = vc.createInputSurface()
            vc.start()
            videoCodec = vc
            inputSurface = surf

            val sampleRate = 48000
            val channelMask = AudioFormat.CHANNEL_IN_STEREO
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(4096)
            val audioFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf * 2)
            }
            val ac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            ac.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            ac.start()
            audioCodec = ac

            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            ).apply {
                if (state == AudioRecord.STATE_INITIALIZED) startRecording()
            }

            muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                setOrientationHint(rotationHint)
            }
            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted = false
            isRecording.set(true)

            audioThread = Thread(::feedAudioLoop, "SaraviAudioFeed").also { it.start() }
            drainThread = Thread(::drainEncodersLoop, "SaraviMuxerDrain").also { it.start() }
            surf
        } catch (e: Exception) {
            Log.e(TAG, "Recorder start failed: ${e.message}", e)
            stopAndExport(null, null)
            null
        }
    }

    fun stopAndExport(
        styleId: String?,
        focusKeyframes: List<CinematicFocusEngine.FocusKeyframe>?
    ): File? {
        if (!isRecording.getAndSet(false)) return null
        try {
            videoCodec?.signalEndOfInputStream()
        } catch (_: Exception) {
        }
        try {
            audioThread?.join(1500)
            drainThread?.join(2500)
        } catch (_: InterruptedException) {
        }

        val finished = outputFile
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        audioRecord?.release(); audioRecord = null
        audioCodec?.stop(); audioCodec?.release(); audioCodec = null
        videoCodec?.stop(); videoCodec?.release(); videoCodec = null
        inputSurface?.release(); inputSurface = null
        try {
            if (muxerStarted) muxer?.stop()
        } catch (_: Exception) {
        }
        muxer?.release(); muxer = null

        if (finished != null && finished.exists() && finished.length() > 0L) {
            val sidecar = if (!focusKeyframes.isNullOrEmpty() || styleId != null) {
                buildSidecarJson(styleId, focusKeyframes.orEmpty())
            } else null
            SaraviMediaStore.saveVideo(context, finished, sidecar)
            finished.delete()
            return finished
        }
        return null
    }

    private fun feedAudioLoop() {
        val rec = audioRecord ?: return
        val ac = audioCodec ?: return
        val pcm = ByteArray(2048)
        while (isRecording.get()) {
            val read = rec.read(pcm, 0, pcm.size)
            if (read <= 0) continue

            // Live VU meter RMS
            var sumSq = 0.0
            var i = 0
            while (i + 1 < read) {
                val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toFloat()
                sumSq += sample * sample
                i += 2
            }
            val rms = kotlin.math.sqrt(sumSq / (read / 2.0).coerceAtLeast(1.0)).toFloat() / 32768f
            lastAudioLevel = (rms * 4.5f).coerceIn(0f, 1f)

            val inIdx = ac.dequeueInputBuffer(10_000)
            if (inIdx >= 0) {
                val buf: ByteBuffer? = ac.getInputBuffer(inIdx)
                buf?.clear()
                buf?.put(pcm, 0, read)
                ac.queueInputBuffer(inIdx, 0, read, System.nanoTime() / 1000L, 0)
            }
        }
    }

    private fun drainEncodersLoop() {
        val vc = videoCodec ?: return
        val ac = audioCodec ?: return
        val m = muxer ?: return
        val vInfo = MediaCodec.BufferInfo()
        val aInfo = MediaCodec.BufferInfo()

        var postStopAttempts = 0
        while (isRecording.get() || (!muxerStarted && postStopAttempts < 40)) {
            drainOne(vc, vInfo, m, isVideo = true)
            drainOne(ac, aInfo, m, isVideo = false)
            if (!isRecording.get()) postStopAttempts++
        }
        // Final drain pass after EOS
        repeat(6) {
            drainOne(vc, vInfo, m, isVideo = true)
            drainOne(ac, aInfo, m, isVideo = false)
        }
    }

    private fun drainOne(codec: MediaCodec, info: MediaCodec.BufferInfo, m: MediaMuxer, isVideo: Boolean) {
        val outIdx = codec.dequeueOutputBuffer(info, 5_000)
        when {
            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                synchronized(this) {
                    val idx = m.addTrack(codec.outputFormat)
                    if (isVideo) videoTrackIndex = idx else audioTrackIndex = idx
                    if (!muxerStarted && videoTrackIndex >= 0 && audioTrackIndex >= 0) {
                        m.start()
                        muxerStarted = true
                    }
                }
            }
            outIdx >= 0 -> {
                val encoded = codec.getOutputBuffer(outIdx)
                if (encoded != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                    synchronized(this) {
                        val trackIdx = if (isVideo) videoTrackIndex else audioTrackIndex
                        if (muxerStarted && trackIdx >= 0) {
                            encoded.position(info.offset)
                            encoded.limit(info.offset + info.size)
                            m.writeSampleData(trackIdx, encoded, info)
                        }
                    }
                }
                codec.releaseOutputBuffer(outIdx, false)
            }
        }
    }

    private fun isHevcEncoderAvailable(): Boolean {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        return list.codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
        }
    }

    private fun buildSidecarJson(
        styleId: String?,
        keyframes: List<CinematicFocusEngine.FocusKeyframe>
    ): String {
        val obj = JSONObject().apply {
            put("app", "Saravi")
            put("style", styleId ?: "standard")
            put("codec", activeCodecMime)
            put("bitrateBps", activeBitrateBps)
            val arr = JSONArray()
            for (k in keyframes) {
                arr.put(JSONObject().apply {
                    put("tMs", k.timeMs)
                    put("x", k.x.toDouble())
                    put("y", k.y.toDouble())
                    put("f", k.apertureF.toDouble())
                })
            }
            put("cinematicFocusKeyframes", arr)
        }
        return obj.toString(2)
    }

    companion object {
        private const val TAG = "SaraviVideoRecorder"
    }
}
