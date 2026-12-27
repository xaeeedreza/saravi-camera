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
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import com.saravi.camera.core.*
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Saravi's ROOT Camera2 engine (zero opaque CameraX runtime wrappers).
 * Treats Rear (50MP / UltraWide if exposed) and Front Selfie cameras with 100% feature parity:
 * - Probes standard + hidden Samsung auxiliary camera IDs.
 * - Exposes BOTH binned YUV multi-frame burst streams AND high-resolution 50MP JPEG stream.
 * - Streams live Face[] metadata for Apple Cinematic yellow/gray focus boxes on Rear AND Selfie.
 */
class SaraviCameraEngine(context: Context) {

    interface Listener {
        fun onCameraOpened(sensor: CameraSensorProfile)
        fun onFacesDetected(faces: List<NormalizedFace>)
        fun onRawJpegCaptured(bytes: ByteArray, sensor: CameraSensorProfile)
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
    private val bgThread = HandlerThread("SaraviCamera2").also { it.start() }
    private val bgHandler = Handler(bgThread.looper)
    private val executor = Executors.newSingleThreadExecutor()

    val yuvRingBuffer = SaraviYuvRingBuffer(SaraviQuirks.activeProfile.maxYuvBufferImages)
    val discoveredSensors: List<CameraSensorProfile> = probeAllSensors()
    val lensCoordinator = LensCoordinator(discoveredSensors)

    var listener: Listener? = null
    @Volatile
    var bridgeStreamingEnabled: Boolean = false

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var yuvReader: ImageReader? = null
    private var jpegReader: ImageReader? = null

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
                val highResJpegSizes = configMap.getHighResolutionOutputSizes(ImageFormat.JPEG).orEmpty()
                val yuvSizes = configMap.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
                val previewSizes = configMap.getOutputSizes(SurfaceTexture::class.java).orEmpty()

                val maxJpeg = jpegSizes.maxByOrNull { it.width.toLong() * it.height } ?: Size(1920, 1080)
                val hiRes = highResJpegSizes.maxByOrNull { it.width.toLong() * it.height }
                    ?.takeIf { it.width.toLong() * it.height > maxJpeg.width.toLong() * maxJpeg.height }

                // Choose clean high-speed YUV size (<= 12.5MP / 4096px wide) to avoid stalling Helio G99 / Exynos ISP
                val bestYuv = yuvSizes
                    .filter { it.width in 1280..4160 && it.height in 720..3120 }
                    .maxByOrNull { it.width.toLong() * it.height }
                    ?: yuvSizes.maxByOrNull { it.width.toLong() * it.height }
                    ?: Size(1920, 1080)

                val bestPreview = pickPreferred16x9Or4x3(previewSizes, maxWidth = 1920)
                val bestVideo = pickPreferred16x9Or4x3(previewSizes, maxWidth = 1920)

                val maxDigitalZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f
                val zoomRatioRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                } else null
                val maxHwZoom = max(maxDigitalZoom, zoomRatioRange?.upper ?: 1.0f)

                val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
                val targetFps = SaraviQuirks.activeProfile.targetVideoFps
                val bestFps = fpsRanges
                    .filter { it.upper == targetFps }
                    .maxByOrNull { it.lower }
                    ?: fpsRanges.maxByOrNull { it.upper }

                val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                val faceModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
                val aeStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f

                val profile = CameraSensorProfile(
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
                    maxFpsRange = bestFps
                )
                rawList.add(profile)
            } catch (_: Throwable) {
                // Hidden/virtual ID unavailable on this firmware build; skip cleanly
            }
        }

        // Classify Rear Main vs UltraWide vs Tele by 35mm-equivalent focal length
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
        useHighResJpeg: Boolean = false
    ) {
        close()
        yuvRingBuffer.clear()
        activeSensor = sensor
        currentTuning = tuning
        activeCharacteristics = cameraManager.getCameraCharacteristics(sensor.cameraId)

        outputSurfaceTexture.setDefaultBufferSize(sensor.bestPreviewSize.width, sensor.bestPreviewSize.height)
        val previewSurf = Surface(outputSurfaceTexture)
        previewSurface = previewSurf

        val yuvSize = sensor.bestYuvBurstSize
        yuvReader = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 3).apply {
            setOnImageAvailableListener({ reader ->
                val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    yuvRingBuffer.push(img)
                } finally {
                    img.close()
                }
            }, bgHandler)
        }

        val jpegSize = if (useHighResJpeg && sensor.highResJpegSize != null) {
            sensor.highResJpegSize
        } else {
            sensor.maxJpegSize
        }
        jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2).apply {
            setOnImageAvailableListener({ reader ->
                val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    activeSensor?.let { s -> listener?.onRawJpegCaptured(bytes, s) }
                } finally {
                    img.close()
                }
            }, bgHandler)
        }

        try {
            cameraManager.openCamera(sensor.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    createSession(device, sensor, previewSurf)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    cameraDevice = null
                    listener?.onError("Camera2 error code=$error on id=${sensor.cameraId}")
                }
            }, bgHandler)
        } catch (e: Exception) {
            listener?.onError("Failed to open camera ${sensor.cameraId}: ${e.message}")
        }
    }

    private fun createSession(device: CameraDevice, sensor: CameraSensorProfile, previewSurf: Surface) {
        val surfaces = buildList {
            add(previewSurf)
            yuvReader?.surface?.let { add(it) }
            jpegReader?.surface?.let { add(it) }
        }

        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                captureSession = session
                try {
                    val template = if (currentTuning.mode == CaptureMode.VIDEO || currentTuning.mode == CaptureMode.CINEMATIC) {
                        CameraDevice.TEMPLATE_RECORD
                    } else {
                        CameraDevice.TEMPLATE_PREVIEW
                    }
                    val builder = device.createCaptureRequest(template).apply {
                        addTarget(previewSurf)
                        // Stream live YUV frames into Saravi's ring buffer during Photo/Night/Portrait or PC Bridge
                        if (bridgeStreamingEnabled ||
                            currentTuning.mode == CaptureMode.PHOTO ||
                            currentTuning.mode == CaptureMode.NIGHT ||
                            currentTuning.mode == CaptureMode.PORTRAIT
                        ) {
                            yuvReader?.surface?.let { addTarget(it) }
                        }
                    }
                    activeCharacteristics?.let { chars ->
                        SaraviRequestTuner.apply(builder, sensor, chars, currentTuning, isStillCapture = false)
                    }
                    previewRequestBuilder = builder
                    session.setRepeatingRequest(builder.build(), repeatingCallback, bgHandler)
                    listener?.onCameraOpened(sensor)
                } catch (e: Exception) {
                    listener?.onError("Preview start failed: ${e.message}")
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                listener?.onError("Session configuration failed on id=${sensor.cameraId}")
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val configs = surfaces.map { OutputConfiguration(it) }
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    configs,
                    executor,
                    callback
                )
                device.createCaptureSession(sessionConfig)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(surfaces, callback, bgHandler)
            }
        } catch (e: Exception) {
            listener?.onError("createCaptureSession failed: ${e.message}")
        }
    }

    fun updateTuning(tuning: SaraviRequestTuner.CaptureTuning) {
        currentTuning = tuning
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val sensor = activeSensor ?: return
        val chars = activeCharacteristics ?: return
        try {
            SaraviRequestTuner.apply(builder, sensor, chars, tuning, isStillCapture = false)
            session.setRepeatingRequest(builder.build(), repeatingCallback, bgHandler)
        } catch (e: Exception) {
            Log.w(TAG, "updateTuning skipped: ${e.message}")
        }
    }

    /**
     * Converts normalized viewfinder tap coordinates [0..1] into Camera2 active array MeteringRectangle,
     * correctly handling BOTH Rear and horizontally mirrored Front Selfie sensors!
     */
    fun triggerTapFocus(normX: Float, normY: Float) {
        val sensor = activeSensor ?: return
        val chars = activeCharacteristics ?: return
        val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return

        val mx = if (sensor.isFrontFacing) 1f - normX else normX
        val mapped = mapViewToSensor(mx.coerceIn(0f, 1f), normY.coerceIn(0f, 1f), sensor.sensorOrientation, activeRect)
        val halfBox = (minOf(activeRect.width(), activeRect.height()) * 0.08f).toInt().coerceAtLeast(40)
        val left = (mapped.first - halfBox).coerceIn(activeRect.left, activeRect.right - 20)
        val top = (mapped.second - halfBox).coerceIn(activeRect.top, activeRect.bottom - 20)
        val right = (mapped.first + halfBox).coerceIn(left + 20, activeRect.right)
        val bottom = (mapped.second + halfBox).coerceIn(top + 20, activeRect.bottom)
        val meteringRect = MeteringRectangle(Rect(left, top, right, bottom), MeteringRectangle.METERING_WEIGHT_MAX)

        currentTuning = currentTuning.copy(meteringRect = meteringRect)
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        try {
            SaraviRequestTuner.apply(builder, sensor, chars, currentTuning, isStillCapture = false)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            session.capture(builder.build(), null, bgHandler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(builder.build(), repeatingCallback, bgHandler)
        } catch (e: Exception) {
            Log.w(TAG, "triggerTapFocus failed: ${e.message}")
        }
    }

    /**
     * Triggers full-resolution 50MP / max-MP JPEG hardware capture (works identically on Rear & Front!).
     */
    fun captureFullResJpeg(jpegOrientationDeg: Int) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val sensor = activeSensor ?: return
        val chars = activeCharacteristics ?: return
        val readerSurf = jpegReader?.surface ?: return
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(readerSurf)
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientationDeg)
            }
            SaraviRequestTuner.apply(builder, sensor, chars, currentTuning, isStillCapture = true)
            session.capture(builder.build(), null, bgHandler)
        } catch (e: Exception) {
            listener?.onError("JPEG capture failed: ${e.message}")
        }
    }

    /**
     * Captures EV-bracketed burst frames into Saravi's YUV ring buffer for HDR / Night fusion.
     */
    fun captureEvBurst(offsets: IntArray, onComplete: (List<RawYuvFrame>) -> Unit) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val sensor = activeSensor ?: return
        val chars = activeCharacteristics ?: return
        val yuvSurf = yuvReader?.surface ?: run {
            onComplete(yuvRingBuffer.snapshotLatest(1))
            return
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
                        onComplete(yuvRingBuffer.snapshotLatest(offsets.size))
                    }, 90L)
                }
            }, bgHandler)
        } catch (e: Exception) {
            Log.w(TAG, "Burst fallback to ring snapshot: ${e.message}")
            onComplete(yuvRingBuffer.snapshotLatest(3))
        }
    }

    private val repeatingCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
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
        }
    }

    fun close() {
        try {
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            yuvReader?.close()
            yuvReader = null
            jpegReader?.close()
            jpegReader = null
            previewSurface?.release()
            previewSurface = null
        } catch (_: Exception) {
        }
    }

    fun shutdown() {
        close()
        bgThread.quitSafely()
        executor.shutdown()
    }

    private fun mapViewToSensor(vx: Float, vy: Float, orientation: Int, rect: Rect): Pair<Int, Int> {
        val (sx, sy) = when (orientation) {
            90 -> vy to (1f - vx)
            270 -> (1f - vy) to vx
            180 -> (1f - vx) to (1f - vy)
            else -> vx to vy
        }
        return (rect.left + sx * rect.width()).toInt() to (rect.top + sy * rect.height()).toInt()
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

    private fun pickPreferred16x9Or4x3(sizes: Array<Size>, maxWidth: Int): Size {
        val bounded = sizes.filter { it.width <= maxWidth && it.height <= maxWidth }
        return bounded.firstOrNull { it.width == 1920 && it.height == 1080 }
            ?: bounded.firstOrNull { it.width == 1440 && it.height == 1080 }
            ?: bounded.maxByOrNull { it.width.toLong() * it.height }
            ?: Size(1280, 720)
    }

    private fun hwLevelLabel(level: Int): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEVEL_3 -> "LEVEL_3"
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
