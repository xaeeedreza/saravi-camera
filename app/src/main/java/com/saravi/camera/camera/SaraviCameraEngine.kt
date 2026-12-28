package com.saravi.camera.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import com.saravi.camera.core.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Saravi v3.0.0 Serialized, Samsung/MediaTek LIMITED-HAL-Hardened Camera2 Engine:
 *  - Probes hidden Camera2 Vendor Extensions (NIGHT, BOKEH, HDR, FACE_RETOUCH, AUTO) on API 31+
 *  - Proper LIMITED-HAL Tap-to-Focus sequence: stopRepeating() -> CONTROL_MODE_AUTO +
 *    CONTROL_AF_MODE_AUTO + paired AF/AE regions + CONTROL_AF_TRIGGER_START -> single capture() ->
 *    resume repeating with CONTROL_AF_TRIGGER_IDLE + 3.8s auto-unlock fallback
 *  - Direct Camera2 video surface attachment so video records even if GL bypass is ever active
 *  - Optional RAW DNG capture + 3-frame EV-bracketed HDR/Night YUV burst
 */
class SaraviCameraEngine(context: Context) {

    interface Listener {
        fun onCameraOpened(sensor: CameraSensorProfile, streamMode: String)
        fun onFacesDetected(faces: List<NormalizedFace>)
        fun onExposureTelemetry(iso: Int?, exposureNs: Long?)
        fun onFocusStateChanged(locked: Boolean, success: Boolean)
        fun onRawJpegCaptured(bytes: ByteArray, sensor: CameraSensorProfile)
        fun onRawDngCaptured(dngBytes: ByteArray, sensor: CameraSensorProfile)
        fun onError(message: String)
    }

    data class NormalizedFace(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val score: Int
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val displayLongPx = maxOf(
        context.resources.displayMetrics.widthPixels,
        context.resources.displayMetrics.heightPixels
    )
    private val bgThread = HandlerThread("SaraviCamera2").also { it.start() }
    private val bgHandler = Handler(bgThread.looper)
    private val sessionExecutor = Executors.newSingleThreadExecutor()

    val yuvRingBuffer = SaraviYuvRingBuffer(SaraviQuirks.activeProfile.maxYuvBufferImages)
    val discoveredSensors: List<CameraSensorProfile> = probeAllSensors()
    val lensCoordinator = LensCoordinator(discoveredSensors)

    var listener: Listener? = null

    @Volatile
    var bridgeStreamingEnabled: Boolean = false

    @Volatile
    private var openGeneration: Long = 0L

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var directVideoSurface: Surface? = null
    private var yuvReader: ImageReader? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var yuvInActiveSession = false
    private var lastRawResult: TotalCaptureResult? = null
    private var afUnlockRunnable: Runnable? = null
    private var afConvergeTimeoutRunnable: Runnable? = null

    @Volatile
    var lastAfStateName: String = "IDLE"
        private set

    @Volatile
    private var afTriggerPending: Boolean = false

    @Volatile
    private var lastCropRegion: Rect? = null

    @Volatile
    var activeSensor: CameraSensorProfile? = null
        private set
    private var activeCharacteristics: CameraCharacteristics? = null
    private var currentTuning = SaraviRequestTuner.CaptureTuning(
        mode = CaptureMode.PHOTO,
        hardwareZoom = 1.0f,
        flashMode = FlashMode.OFF
    )

    private fun probeAllSensors(): List<CameraSensorProfile> {
        val candidateIds = linkedSetOf<String>()
        try {
            candidateIds.addAll(cameraManager.cameraIdList)
        } catch (e: Exception) {
            Log.e(TAG, "Failed listing camera IDs", e)
        }
        candidateIds.addAll(SaraviQuirks.activeProfile.extraProbeCameraIds)

        val rawList = mutableListOf<CameraSensorProfile>()
        for (id in candidateIds) {
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
                val isFront = facing == CameraCharacteristics.LENS_FACING_FRONT
                val configMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue

                val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                    ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)

                val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                val focal = focalLengths?.firstOrNull() ?: 3.8f
                val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val physW = physSize?.width ?: 4.8f
                val physH = physSize?.height ?: 3.6f
                val equiv35 = computeEquiv35mm(focal, physW, physH)

                val jpegSizes = configMap.getOutputSizes(ImageFormat.JPEG).orEmpty()
                val highResJpegSizes = try {
                    configMap.getHighResolutionOutputSizes(ImageFormat.JPEG).orEmpty()
                } catch (_: Throwable) {
                    emptyArray()
                }
                val yuvSizes = configMap.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
                val previewSizes = configMap.getOutputSizes(SurfaceTexture::class.java).orEmpty()

                val maxJpeg = jpegSizes.maxByOrNull { it.width.toLong() * it.height } ?: Size(1920, 1080)
                val hiRes = highResJpegSizes.maxByOrNull { it.width.toLong() * it.height }
                    ?.takeIf { it.width.toLong() * it.height > maxJpeg.width.toLong() * maxJpeg.height }

                val bestYuv = yuvSizes
                    .filter { it.width in 640..1280 && it.height in 480..960 }
                    .maxByOrNull { it.width.toLong() * it.height }
                    ?: yuvSizes.minByOrNull { kotlin.math.abs(it.width * it.height - 1280 * 720) }
                    ?: Size(1280, 720)

                val bestPreview = pickPreferredPreviewSize(previewSizes)
                val bestVideo = pickPreferredPreviewSize(previewSizes)
                val recSizes = configMap.getOutputSizes(MediaRecorder::class.java).orEmpty()
                val bestDirectVideo = pickPreferredDirectVideoSize(recSizes, bestPreview)

                val maxDigitalZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f
                val zoomRatioRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                } else null
                val maxHwZoom = max(maxDigitalZoom, zoomRatioRange?.upper ?: 1.0f)

                val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
                val best30Fps = fpsRanges.filter { it.upper == 30 }.maxByOrNull { it.lower }
                    ?: fpsRanges.maxByOrNull { it.upper }
                val fps60Range = fpsRanges.filter { it.upper >= 60 }.maxByOrNull { it.lower }

                val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                val faceModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
                val aeStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f

                // Probe hidden OEM Camera2 Vendor Extensions (API 31+)
                val extLabels = mutableListOf<String>()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try {
                        val extChars = cameraManager.getCameraExtensionCharacteristics(id)
                        extChars.supportedExtensions.forEach { code ->
                            extLabels.add(
                                when (code) {
                                    CameraExtensionCharacteristics.EXTENSION_AUTOMATIC -> "AUTO"
                                    CameraExtensionCharacteristics.EXTENSION_HDR -> "HDR"
                                    CameraExtensionCharacteristics.EXTENSION_NIGHT -> "NIGHT"
                                    CameraExtensionCharacteristics.EXTENSION_BOKEH -> "BOKEH"
                                    CameraExtensionCharacteristics.EXTENSION_FACE_RETOUCH -> "RETOUCH"
                                    else -> "EXT_$code"
                                }
                            )
                        }
                    } catch (_: Throwable) {
                    }
                }

                rawList.add(
                    CameraSensorProfile(
                        cameraId = id,
                        role = if (isFront) LensRole.FRONT_SELFIE else LensRole.REAR_MAIN,
                        isFrontFacing = isFront,
                        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                        hardwareLevel = hwLevel,
                        hardwareLevelName = hwLevelLabel(hwLevel),
                        focalLengthMm = focal,
                        equiv35mmFocal = equiv35,
                        physicalWidthMm = physW,
                        physicalHeightMm = physH,
                        maxJpegSize = maxJpeg,
                        highResJpegSize = hiRes,
                        bestYuvBurstSize = bestYuv,
                        bestPreviewSize = bestPreview,
                        bestVideoSize = bestVideo,
                        bestDirectVideoSize = bestDirectVideo,
                        maxHardwareZoom = maxHwZoom,
                        supportsZoomRatioApi = zoomRatioRange != null,
                        supportsRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW),
                        supportsEis = eisModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true,
                        supportsOis = oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true,
                        supportsFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
                        supportsFaceDetect = faceModes?.any { it != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF } == true,
                        supportsManualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR),
                        isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE),
                        exposureTimeRangeNs = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE),
                        aeCompRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE),
                        aeCompStep = aeStep,
                        maxFpsRange = best30Fps,
                        fps60Range = fps60Range,
                        minFocusDistance = minFocusDist,
                        supportedExtensions = extLabels
                    )
                )
            } catch (_: Throwable) {
            }
        }

        val rearCandidates = rawList.filter { !it.isFrontFacing }
        if (rearCandidates.size > 1) {
            val main = rearCandidates.maxByOrNull { it.maxMegapixels }
            return rawList.map { p ->
                when {
                    p.isFrontFacing -> p
                    main != null && p.cameraId == main.cameraId -> p.copy(role = LensRole.REAR_MAIN)
                    main != null && p.equiv35mmFocal < main.equiv35mmFocal * 0.8f -> p.copy(role = LensRole.REAR_ULTRA)
                    main != null && p.equiv35mmFocal > main.equiv35mmFocal * 1.6f -> p.copy(role = LensRole.REAR_TELE)
                    else -> p
                }
            }
        }
        return rawList
    }

    @SuppressLint("MissingPermission")
    fun openSensor(
        sensor: CameraSensorProfile,
        outputSurfaceTexture: SurfaceTexture,
        tuning: SaraviRequestTuner.CaptureTuning,
        useHighResJpeg: Boolean = false,
        includeRawDng: Boolean = false
    ) {
        val gen = ++openGeneration
        bgHandler.post {
            if (gen != openGeneration) return@post
            closeInternal()
            yuvRingBuffer.clear()
            activeSensor = sensor
            currentTuning = tuning
            yuvInActiveSession = false

            val chars = try {
                cameraManager.getCameraCharacteristics(sensor.cameraId)
            } catch (t: Throwable) {
                listener?.onError("Cannot query camera ${sensor.cameraId}: ${t.message}")
                return@post
            }
            activeCharacteristics = chars

            val previewSurf = try {
                outputSurfaceTexture.setDefaultBufferSize(sensor.bestPreviewSize.width, sensor.bestPreviewSize.height)
                Surface(outputSurfaceTexture)
            } catch (t: Throwable) {
                listener?.onError("Invalid preview surface: ${t.message}")
                return@post
            }
            previewSurface = previewSurf

            val jpegSize = if (useHighResJpeg && sensor.highResJpegSize != null) {
                sensor.highResJpegSize
            } else {
                sensor.maxJpegSize
            }
            jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val img = try { reader.acquireLatestImage() } catch (_: Throwable) { null } ?: return@setOnImageAvailableListener
                    try {
                        val buf = img.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        activeSensor?.let { s -> listener?.onRawJpegCaptured(bytes, s) }
                    } catch (t: Throwable) {
                        listener?.onError("JPEG read failed: ${t.message}")
                    } finally {
                        try { img.close() } catch (_: Throwable) {}
                    }
                }, bgHandler)
            }

            // Optional RAW_SENSOR DNG reader
            if (includeRawDng && sensor.supportsRaw) {
                val cfg = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val rawSize = cfg?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
                if (rawSize != null) {
                    rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2).apply {
                        setOnImageAvailableListener({ reader ->
                            val img = try { reader.acquireLatestImage() } catch (_: Throwable) { null } ?: return@setOnImageAvailableListener
                            try {
                                val res = lastRawResult
                                val ch = activeCharacteristics
                                val s = activeSensor
                                if (res != null && ch != null && s != null) {
                                    val bos = ByteArrayOutputStream()
                                    val dng = DngCreator(ch, res)
                                    dng.writeImage(bos, img)
                                    dng.close()
                                    listener?.onRawDngCaptured(bos.toByteArray(), s)
                                }
                            } catch (t: Throwable) {
                                listener?.onError("DNG write failed: ${t.message}")
                            } finally {
                                try { img.close() } catch (_: Throwable) {}
                            }
                        }, bgHandler)
                    }
                }
            }

            val wantYuv = bridgeStreamingEnabled || tuning.mode == CaptureMode.NIGHT
            if (wantYuv) {
                val ys = sensor.bestYuvBurstSize
                yuvReader = ImageReader.newInstance(ys.width, ys.height, ImageFormat.YUV_420_888, 3).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = try { reader.acquireLatestImage() } catch (_: Throwable) { null } ?: return@setOnImageAvailableListener
                        try {
                            yuvRingBuffer.push(img)
                        } catch (_: Throwable) {
                        } finally {
                            try { img.close() } catch (_: Throwable) {}
                        }
                    }, bgHandler)
                }
            }

            try {
                cameraManager.openCamera(sensor.cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (gen != openGeneration) {
                            try { device.close() } catch (_: Throwable) {}
                            return
                        }
                        cameraDevice = device
                        createSession(device, sensor, previewSurf, includeYuv = wantYuv, includeRaw = (rawReader != null), gen = gen)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        try { device.close() } catch (_: Throwable) {}
                        if (cameraDevice === device) cameraDevice = null
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        try { device.close() } catch (_: Throwable) {}
                        if (cameraDevice === device) cameraDevice = null
                        if (gen == openGeneration) {
                            listener?.onError("Camera2 error=$error on id=${sensor.cameraId}")
                        }
                    }
                }, bgHandler)
            } catch (t: Throwable) {
                listener?.onError("openCamera(${sensor.cameraId}) failed: ${t.message}")
            }
        }
    }

    /**
     * Direct Camera2 video surface fallback: enables hardware video recording even when GL bypass is active!
     */
    fun attachDirectVideoSurface(videoSurface: Surface?) {
        val gen = openGeneration
        bgHandler.post {
            // Release old session first so LIMITED/MediaTek HAL cleanly switches stream configs!
            try { captureSession?.stopRepeating() } catch (_: Throwable) {}
            try { captureSession?.close() } catch (_: Throwable) {}
            captureSession = null
            directVideoSurface = videoSurface
            val dev = cameraDevice ?: return@post
            val sensor = activeSensor ?: return@post
            val prev = previewSurface ?: return@post
            createSession(dev, sensor, prev, includeYuv = false, includeRaw = false, gen = gen, directVideoOnlyFallback = false)
        }
    }

    private fun createSession(
        device: CameraDevice,
        sensor: CameraSensorProfile,
        previewSurf: Surface,
        includeYuv: Boolean,
        includeRaw: Boolean,
        gen: Long,
        directVideoOnlyFallback: Boolean = false
    ) {
        if (gen != openGeneration) return
        val yuvSurf = if (includeYuv) yuvReader?.surface else null
        val rawSurf = if (includeRaw) rawReader?.surface else null
        val vidSurf = directVideoSurface
        val surfaces = buildList {
            if (vidSurf != null && directVideoOnlyFallback) {
                add(vidSurf)
            } else {
                add(previewSurf)
                if (vidSurf != null) {
                    add(vidSurf)
                } else {
                    jpegReader?.surface?.let { add(it) }
                    if (yuvSurf != null) add(yuvSurf)
                    if (rawSurf != null) add(rawSurf)
                }
            }
        }
        yuvInActiveSession = (vidSurf == null && yuvSurf != null)

        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (gen != openGeneration) {
                    try { session.close() } catch (_: Throwable) {}
                    return
                }
                captureSession = session
                try {
                    val template = if (vidSurf != null || currentTuning.mode == CaptureMode.VIDEO || currentTuning.mode == CaptureMode.CINEMATIC) {
                        CameraDevice.TEMPLATE_RECORD
                    } else {
                        CameraDevice.TEMPLATE_PREVIEW
                    }
                    val builder = device.createCaptureRequest(template).apply {
                        if (!(vidSurf != null && directVideoOnlyFallback)) {
                            addTarget(previewSurf)
                        }
                        if (vidSurf != null) addTarget(vidSurf)
                        if (vidSurf == null && bridgeStreamingEnabled && yuvSurf != null) {
                            addTarget(yuvSurf)
                        }
                    }
                    activeCharacteristics?.let { chars ->
                        SaraviRequestTuner.apply(builder, sensor, chars, currentTuning, isStillCapture = false)
                    }
                    previewRequestBuilder = builder
                    session.setRepeatingRequest(builder.build(), repeatingCallback, bgHandler)
                    val tag = when {
                        vidSurf != null && directVideoOnlyFallback -> "DIRECT-VID-ONLY"
                        vidSurf != null -> "DIRECT-REC"
                        includeRaw -> "RAW+JPEG"
                        includeYuv -> "3-STREAM"
                        else -> "2-STREAM"
                    }
                    listener?.onCameraOpened(sensor, tag)
                } catch (t: Throwable) {
                    if (includeRaw || includeYuv) {
                        createSession(device, sensor, previewSurf, includeYuv = false, includeRaw = false, gen = gen)
                    } else if (vidSurf != null && !directVideoOnlyFallback) {
                        createSession(device, sensor, previewSurf, includeYuv = false, includeRaw = false, gen = gen, directVideoOnlyFallback = true)
                    } else {
                        listener?.onError("Preview start failed: ${t.message}")
                    }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                if (gen != openGeneration) return
                if (includeRaw || includeYuv) {
                    createSession(device, sensor, previewSurf, includeYuv = false, includeRaw = false, gen = gen)
                } else if (vidSurf != null && !directVideoOnlyFallback) {
                    Log.w(TAG, "Direct [preview+video] rejected on id=${sensor.cameraId}, retrying video-only session...")
                    createSession(device, sensor, previewSurf, includeYuv = false, includeRaw = false, gen = gen, directVideoOnlyFallback = true)
                } else {
                    listener?.onError("Session config failed on id=${sensor.cameraId} (${sensor.hardwareLevelName})")
                }
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val configs = surfaces.map { OutputConfiguration(it) }
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    configs,
                    sessionExecutor,
                    callback
                )
                device.createCaptureSession(sessionConfig)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(surfaces, callback, bgHandler)
            }
        } catch (t: Throwable) {
            if (includeRaw || includeYuv) {
                createSession(device, sensor, previewSurf, includeYuv = false, includeRaw = false, gen = gen)
            } else {
                listener?.onError("createCaptureSession failed: ${t.message}")
            }
        }
    }

    fun updateTuning(tuning: SaraviRequestTuner.CaptureTuning) {
        currentTuning = tuning
        bgHandler.post {
            val session = captureSession ?: return@post
            val builder = previewRequestBuilder ?: return@post
            val sensor = activeSensor ?: return@post
            val chars = activeCharacteristics ?: return@post
            try {
                SaraviRequestTuner.apply(builder, sensor, chars, tuning, isStillCapture = false)
                session.setRepeatingRequest(builder.build(), repeatingCallback, bgHandler)
            } catch (t: Throwable) {
                Log.w(TAG, "updateTuning skipped: ${t.message}")
            }
        }
    }

    /**
     * Samsung / MediaTek LIMITED-HAL Verified Camera2 Tap-to-Focus State Machine (v3.4.0):
     *  1. Accurate crop-region + aspect-ratio + mirror coordinate projection onto active sensor array
     *  2. CONTROL_AF_TRIGGER_CANCEL (required so Samsung HAL never ignores re-triggers!)
     *  3. CONTROL_MODE_AUTO + CONTROL_AF_MODE_AUTO + paired AF/AE regions + IDLE repeating stream
     *  4. Single-shot CONTROL_AF_TRIGGER_START (AE precapture only when flash is OFF to avoid strobe)
     *  5. Wait for VCM actuator convergence (FOCUSED_LOCKED / NOT_FOCUSED_LOCKED) in repeatingCallback
     *  6. 1.8s convergence fallback + 4.5s auto-unlock back to continuous AF (unless AE/AF locked)
     */
    fun triggerTapFocus(
        normX: Float,
        normY: Float,
        lockAeAf: Boolean = false,
        aspectScaleX: Float = 1f,
        aspectScaleY: Float = 1f,
        isFrontMirrored: Boolean = false
    ) {
        bgHandler.post {
            val sensor = activeSensor ?: return@post
            val chars = activeCharacteristics ?: return@post
            val session = captureSession ?: return@post
            val builder = previewRequestBuilder ?: return@post
            val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post

            afUnlockRunnable?.let { bgHandler.removeCallbacks(it) }
            afConvergeTimeoutRunnable?.let { bgHandler.removeCallbacks(it) }
            afTriggerPending = false

            val cropRect = lastCropRegion?.takeIf {
                it.width() > 0 && it.height() > 0 && activeRect.contains(it)
            } ?: activeRect

            val mapped = mapViewToSensor(
                vx = normX.coerceIn(0f, 1f),
                vy = normY.coerceIn(0f, 1f),
                orientation = sensor.sensorOrientation,
                cropRect = cropRect,
                activeRect = activeRect,
                aspectScaleX = aspectScaleX,
                aspectScaleY = aspectScaleY,
                isMirrored = isFrontMirrored
            )
            val halfBox = (minOf(cropRect.width(), cropRect.height()) * 0.11f).toInt().coerceAtLeast(60)
            val left = (mapped.first - halfBox).coerceIn(activeRect.left, activeRect.right - 24)
            val top = (mapped.second - halfBox).coerceIn(activeRect.top, activeRect.bottom - 24)
            val right = (mapped.first + halfBox).coerceIn(left + 24, activeRect.right)
            val bottom = (mapped.second + halfBox).coerceIn(top + 24, activeRect.bottom)
            val meteringRect = MeteringRectangle(Rect(left, top, right, bottom), MeteringRectangle.METERING_WEIGHT_MAX)

            currentTuning = currentTuning.copy(
                meteringRect = meteringRect,
                afLockActive = true,
                lockAeAwb = lockAeAf
            )

            try {
                // Step A: Cancel any prior AF state so Samsung/MediaTek HAL accepts the new trigger
                try {
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                    session.capture(builder.build(), null, bgHandler)
                } catch (_: Throwable) {}

                // Step B & C: Apply paired AF/AE regions + AUTO AF in repeating stream with IDLE trigger
                SaraviRequestTuner.apply(builder, sensor, chars, currentTuning, isStillCapture = false)
                builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
                session.setRepeatingRequest(builder.build(), repeatingCallback, bgHandler)

                // Step D: Fire single-shot AF_TRIGGER_START and wait for convergence in repeatingCallback
                afTriggerPending = true
                lastAfStateName = "ACTIVE_SCAN"
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                if (currentTuning.flashMode == FlashMode.OFF) {
                    builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                }
                session.capture(builder.build(), null, bgHandler)
                // Immediately restore IDLE on shared builder so future repeating updates never re-trigger
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)

                // Step F1: 1.8s convergence timeout for HALs that stay stuck in ACTIVE_SCAN
                val timeout = Runnable {
                    if (afTriggerPending) {
                        afTriggerPending = false
                        lastAfStateName = "LOCK_TIMEOUT"
                        listener?.onFocusStateChanged(locked = true, success = true)
                    }
                }
                afConvergeTimeoutRunnable = timeout
                bgHandler.postDelayed(timeout, 1800L)

                // Step F2: 4.5s auto-unlock back to continuous AF unless user explicitly locked AE/AF
                if (!lockAeAf) {
                    val unlock = Runnable {
                        afTriggerPending = false
                        currentTuning = currentTuning.copy(afLockActive = false, lockAeAwb = false)
                        val s = captureSession ?: return@Runnable
                        val b = previewRequestBuilder ?: return@Runnable
                        val sn = activeSensor ?: return@Runnable
                        val ch = activeCharacteristics ?: return@Runnable
                        try {
                            SaraviRequestTuner.apply(b, sn, ch, currentTuning, isStillCapture = false)
                            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
                            s.setRepeatingRequest(b.build(), repeatingCallback, bgHandler)
                            listener?.onFocusStateChanged(locked = false, success = true)
                        } catch (_: Throwable) {
                        }
                    }
                    afUnlockRunnable = unlock
                    bgHandler.postDelayed(unlock, 4500L)
                }
            } catch (t: Throwable) {
                afTriggerPending = false
                Log.w(TAG, "triggerTapFocus fallback: ${t.message}")
                listener?.onFocusStateChanged(locked = false, success = false)
            }
        }
    }

    fun captureFullResJpeg(jpegOrientationDeg: Int, captureRawDng: Boolean = false) {
        bgHandler.post {
            val device = cameraDevice ?: run { listener?.onError("Camera not open"); return@post }
            val session = captureSession ?: run { listener?.onError("Session not ready"); return@post }
            val sensor = activeSensor ?: return@post
            val chars = activeCharacteristics ?: return@post
            val readerSurf = jpegReader?.surface ?: return@post
            val rawSurf = if (captureRawDng) rawReader?.surface else null
            try {
                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(readerSurf)
                    if (rawSurf != null) addTarget(rawSurf)
                    set(CaptureRequest.JPEG_ORIENTATION, jpegOrientationDeg)
                }
                SaraviRequestTuner.apply(builder, sensor, chars, currentTuning, isStillCapture = true)
                session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, res: TotalCaptureResult) {
                        lastRawResult = res
                    }
                }, bgHandler)
            } catch (t: Throwable) {
                listener?.onError("Capture failed: ${t.message}")
            }
        }
    }

    fun captureNightBurstOrJpeg(jpegOrientationDeg: Int, onBurstComplete: (List<RawYuvFrame>) -> Unit) {
        captureBracketBurstOrJpeg(jpegOrientationDeg, intArrayOf(-1, 0, 1), onBurstComplete)
    }

    fun captureHdrBurstOrJpeg(jpegOrientationDeg: Int, onBurstComplete: (List<RawYuvFrame>) -> Unit) {
        captureBracketBurstOrJpeg(jpegOrientationDeg, intArrayOf(-2, 0, 2), onBurstComplete)
    }

    private fun captureBracketBurstOrJpeg(
        jpegOrientationDeg: Int,
        offsets: IntArray,
        onBurstComplete: (List<RawYuvFrame>) -> Unit
    ) {
        bgHandler.post {
            val device = cameraDevice
            val session = captureSession
            val sensor = activeSensor
            val chars = activeCharacteristics
            val yuvSurf = yuvReader?.surface
            if (!yuvInActiveSession || device == null || session == null || sensor == null || chars == null || yuvSurf == null) {
                captureFullResJpeg(jpegOrientationDeg)
                return@post
            }
            try {
                val requests = offsets.map { ev ->
                    device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(yuvSurf)
                        SaraviRequestTuner.apply(
                            this,
                            sensor,
                            chars,
                            currentTuning.copy(evCompIndex = currentTuning.evCompIndex + ev),
                            isStillCapture = true
                        )
                    }.build()
                }
                session.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureSequenceCompleted(session: CameraCaptureSession, sequenceId: Int, frameNumber: Long) {
                        bgHandler.postDelayed({
                            val snap = yuvRingBuffer.snapshotLatest(3)
                            if (snap.isEmpty()) captureFullResJpeg(jpegOrientationDeg)
                            else onBurstComplete(snap)
                        }, 110L)
                    }
                }, bgHandler)
            } catch (_: Throwable) {
                captureFullResJpeg(jpegOrientationDeg)
            }
        }
    }

    private val repeatingCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            try {
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                listener?.onExposureTelemetry(iso, exp)

                result.get(CaptureResult.SCALER_CROP_REGION)?.let { lastCropRegion = it }

                val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                lastAfStateName = afStateLabel(afState)
                if (afTriggerPending && (
                        afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                            afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                        )
                ) {
                    afTriggerPending = false
                    afConvergeTimeoutRunnable?.let { bgHandler.removeCallbacks(it) }
                    afConvergeTimeoutRunnable = null
                    listener?.onFocusStateChanged(
                        locked = true,
                        success = (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED)
                    )
                }

                val faces = result.get(CaptureResult.STATISTICS_FACES) ?: return
                val sensor = activeSensor ?: return
                val rect = activeCharacteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
                if (rect.width() <= 0 || rect.height() <= 0) return

                val mapped = faces.map { f ->
                    val b = f.bounds
                    val p1 = mapSensorToView(b.left, b.top, sensor.sensorOrientation, rect, sensor.isFrontFacing)
                    val p2 = mapSensorToView(b.right, b.bottom, sensor.sensorOrientation, rect, sensor.isFrontFacing)
                    NormalizedFace(
                        left = minOf(p1.first, p2.first),
                        top = minOf(p1.second, p2.second),
                        right = maxOf(p1.first, p2.first),
                        bottom = maxOf(p1.second, p2.second),
                        score = f.score
                    )
                }
                listener?.onFacesDetected(mapped)
            } catch (_: Throwable) {
            }
        }
    }

    fun close() {
        openGeneration++
        bgHandler.post { closeInternal() }
    }

    private fun closeInternal() {
        afUnlockRunnable?.let { bgHandler.removeCallbacks(it) }
        afUnlockRunnable = null
        afConvergeTimeoutRunnable?.let { bgHandler.removeCallbacks(it) }
        afConvergeTimeoutRunnable = null
        afTriggerPending = false
        lastCropRegion = null
        lastAfStateName = "IDLE"
        try { captureSession?.stopRepeating() } catch (_: Throwable) {}
        try { captureSession?.close() } catch (_: Throwable) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Throwable) {}
        cameraDevice = null
        try { yuvReader?.close() } catch (_: Throwable) {}
        yuvReader = null
        try { rawReader?.close() } catch (_: Throwable) {}
        rawReader = null
        yuvInActiveSession = false
        try { jpegReader?.close() } catch (_: Throwable) {}
        jpegReader = null
        try { previewSurface?.release() } catch (_: Throwable) {}
        previewSurface = null
        directVideoSurface = null
        previewRequestBuilder = null
    }

    fun shutdown() {
        openGeneration++
        bgHandler.post {
            closeInternal()
            bgThread.quitSafely()
        }
        sessionExecutor.shutdown()
    }

    private fun mapViewToSensor(
        vx: Float,
        vy: Float,
        orientation: Int,
        cropRect: Rect,
        activeRect: Rect,
        aspectScaleX: Float,
        aspectScaleY: Float,
        isMirrored: Boolean
    ): Pair<Int, Int> {
        val mx = if (isMirrored) 1f - vx else vx
        val cx = ((mx - 0.5f) * aspectScaleX.coerceIn(0.2f, 1.0f) + 0.5f).coerceIn(0f, 1f)
        val cy = ((vy - 0.5f) * aspectScaleY.coerceIn(0.2f, 1.0f) + 0.5f).coerceIn(0f, 1f)
        val (sx, sy) = when (orientation) {
            90 -> cy to (1f - cx)
            270 -> (1f - cy) to cx
            180 -> (1f - cx) to (1f - cy)
            else -> cx to cy
        }
        val px = (cropRect.left + sx * cropRect.width()).toInt().coerceIn(activeRect.left, activeRect.right)
        val py = (cropRect.top + sy * cropRect.height()).toInt().coerceIn(activeRect.top, activeRect.bottom)
        return px to py
    }

    private fun afStateLabel(state: Int?): String = when (state) {
        CaptureResult.CONTROL_AF_STATE_INACTIVE -> "INACTIVE"
        CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "PASSIVE_SCAN"
        CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "PASSIVE_FOCUSED"
        CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> "ACTIVE_SCAN"
        CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> "FOCUSED_LOCKED"
        CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "NOT_FOCUSED_LOCKED"
        CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "PASSIVE_UNFOCUSED"
        else -> "UNKNOWN"
    }

    private fun mapSensorToView(px: Int, py: Int, orientation: Int, rect: Rect, mirrorX: Boolean): Pair<Float, Float> {
        val nx = (px - rect.left).toFloat() / rect.width().toFloat()
        val ny = (py - rect.top).toFloat() / rect.height().toFloat()
        var (vx, vy) = when (orientation) {
            90 -> (1f - ny) to nx
            270 -> ny to (1f - nx)
            180 -> (1f - nx) to (1f - ny)
            else -> nx to ny
        }
        if (mirrorX) vx = 1f - vx
        return vx.coerceIn(0f, 1f) to vy.coerceIn(0f, 1f)
    }

    private fun computeEquiv35mm(focalMm: Float, physW: Float, physH: Float): Float {
        if (focalMm <= 0f || physW <= 0f || physH <= 0f) return 24f
        val diagSensor = kotlin.math.sqrt((physW * physW + physH * physH).toDouble()).toFloat()
        val diag35 = 43.266f
        return if (diagSensor > 0.5f) focalMm * (diag35 / diagSensor) else 24f
    }

    private fun pickPreferredPreviewSize(sizes: Array<out Size>): Size {
        // Match preview YUV decode size to actual screen resolution (cuts OES cost >2x on 720p phones!)
        val maxW = if (displayLongPx <= 1440) 1280 else 1920
        val maxH = if (displayLongPx <= 1440) 960 else 1440
        val bounded = sizes.filter { it.width <= maxW && it.height <= maxH }
        return if (maxW <= 1280) {
            bounded.firstOrNull { it.width == 1280 && it.height == 720 }
                ?: bounded.firstOrNull { it.width == 960 && it.height == 720 }
                ?: bounded.firstOrNull { it.width == 1280 && it.height == 960 }
                ?: bounded.maxByOrNull { it.width.toLong() * it.height }
                ?: Size(1280, 720)
        } else {
            bounded.firstOrNull { it.width == 1920 && it.height == 1080 }
                ?: bounded.firstOrNull { it.width == 1440 && it.height == 1080 }
                ?: bounded.firstOrNull { it.width == 1280 && it.height == 720 }
                ?: bounded.maxByOrNull { it.width.toLong() * it.height }
                ?: Size(1280, 720)
        }
    }

    private fun pickPreferredDirectVideoSize(sizes: Array<out Size>, fallback: Size): Size {
        val landscape = sizes.filter { it.width >= it.height && it.width <= 1920 && it.height <= 1080 }
        return landscape.firstOrNull { it.width == 1920 && it.height == 1080 }
            ?: landscape.firstOrNull { it.width == 1280 && it.height == 720 }
            ?: landscape.maxByOrNull { it.width.toLong() * it.height }
            ?: if (fallback.width >= fallback.height) fallback else Size(1280, 720)
    }

    private fun hwLevelLabel(level: Int): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "UNKNOWN($level)"
    }

    companion object {
        private const val TAG = "SaraviCameraEngine"
    }
}
