package com.saravi.camera.media

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.util.Size
import android.view.Surface
import com.saravi.camera.core.SaraviQuirks
import com.saravi.camera.graphics.CinematicFocusEngine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 2K / 60fps-capable MediaCodec + MediaMuxer recorder pulling rendered frames from SaraviGlEngine:
 *  - Probes hardware encoder support: 2K QHD (1440x2560 @ 44 Mbps) -> 1080p (32 Mbps) -> 720p (18 Mbps)
 *  - Checks frame-rate support for 60fps with graceful fallback to 30fps
 *  - Audio-optional muxing: if mic is denied/busy, video STILL records cleanly
 *  - Atomic MediaStore export returning saved Uri? for instant corner Gallery refresh
 */
class SaraviVideoRecorder(private val context: Context) {

    data class EncoderProfile(
        val width: Int,
        val height: Int,
        val bitrateBps: Int,
        val fps: Int,
        val mime: String
    )

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null

    private var inputSurface: Surface? = null
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var hasAudioTrack = false
    private var muxerStarted = false
    @Volatile
    private var muxerStartNs = 0L
    private var videoPtsOffsetUs = Long.MIN_VALUE
    private var audioPtsOffsetUs = Long.MIN_VALUE
    private var lastMuxedVideoPtsUs = -1L
    private var lastMuxedAudioPtsUs = -1L
    private var videoGotKeyFrame = false
    private var totalAudioFrames = 0L

    private val isRecording = AtomicBoolean(false)
    private var drainThread: Thread? = null
    private var audioThread: Thread? = null
    private var outputFile: File? = null
    private var startTimeNs = 0L

    var activeBitrateBps: Int = SaraviQuirks.activeProfile.targetVideoBitrateBps
        private set
    var activeCodecMime: String = MediaFormat.MIMETYPE_VIDEO_AVC
        private set
    var activeProfile: EncoderProfile? = null
        private set

    @Volatile
    var lastAudioLevel: Float = 0f
        private set

    fun selectBestEncoderProfile(
        preferHevc: Boolean = SaraviQuirks.activeProfile.allowHevcIfSupported,
        targetFps: Int = SaraviQuirks.activeProfile.targetVideoFps,
        maxLongEdge: Int = 2560
    ): EncoderProfile {
        val mimes = if (preferHevc) {
            listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)
        } else {
            listOf(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
        val candidates = listOf(
            Triple(1440, 2560, 24_000_000), // True 2K portrait
            Triple(1080, 1920, 16_000_000), // Full HD portrait
            Triple(720, 1280, 8_000_000)    // Smooth 30fps HD (zero encoder backpressure!)
        ).filter { maxOf(it.first, it.second) <= maxLongEdge }
            .ifEmpty { listOf(Triple(720, 1280, 8_000_000)) }
        val fpsOptions = when {
            targetFps >= 60 -> listOf(60, 30)
            targetFps <= 24 -> listOf(24, 30)
            else -> listOf(30)
        }
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }

        for (fps in fpsOptions) {
            for (mime in mimes) {
                for (info in codecs) {
                    if (info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
                    val vCaps = try { info.getCapabilitiesForType(mime).videoCapabilities } catch (_: Throwable) { null } ?: continue
                    for ((w, h, br) in candidates) {
                        val sizeOk = try {
                            vCaps.areSizeAndRateSupported(w, h, fps.toDouble())
                        } catch (_: Throwable) {
                            vCaps.isSizeSupported(w, h)
                        }
                        if (sizeOk) {
                            return EncoderProfile(w, h, br, fps, mime)
                        }
                    }
                }
            }
        }
        return if (maxLongEdge <= 1280) {
            EncoderProfile(720, 1280, 8_000_000, 30, MediaFormat.MIMETYPE_VIDEO_AVC)
        } else {
            EncoderProfile(1080, 1920, 16_000_000, 30, MediaFormat.MIMETYPE_VIDEO_AVC)
        }
    }

    @SuppressLint("MissingPermission")
    fun start(
        targetFps: Int = SaraviQuirks.activeProfile.targetVideoFps,
        forcedSize: Size? = null,
        rotationHint: Int = 0,
        maxLongEdge: Int = 2560
    ): Pair<Surface, EncoderProfile>? {
        if (isRecording.get()) {
            val s = inputSurface
            val p = activeProfile
            if (s != null && p != null) return s to p
        }

        val candidates = if (forcedSize != null) {
            listOf(
                EncoderProfile(forcedSize.width, forcedSize.height, 24_000_000, minOf(targetFps, 30), MediaFormat.MIMETYPE_VIDEO_AVC),
                EncoderProfile(1280, 720, 14_000_000, 30, MediaFormat.MIMETYPE_VIDEO_AVC),
                EncoderProfile(720, 480, 8_000_000, 30, MediaFormat.MIMETYPE_VIDEO_AVC)
            ).distinctBy { "${it.width}x${it.height}@${it.fps}:${it.mime}" }
        } else {
            val best = selectBestEncoderProfile(targetFps = targetFps, maxLongEdge = maxLongEdge)
            buildList {
                add(best)
                if (maxLongEdge > 1280) add(EncoderProfile(1080, 1920, 16_000_000, 30, MediaFormat.MIMETYPE_VIDEO_AVC))
                add(EncoderProfile(720, 1280, 8_000_000, 30, MediaFormat.MIMETYPE_VIDEO_AVC))
            }.distinctBy { "${it.width}x${it.height}@${it.fps}:${it.mime}" }
        }

        val tempDir = File(context.cacheDir, "recordings").also { it.mkdirs() }
        val file = File(tempDir, "SARAVI_${System.currentTimeMillis()}.mp4")
        outputFile = file

        var chosenProfile: EncoderProfile? = null
        var vc: MediaCodec? = null
        var surf: Surface? = null
        for (cand in candidates) {
            var attemptCodec: MediaCodec? = null
            try {
                val videoFormat = MediaFormat.createVideoFormat(cand.mime, cand.width, cand.height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, cand.bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, cand.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                }
                attemptCodec = MediaCodec.createEncoderByType(cand.mime)
                attemptCodec.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val attemptSurf = attemptCodec.createInputSurface()
                attemptCodec.start()
                vc = attemptCodec
                surf = attemptSurf
                chosenProfile = cand
                break
            } catch (t: Throwable) {
                Log.w(TAG, "Encoder candidate ${cand.width}x${cand.height}@${cand.fps} (${cand.mime}) rejected: ${t.message}")
                try { attemptCodec?.release() } catch (_: Throwable) {}
            }
        }
        val profile = chosenProfile ?: return null
        val encoderSurf = surf ?: return null
        videoCodec = vc
        inputSurface = encoderSurf
        activeProfile = profile
        activeCodecMime = profile.mime
        activeBitrateBps = profile.bitrateBps

        return try {
            hasAudioTrack = false
            try {
                val sampleRate = 48000
                val channelMask = AudioFormat.CHANNEL_IN_STEREO
                val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
                    .coerceAtLeast(4096)
                val ar = AudioRecord(
                    MediaRecorder.AudioSource.CAMCORDER,
                    sampleRate,
                    channelMask,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                if (ar.state == AudioRecord.STATE_INITIALIZED) {
                    val audioFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
                        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                        setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf * 2)
                    }
                    val ac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                    ac.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    ac.start()
                    ar.startRecording()
                    audioRecord = ar
                    audioCodec = ac
                    hasAudioTrack = true
                } else {
                    ar.release()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Audio unavailable, continuing video-only: ${t.message}")
                hasAudioTrack = false
            }

            val normRot = when (((rotationHint % 360) + 360) % 360) {
                90 -> 90
                180 -> 180
                270 -> 270
                else -> 0
            }
            muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                setOrientationHint(normRot)
            }
            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted = false
            muxerStartNs = System.nanoTime()
            videoPtsOffsetUs = Long.MIN_VALUE
            audioPtsOffsetUs = Long.MIN_VALUE
            lastMuxedVideoPtsUs = -1L
            lastMuxedAudioPtsUs = -1L
            videoGotKeyFrame = false
            totalAudioFrames = 0L
            startTimeNs = System.nanoTime()
            isRecording.set(true)

            if (hasAudioTrack) {
                audioThread = Thread(::feedAudioLoop, "SaraviAudioFeed").also { it.start() }
            }
            drainThread = Thread(::drainEncodersLoop, "SaraviMuxerDrain").also { it.start() }
            encoderSurf to profile
        } catch (t: Throwable) {
            Log.e(TAG, "Recorder start failed: ${t.message}", t)
            cleanupInternal()
            null
        }
    }

    fun stopAndExport(
        styleId: String?,
        focusKeyframes: List<CinematicFocusEngine.FocusKeyframe>?
    ): Uri? {
        if (!isRecording.getAndSet(false)) {
            cleanupInternal()
            return null
        }
        try { videoCodec?.signalEndOfInputStream() } catch (_: Throwable) {}
        try { audioThread?.join(1500) } catch (_: InterruptedException) {}
        try { drainThread?.join(2500) } catch (_: InterruptedException) {}

        val finished = outputFile
        val didMux = muxerStarted
        cleanupInternal()

        if (didMux && finished != null && finished.exists() && finished.length() > 0L) {
            val sidecar = if (!focusKeyframes.isNullOrEmpty() || styleId != null) {
                buildSidecarJson(styleId, focusKeyframes.orEmpty())
            } else null
            val savedUri = SaraviMediaStore.saveVideo(context, finished, sidecar)
            try { finished.delete() } catch (_: Throwable) {}
            return savedUri
        }
        try { finished?.delete() } catch (_: Throwable) {}
        return null
    }

    private fun cleanupInternal() {
        try { audioRecord?.stop() } catch (_: Throwable) {}
        try { audioRecord?.release() } catch (_: Throwable) {}
        audioRecord = null
        try { audioCodec?.stop() } catch (_: Throwable) {}
        try { audioCodec?.release() } catch (_: Throwable) {}
        audioCodec = null
        try { videoCodec?.stop() } catch (_: Throwable) {}
        try { videoCodec?.release() } catch (_: Throwable) {}
        videoCodec = null
        try { inputSurface?.release() } catch (_: Throwable) {}
        inputSurface = null
        try { if (muxerStarted) muxer?.stop() } catch (_: Throwable) {}
        try { muxer?.release() } catch (_: Throwable) {}
        muxer = null
        muxerStarted = false
        audioThread = null
        drainThread = null
    }

    private fun feedAudioLoop() {
        val rec = audioRecord ?: return
        val ac = audioCodec ?: return
        val pcm = ByteArray(2048)
        val sampleRate = 48000L
        while (isRecording.get()) {
            try {
                val read = rec.read(pcm, 0, pcm.size)
                if (read <= 0) continue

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
                    // Deterministic sample-accurate audio PTS (16-bit stereo = 4 bytes/frame)
                    val ptsUs = (totalAudioFrames * 1_000_000L) / sampleRate
                    totalAudioFrames += (read / 4).toLong()
                    ac.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                }
            } catch (_: Throwable) {
                break
            }
        }
    }

    private fun drainEncodersLoop() {
        val vc = videoCodec ?: return
        val ac = audioCodec
        val m = muxer ?: return
        val vInfo = MediaCodec.BufferInfo()
        val aInfo = MediaCodec.BufferInfo()

        var postStopAttempts = 0
        while (isRecording.get() || (!muxerStarted && postStopAttempts < 40)) {
            drainOne(vc, vInfo, m, isVideo = true)
            if (hasAudioTrack && ac != null) drainOne(ac, aInfo, m, isVideo = false)
            if (!isRecording.get()) postStopAttempts++
        }
        repeat(6) {
            drainOne(vc, vInfo, m, isVideo = true)
            if (hasAudioTrack && ac != null) drainOne(ac, aInfo, m, isVideo = false)
        }
    }

    private fun drainOne(codec: MediaCodec, info: MediaCodec.BufferInfo, m: MediaMuxer, isVideo: Boolean) {
        val outIdx = try { codec.dequeueOutputBuffer(info, 5_000) } catch (_: Throwable) { return }
        when {
            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                synchronized(this) {
                    val idx = m.addTrack(codec.outputFormat)
                    if (isVideo) videoTrackIndex = idx else audioTrackIndex = idx
                    val audioReady = !hasAudioTrack || audioTrackIndex >= 0
                    if (!muxerStarted && videoTrackIndex >= 0 && audioReady) {
                        m.start()
                        muxerStarted = true
                        muxerStartNs = System.nanoTime()
                        videoPtsOffsetUs = Long.MIN_VALUE
                        audioPtsOffsetUs = Long.MIN_VALUE
                        lastMuxedVideoPtsUs = -1L
                        lastMuxedAudioPtsUs = -1L
                        videoGotKeyFrame = false
                        // Force immediate IDR keyframe so frame 0 renders without black/audio-only lead
                        try {
                            val syncParams = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
                            videoCodec?.setParameters(syncParams)
                        } catch (_: Throwable) {}
                    }
                }
            }
            outIdx >= 0 -> {
                val encoded = codec.getOutputBuffer(outIdx)
                if (encoded != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                    synchronized(this) {
                        val trackIdx = if (isVideo) videoTrackIndex else audioTrackIndex
                        if (muxerStarted && trackIdx >= 0) {
                            val wallUs = ((System.nanoTime() - muxerStartNs) / 1000L).coerceAtLeast(0L)
                            var shouldWrite = true
                            val normPts: Long
                            if (isVideo) {
                                val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                if (!videoGotKeyFrame && !isKey && wallUs <= 400_000L) {
                                    shouldWrite = false
                                    normPts = 0L
                                } else {
                                    videoGotKeyFrame = true
                                    if (videoPtsOffsetUs == Long.MIN_VALUE) {
                                        videoPtsOffsetUs = info.presentationTimeUs - wallUs
                                    }
                                    var p = info.presentationTimeUs - videoPtsOffsetUs
                                    if (lastMuxedVideoPtsUs >= 0L && (p < lastMuxedVideoPtsUs || p - lastMuxedVideoPtsUs > 2_000_000L)) {
                                        p = maxOf(wallUs, lastMuxedVideoPtsUs + 16_666L)
                                    } else {
                                        p = p.coerceAtLeast(lastMuxedVideoPtsUs + 1L)
                                    }
                                    lastMuxedVideoPtsUs = p
                                    normPts = p
                                }
                            } else {
                                // Hold leading audio briefly until video frame 0 has been anchored
                                if (videoPtsOffsetUs == Long.MIN_VALUE && wallUs <= 350_000L) {
                                    shouldWrite = false
                                    normPts = 0L
                                } else {
                                    if (audioPtsOffsetUs == Long.MIN_VALUE) {
                                        audioPtsOffsetUs = info.presentationTimeUs - wallUs
                                    }
                                    val p = (info.presentationTimeUs - audioPtsOffsetUs).coerceAtLeast(lastMuxedAudioPtsUs + 1L)
                                    lastMuxedAudioPtsUs = p
                                    normPts = p
                                }
                            }
                            if (shouldWrite) {
                                encoded.position(info.offset)
                                encoded.limit(info.offset + info.size)
                                val muxInfo = MediaCodec.BufferInfo().apply {
                                    set(info.offset, info.size, normPts, info.flags)
                                }
                                m.writeSampleData(trackIdx, encoded, muxInfo)
                            }
                        }
                    }
                }
                try { codec.releaseOutputBuffer(outIdx, false) } catch (_: Throwable) {}
            }
        }
    }

    private fun buildSidecarJson(
        styleId: String?,
        keyframes: List<CinematicFocusEngine.FocusKeyframe>
    ): String {
        val obj = JSONObject().apply {
            put("app", "Saravi")
            put("version", "3.6.0")
            put("optics", "Canon EOS R5 II + EF-S 18-55mm IS STM")
            put("resolution", "${activeProfile?.width}x${activeProfile?.height}")
            put("fps", activeProfile?.fps ?: 30)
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
                    put("dist", k.focusDistance.toDouble())
                    put("plane", k.planeMode)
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
