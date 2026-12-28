package com.saravi.camera.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaActionSound
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.saravi.camera.R
import com.saravi.camera.camera.MultiFrameEngine
import com.saravi.camera.camera.RawYuvFrame
import com.saravi.camera.camera.SaraviCameraEngine
import com.saravi.camera.camera.SaraviRequestTuner
import com.saravi.camera.core.*
import com.saravi.camera.databinding.ActivityMainBinding
import com.saravi.camera.graphics.ActionStabilizer
import com.saravi.camera.graphics.CinematicFocusEngine
import com.saravi.camera.graphics.SaraviGlEngine
import com.saravi.camera.graphics.SaraviSegmenter
import com.saravi.camera.media.SaraviBridgeServer
import com.saravi.camera.media.SaraviMediaStore
import com.saravi.camera.media.SaraviVideoRecorder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), SaraviCameraEngine.Listener, SensorEventListener {

    private enum class VolumeControlRole(val label: String) {
        ZOOM("V:Z"),
        APERTURE("V:F"),
        EV("V:EV"),
        SHUTTER("V:SH")
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraEngine: SaraviCameraEngine
    private val glEngine = SaraviGlEngine()
    private val focusEngine = CinematicFocusEngine()
    private val segmenter = SaraviSegmenter()
    private lateinit var actionStabilizer: ActionStabilizer
    private lateinit var lightSensorEngine: SaraviLightSensorEngine
    private lateinit var autoEvolution: SaraviAutoEvolutionEngine
    private lateinit var durabilityGuard: SaraviDurabilityGuard
    private lateinit var videoRecorder: SaraviVideoRecorder
    private lateinit var bridgeServer: SaraviBridgeServer
    private lateinit var sensorManager: SensorManager
    private var accelSensor: Sensor? = null

    private val processingExecutor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())
    private val actionSound = MediaActionSound()
    private val shutterBusy = AtomicBoolean(false)

    private var isFrontFacing = false
    private var currentMode = CaptureMode.PHOTO
    private var flashMode = FlashMode.OFF
    private var useHighResRaw50Mp = false
    private var captureRawDng = false
    private var hdrEnabled = false
    private var actionModeEnabled = false
    private var focusPeakingEnabled = false
    private var zebraEnabled = false
    private var histogramEnabled = false
    private var gridMode = GridOverlayMode.OFF
    private var timerMode = TimerMode.OFF
    private var fpsMode = VideoFpsMode.FPS_60
    private var speedMode = VideoSpeedMode.NORMAL_1X
    private var aeAfLocked = false
    private var isRecording = false
    private var isDirectRecording = false
    private var recordStartMs = 0L
    private var activeStreamMode = "INIT"
    private var activeGlTag = "GLES"
    private var useDirectBypass = false
    private var userForcedHwDirect = false
    private var directFpsWindowStartMs = 0L
    private var directFpsWindowFrames = 0
    private var directLiveFps = 0

    private var mirrorEnabled = false
    private var flipVerticalEnabled = false
    private var antiBanding50Hz = true
    private var currentUiZoom = 1.0f
    private var denoiseStrength = SaraviQuirks.activeProfile.defaultDenoiseStrength
    private var currentEvIndex = 0
    private var manualIso: Int? = null
    private var manualExposureNs: Long? = null
    private var manualFocusOverride = false
    private var computationalIsoGain = 0.0f
    private var computationalLongExpFrames = 1
    private var currentStylePreset = StylePreset.STANDARD
    private var styleTone = 0.0f
    private var styleColor = 0.0f
    private var styleWarmth = 0.0f
    private var volumeRole = VolumeControlRole.ZOOM

    private var tapColorR = 0.5f
    private var tapColorG = 0.5f
    private var tapColorB = 0.5f
    private var tapTolerance = 0.16f
    private var isUserDraggingFocus = false
    private var lastDragColorSampleMs = 0L
    private var lastSegSampleMs = 0L
    private var lastLiveFpsShown = 0
    private var latestAiMask: ByteArray? = null
    private var latestAiMaskW = 0
    private var latestAiMaskH = 0
    private var latestFaces: List<SaraviCameraEngine.NormalizedFace> = emptyList()
    private var viewSurfaceTexture: SurfaceTexture? = null
    private var viewWidth = 0
    private var viewHeight = 0
    private var lastTapMs = 0L
    private var lastWatchdogCheckMs = 0L
    private var lastAuxSampleMs = 0L
    private var burstRemaining = 0
    private var baseStatusTopMargin = 0
    private val startTimeMs = System.currentTimeMillis()

    private val openRunnable = Runnable { performOpenActiveCamera() }
    private val hideTapBlurRunnable = Runnable { binding.tapBlurRow.visibility = View.GONE }

    private val renderSyncRunnable = object : Runnable {
        override fun run() {
            focusEngine.tickSmoothing()
            val activeSensor = cameraEngine.activeSensor
            val split = activeSensor?.let {
                cameraEngine.lensCoordinator.splitZoom(it, currentUiZoom)
            }
            val (ax, ay) = computeAspectCrop(activeSensor, viewWidth, viewHeight)
            val wantsBokeh = currentMode == CaptureMode.CINEMATIC ||
                currentMode == CaptureMode.PORTRAIT ||
                focusEngine.focusPlaneMode != FocusPlaneMode.AUTO_SUBJECT ||
                binding.apertureBar.visibility == View.VISIBLE
            val rawBokeh = if (wantsBokeh && focusEngine.apertureF < 15.5f) focusEngine.bokehStrength else 0f
            val effectiveBokeh = if (durabilityGuard.isThermalThrottled) rawBokeh * 0.5f else rawBokeh
            val portraitLight = if (currentMode == CaptureMode.PORTRAIT) 0.85f else 0f
            val effectiveMirror = isFrontFacing xor mirrorEnabled
            val opticalTime = ((System.currentTimeMillis() - startTimeMs) % 60_000L) / 1000f

            val evo = autoEvolution.activeGenome
            val effLowLightGain = (maxOf(
                lightSensorEngine.lowLightGain,
                if (currentMode == CaptureMode.PRO) computationalIsoGain else 0f
            ) + evo.lowLightBias).coerceIn(0f, 1f)
            val effDenoise = (denoiseStrength + evo.denoiseBias).coerceIn(0f, 1f)
            glEngine.timeLapseFactor = speedMode.factor
            glEngine.renderState = SaraviGlEngine.RenderState(
                aspectScaleX = ax,
                aspectScaleY = ay,
                shaderZoom = split?.shaderZoom ?: 1.0f,
                denoiseStrength = effDenoise,
                lowLightGain = effLowLightGain,
                opticalTime = opticalTime,
                stabOffsetX = if (actionModeEnabled) actionStabilizer.offsetX else 0f,
                stabOffsetY = if (actionModeEnabled) actionStabilizer.offsetY else 0f,
                actionCrop = if (actionModeEnabled) 1f + SaraviQuirks.activeProfile.cropStabilizationMargin else 1f,
                mirrorX = effectiveMirror,
                flipY = flipVerticalEnabled,
                styleTone = (styleTone + evo.toneContrastBias).coerceIn(-1f, 1f),
                styleColor = styleColor,
                styleWarmth = styleWarmth,
                isLogFlat = currentStylePreset.isLogFlat,
                isMono = currentStylePreset.isMonochrome,
                bokehStrength = effectiveBokeh,
                focusPlaneMode = focusEngine.focusPlaneMode.ordinal.toFloat(),
                focusDistance = focusEngine.currentFocusDistance,
                focusX = focusEngine.currentX,
                focusY = focusEngine.currentY,
                focusRadiusX = focusEngine.radiusX,
                focusRadiusY = focusEngine.radiusY,
                tapColorR = tapColorR,
                tapColorG = tapColorG,
                tapColorB = tapColorB,
                tapTolerance = tapTolerance,
                claheBoost = evo.claheBoost,
                sharpBoost = evo.sharpBoost,
                portraitLight = portraitLight,
                focusPeaking = focusPeakingEnabled,
                zebraEnabled = zebraEnabled
            )

            val now = System.currentTimeMillis()
            // CRITICAL FPS FIX: NEVER stall the GPU with TextureView.getBitmap() during recording/drag,
            // and throttle idle auto-evolution to >=2000ms (was 200ms synchronous glReadPixels!).
            val histDue = histogramEnabled && (now - lastAuxSampleMs > 650L)
            val evoDue = !isRecording && !isUserDraggingFocus && (now - lastAuxSampleMs > 2000L)
            val segDue = !isRecording && !isUserDraggingFocus &&
                effectiveBokeh > 0.04f &&
                !focusEngine.lockedManualTap &&
                (currentMode == CaptureMode.PORTRAIT || currentMode == CaptureMode.CINEMATIC) &&
                segmenter.isAvailable &&
                (now - lastSegSampleMs > 900L)

            if ((histDue || evoDue || segDue) && binding.viewfinderTexture.isAvailable) {
                if (histDue || evoDue) lastAuxSampleMs = now
                if (segDue) lastSegSampleMs = now
                val sampleBmp = try { binding.viewfinderTexture.getBitmap(96, 72) } catch (_: Throwable) { null }
                if (sampleBmp != null) {
                    val t0 = System.nanoTime()
                    if (histDue) {
                        val bins = computeHistogram64(sampleBmp)
                        binding.histogramView.updateBins(bins)
                    }
                    if (segDue) {
                        segmenter.processBitmapAsync(sampleBmp) { mask, mw, mh ->
                            var fg = 0
                            val total = mw * mh
                            for (i in 0 until minOf(mask.size, total)) {
                                if ((mask[i].toInt() and 0xFF) > 128) fg++
                            }
                            val cov = if (total > 0) fg.toFloat() / total.toFloat() else 0f
                            if (cov in 0.06f..0.78f && !focusEngine.lockedManualTap) {
                                latestAiMask = mask
                                latestAiMaskW = mw
                                latestAiMaskH = mh
                                glEngine.updateAiMask(mask, mw, mh)
                            } else {
                                glEngine.clearAiMask()
                            }
                            if (evoDue) autoEvolution.observeFrameAndEvolve(sampleBmp, effLowLightGain, (System.nanoTime() - t0) / 1_000_000.0)
                            try { sampleBmp.recycle() } catch (_: Throwable) {}
                        }
                    } else {
                        if (effectiveBokeh <= 0.04f) glEngine.clearAiMask()
                        if (evoDue) autoEvolution.observeFrameAndEvolve(sampleBmp, effLowLightGain, (System.nanoTime() - t0) / 1_000_000.0)
                        try { sampleBmp.recycle() } catch (_: Throwable) {}
                    }
                }
            } else if (effectiveBokeh <= 0.04f) {
                glEngine.clearAiMask()
            }

            val shownLiveFps = if (useDirectBypass) directLiveFps else glEngine.liveFps
            if (!isRecording && shownLiveFps != lastLiveFpsShown && shownLiveFps > 0) {
                lastLiveFpsShown = shownLiveFps
                updateStatusBadge()
            }

            if (now - lastWatchdogCheckMs > 1800L) {
                lastWatchdogCheckMs = now
                if (hasCameraPermission() && activeSensor != null && !useDirectBypass && durabilityGuard.isPreviewStalled(4200L)) {
                    durabilityGuard.recoveryCount++
                    durabilityGuard.markFrameAlive()
                    requestOpenCamera(delayMs = 120L)
                }
            }

            if (isRecording) {
                val sec = ((now - recordStartMs) / 1000L).coerceAtLeast(0L)
                val mm = sec / 60L
                val ss = sec % 60L
                val vu = (videoRecorder.lastAudioLevel * 100).roundToInt()
                val recTag = if (isDirectRecording) "HW" else "${activeGlTag}:${glEngine.activeShaderTier}"
                val resTag = videoRecorder.activeProfile?.let { "${it.width}x${it.height}" } ?: "REC"
                val shownFps = if (shownLiveFps > 0) shownLiveFps else fpsMode.fps
                binding.tvStatusBadge.text = String.format("REC %02d:%02d • %s %dfps • %s • MIC %d%%", mm, ss, resTag, shownFps, recTag, vu)
            }
            uiHandler.postDelayed(this, 66L)
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted[Manifest.permission.CAMERA] == true) {
            requestOpenCamera(delayMs = 120L)
            refreshGalleryThumbnail()
        } else {
            binding.tvStatusBadge.text = "CAMERA PERMISSION REQUIRED"
            Toast.makeText(this, getString(R.string.permission_needed), Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        durabilityGuard = SaraviDurabilityGuard(this).also {
            it.installCrashVault()
            it.refreshVitals()
        }
        lightSensorEngine = SaraviLightSensorEngine(this)
        autoEvolution = SaraviAutoEvolutionEngine(this)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        mirrorEnabled = durabilityGuard.mirrorEnabled
        flipVerticalEnabled = durabilityGuard.flipVerticalEnabled
        fpsMode = if (durabilityGuard.prefer60Fps) VideoFpsMode.FPS_60 else VideoFpsMode.FPS_30
        antiBanding50Hz = durabilityGuard.antiBanding50Hz
        focusEngine.focusPlaneMode = FocusPlaneMode.entries.firstOrNull { it.name == durabilityGuard.focusModeName }
            ?: FocusPlaneMode.AUTO_SUBJECT
        currentStylePreset = StylePreset.entries.firstOrNull { it.id == durabilityGuard.stylePresetId }
            ?: StylePreset.STANDARD
        styleTone = currentStylePreset.tone
        styleColor = currentStylePreset.color
        styleWarmth = currentStylePreset.warmth

        baseStatusTopMargin = (binding.statusRow.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
        applySystemBarInsets()

        try {
            actionSound.load(MediaActionSound.SHUTTER_CLICK)
            actionSound.load(MediaActionSound.START_VIDEO_RECORDING)
            actionSound.load(MediaActionSound.STOP_VIDEO_RECORDING)
            actionSound.load(MediaActionSound.FOCUS_COMPLETE)
        } catch (_: Throwable) {
        }

        glEngine.onFrameRendered = { durabilityGuard.markFrameAlive() }
        cameraEngine = SaraviCameraEngine(this).also { it.listener = this }
        actionStabilizer = ActionStabilizer(this)
        videoRecorder = SaraviVideoRecorder(this)
        bridgeServer = SaraviBridgeServer(cameraEngine.yuvRingBuffer, port = 8765)

        setupUiControls()
        setupViewfinderTexture()
        rebuildModeCarousel()
        rebuildStylePresets()
        rebuildZoomPills()
        updateOpticalToggleVisuals()
        updateShutterVisual()
        updateFlipLabels()
        refreshGalleryThumbnail()

        if (durabilityGuard.isStorageLow) {
            Toast.makeText(this, getString(R.string.low_storage_warning), Toast.LENGTH_LONG).show()
        }
        ensurePermissions()
    }

    private fun applySystemBarInsets() {
        val baseTopPad = binding.topBar.paddingTop
        val baseBottomPad = binding.bottomDeck.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.topBar.setPadding(binding.topBar.paddingLeft, baseTopPad + bars.top, binding.topBar.paddingRight, binding.topBar.paddingBottom)
            (binding.statusRow.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.topMargin = baseStatusTopMargin + bars.top + 8
                binding.statusRow.layoutParams = lp
            }
            binding.bottomDeck.setPadding(binding.bottomDeck.paddingLeft, binding.bottomDeck.paddingTop, binding.bottomDeck.paddingRight, baseBottomPad + bars.bottom + 8)
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    override fun onResume() {
        super.onResume()
        actionStabilizer.start()
        lightSensorEngine.start()
        accelSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        durabilityGuard.markFrameAlive()
        durabilityGuard.refreshVitals()
        refreshGalleryThumbnail()
        uiHandler.post(renderSyncRunnable)
        if (hasCameraPermission() && viewSurfaceTexture != null) {
            requestOpenCamera(delayMs = 80L)
        }
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(renderSyncRunnable)
        uiHandler.removeCallbacks(openRunnable)
        if (isRecording) toggleRecording()
        actionStabilizer.stop()
        lightSensorEngine.stop()
        sensorManager.unregisterListener(this)
        cameraEngine.close()
    }

    override fun onDestroy() {
        super.onDestroy()
        bridgeServer.stop()
        cameraEngine.shutdown()
        glEngine.release()
        segmenter.close()
        processingExecutor.shutdown()
        try { actionSound.release() } catch (_: Throwable) {}
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_ACCELEROMETER && event.values.size >= 2) {
            val gx = event.values[0]
            val gy = event.values[1]
            val angleDeg = Math.toDegrees(atan2(gx.toDouble(), gy.toDouble())).toFloat()
            binding.focusOverlay.tiltDegrees = angleDeg
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun setupViewfinderTexture() {
        binding.viewfinderTexture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                viewSurfaceTexture = surface
                viewWidth = width.coerceAtLeast(1)
                viewHeight = height.coerceAtLeast(1)
                attachGlAndOpen(surface, viewWidth, viewHeight)
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                viewWidth = width.coerceAtLeast(1)
                viewHeight = height.coerceAtLeast(1)
                glEngine.updatePreviewSize(viewWidth, viewHeight)
                if (useDirectBypass) applyDirectTextureTransform(cameraEngine.activeSensor, viewWidth, viewHeight)
            }
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                uiHandler.removeCallbacks(openRunnable)
                cameraEngine.close()
                glEngine.detachPreviewSurface()
                viewSurfaceTexture = null
                return true
            }
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                if (useDirectBypass) {
                    durabilityGuard.markFrameAlive()
                    val now = System.currentTimeMillis()
                    if (directFpsWindowStartMs == 0L) directFpsWindowStartMs = now
                    directFpsWindowFrames++
                    val dt = now - directFpsWindowStartMs
                    if (dt >= 1000L) {
                        directLiveFps = ((directFpsWindowFrames * 1000f) / dt.toFloat()).toInt().coerceAtLeast(1)
                        directFpsWindowFrames = 0
                        directFpsWindowStartMs = now
                    }
                }
            }
        }
    }

    private fun attachGlAndOpen(surface: SurfaceTexture, w: Int, h: Int) {
        if (userForcedHwDirect) {
            useDirectBypass = true
            activeGlTag = "HW"
            if (hasCameraPermission()) requestOpenCamera(delayMs = 40L)
            return
        }
        glEngine.attachPreviewSurface(
            viewSurfaceTexture = surface,
            width = w,
            height = h,
            onReady = { _, glVer ->
                useDirectBypass = false
                activeGlTag = if (glEngine.isFullShaderActive) "GLES$glVer" else "GLES${glVer}-RAW"
                runOnUiThread { if (hasCameraPermission()) requestOpenCamera(delayMs = 40L) }
            },
            onFallbackDirectSurface = { reason ->
                useDirectBypass = true
                activeGlTag = "DIRECT"
                runOnUiThread {
                    Toast.makeText(this, "Direct preview fallback: $reason", Toast.LENGTH_SHORT).show()
                    if (hasCameraPermission()) requestOpenCamera(delayMs = 40L)
                }
            }
        )
    }

    private fun requestOpenCamera(delayMs: Long = 60L) {
        uiHandler.removeCallbacks(openRunnable)
        uiHandler.postDelayed(openRunnable, delayMs)
    }

    private fun performOpenActiveCamera() {
        if (!hasCameraPermission()) return
        val targetTex = if (useDirectBypass) viewSurfaceTexture else glEngine.cameraSurfaceTexture
        if (targetTex == null) return
        val sensor = cameraEngine.lensCoordinator.resolveSensorForZoom(isFrontFacing, currentUiZoom) ?: run {
            binding.tvStatusBadge.text = "NO CAMERA SENSOR FOUND"
            return
        }
        glEngine.pace60FpsEncoder = (fpsMode == VideoFpsMode.FPS_60) && (sensor.fps60Range == null)
        if (useDirectBypass) applyDirectTextureTransform(sensor, viewWidth, viewHeight)
        val split = cameraEngine.lensCoordinator.splitZoom(sensor, currentUiZoom)
        val tuning = buildCurrentTuning(split.hardwareZoom)
        cameraEngine.openSensor(
            sensor = sensor,
            outputSurfaceTexture = targetTex,
            tuning = tuning,
            useHighResJpeg = useHighResRaw50Mp,
            includeRawDng = captureRawDng && sensor.supportsRaw
        )
    }

    private fun setupUiControls() {
        binding.btnFlash.setOnClickListener {
            flashMode = when (flashMode) {
                FlashMode.OFF -> FlashMode.AUTO
                FlashMode.AUTO -> FlashMode.ON
                FlashMode.ON -> if (!isFrontFacing) FlashMode.TORCH else FlashMode.OFF
                FlashMode.TORCH -> FlashMode.OFF
            }
            binding.btnFlash.text = if (flashMode == FlashMode.OFF) "FLASH" else "F:${flashMode.name}"
            pushTuning()
        }

        binding.btnHiRes.setOnClickListener {
            useHighResRaw50Mp = !useHighResRaw50Mp
            val label = cameraEngine.activeSensor?.let {
                if (useHighResRaw50Mp && it.highResJpegSize != null) "${it.maxMegapixels.roundToInt()}MP"
                else "2K NR"
            } ?: if (useHighResRaw50Mp) "HI-RES" else "2K NR"
            binding.btnHiRes.text = label
            requestOpenCamera(delayMs = 40L)
        }

        binding.btnDenoise.setOnClickListener {
            denoiseStrength = when {
                denoiseStrength < 0.1f -> 0.45f
                denoiseStrength < 0.6f -> 0.72f
                denoiseStrength < 0.9f -> 1.0f
                else -> 0.0f
            }
            val pct = (denoiseStrength * 100f).roundToInt()
            binding.btnDenoise.text = if (pct == 0) "NR:OFF" else "NR:$pct%"
            binding.btnDenoise.setTextColor(ContextCompat.getColor(this, if (pct == 0) R.color.text_secondary else R.color.saravi_teal))
        }

        binding.btnAction.setOnClickListener {
            actionModeEnabled = !actionModeEnabled
            actionStabilizer.enabled = actionModeEnabled
            binding.btnAction.setTextColor(ContextCompat.getColor(this, if (actionModeEnabled) R.color.saravi_amber else R.color.text_secondary))
            pushTuning()
        }

        binding.btnMirror.setOnClickListener {
            mirrorEnabled = !mirrorEnabled
            durabilityGuard.mirrorEnabled = mirrorEnabled
            updateOpticalToggleVisuals()
            if (useDirectBypass) applyDirectTextureTransform(cameraEngine.activeSensor, viewWidth, viewHeight)
        }

        binding.btnFlipV.setOnClickListener {
            flipVerticalEnabled = !flipVerticalEnabled
            durabilityGuard.flipVerticalEnabled = flipVerticalEnabled
            updateOpticalToggleVisuals()
            if (useDirectBypass) applyDirectTextureTransform(cameraEngine.activeSensor, viewWidth, viewHeight)
        }

        binding.btnFocusMode.setOnClickListener {
            val modes = FocusPlaneMode.entries
            setFocusPlaneMode(modes[(focusEngine.focusPlaneMode.ordinal + 1) % modes.size])
        }

        binding.btnFpsToggle.setOnClickListener {
            if (isRecording) return@setOnClickListener
            val list = VideoFpsMode.entries
            fpsMode = list[(fpsMode.ordinal + 1) % list.size]
            durabilityGuard.prefer60Fps = (fpsMode == VideoFpsMode.FPS_60)
            cameraEngine.activeSensor?.let { s ->
                glEngine.pace60FpsEncoder = (fpsMode == VideoFpsMode.FPS_60) && (s.fps60Range == null)
            }
            updateOpticalToggleVisuals()
            pushTuning()
        }

        binding.btnHwDirect.setOnClickListener {
            if (isRecording) return@setOnClickListener
            userForcedHwDirect = !userForcedHwDirect
            directFpsWindowStartMs = 0L
            directFpsWindowFrames = 0
            directLiveFps = 0
            lastLiveFpsShown = 0
            if (userForcedHwDirect) {
                useDirectBypass = true
                activeGlTag = "HW"
                binding.btnHwDirect.text = "HW:30"
                binding.btnHwDirect.setTextColor(ContextCompat.getColor(this, R.color.saravi_amber))
                requestOpenCamera(delayMs = 40L)
                Toast.makeText(this, "Direct Hardware Camera2 (Stock 30fps Parity)", Toast.LENGTH_SHORT).show()
            } else {
                useDirectBypass = false
                binding.btnHwDirect.text = "GL:1T"
                binding.btnHwDirect.setTextColor(ContextCompat.getColor(this, R.color.saravi_teal))
                val st = viewSurfaceTexture
                if (st != null) attachGlAndOpen(st, viewWidth, viewHeight)
                else requestOpenCamera(delayMs = 40L)
                Toast.makeText(this, "Saravi Fast 1-Tap GL Pipeline", Toast.LENGTH_SHORT).show()
            }
            updateStatusBadge()
        }

        binding.btnHdr.setOnClickListener {
            hdrEnabled = !hdrEnabled
            updateOpticalToggleVisuals()
        }

        binding.btnTimer.setOnClickListener {
            val list = TimerMode.entries
            timerMode = list[(timerMode.ordinal + 1) % list.size]
            updateOpticalToggleVisuals()
        }

        binding.btnGrid.setOnClickListener {
            val list = GridOverlayMode.entries
            gridMode = list[(gridMode.ordinal + 1) % list.size]
            binding.focusOverlay.gridMode = gridMode
            updateOpticalToggleVisuals()
        }

        binding.btnZebra.setOnClickListener {
            zebraEnabled = !zebraEnabled
            updateOpticalToggleVisuals()
        }

        binding.btnHist.setOnClickListener {
            histogramEnabled = !histogramEnabled
            binding.histogramView.visibility = if (histogramEnabled) View.VISIBLE else View.GONE
            updateOpticalToggleVisuals()
        }

        binding.btnSpeed.setOnClickListener {
            if (isRecording) return@setOnClickListener
            val list = VideoSpeedMode.entries
            speedMode = list[(speedMode.ordinal + 1) % list.size]
            updateOpticalToggleVisuals()
        }

        binding.btnDng.setOnClickListener {
            val sensor = cameraEngine.activeSensor
            captureRawDng = !captureRawDng
            updateOpticalToggleVisuals()
            val modeLabel = if (sensor?.supportsRaw == true) "Sensor Bayer" else "LinearRaw 16-bit DNG 1.4"
            Toast.makeText(
                this,
                if (captureRawDng) "RAW DNG ON ($modeLabel)" else "RAW DNG OFF",
                Toast.LENGTH_SHORT
            ).show()
            if (sensor?.supportsRaw == true) {
                requestOpenCamera(delayMs = 40L)
            }
        }

        // Immediate Tap-to-Blur popup actions (selective spot / foreground / tilt-shift plane!)
        binding.btnTapSharp.setOnClickListener {
            manualFocusOverride = false
            focusEngine.apertureF = 16.0f
            binding.seekAperture.progress = 100
            binding.tvAperture.text = "f/16.0"
            glEngine.clearAiMask()
            setFocusPlaneMode(FocusPlaneMode.AUTO_SUBJECT)
        }
        binding.btnTapBlurBg.setOnClickListener {
            manualFocusOverride = false
            glEngine.clearAiMask()
            setFocusPlaneMode(FocusPlaneMode.NEAR_BG_BLUR)
            focusEngine.apertureF = 1.4f
            binding.seekAperture.progress = apertureToProgress(1.4f)
            binding.tvAperture.text = "f/1.4"
        }
        binding.btnTapBlurFg.setOnClickListener {
            manualFocusOverride = false
            glEngine.clearAiMask()
            setFocusPlaneMode(FocusPlaneMode.FAR_FG_BLUR)
            focusEngine.apertureF = 1.4f
            binding.seekAperture.progress = apertureToProgress(1.4f)
            binding.tvAperture.text = "f/1.4"
        }
        binding.btnTapTilt.setOnClickListener {
            manualFocusOverride = false
            glEngine.clearAiMask()
            setFocusPlaneMode(FocusPlaneMode.TILT_PLANE)
            focusEngine.apertureF = 1.6f
            binding.seekAperture.progress = apertureToProgress(1.6f)
            binding.tvAperture.text = "f/1.6"
        }
        binding.btnTapLock.setOnClickListener {
            aeAfLocked = !aeAfLocked
            triggerOpticalAfAt(focusEngine.currentX, focusEngine.currentY)
            binding.btnTapLock.setTextColor(ContextCompat.getColor(this, if (aeAfLocked) R.color.saravi_amber else R.color.text_secondary))
            if (aeAfLocked) Toast.makeText(this, getString(R.string.focus_locked), Toast.LENGTH_SHORT).show()
        }

        binding.btnStyles.setOnClickListener {
            binding.stylePanel.visibility = if (binding.stylePanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        binding.btnResetStyle.setOnClickListener { applyStylePreset(StylePreset.STANDARD) }
        binding.stylePad.onChanged = { tone, color -> styleTone = tone; styleColor = color }

        binding.btnProbe.setOnClickListener { showHardwareInspectorDialog() }
        binding.btnProbe.setOnLongClickListener {
            antiBanding50Hz = !antiBanding50Hz
            durabilityGuard.antiBanding50Hz = antiBanding50Hz
            pushTuning()
            Toast.makeText(this, "Anti-Banding: ${if (antiBanding50Hz) "50Hz" else "60Hz"}", Toast.LENGTH_SHORT).show()
            true
        }

        binding.btnBridge.setOnClickListener {
            if (bridgeServer.isRunning) {
                bridgeServer.stop()
                cameraEngine.bridgeStreamingEnabled = false
                binding.btnBridge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                requestOpenCamera(delayMs = 40L)
                Toast.makeText(this, "PC Bridge OFF", Toast.LENGTH_SHORT).show()
            } else {
                cameraEngine.bridgeStreamingEnabled = true
                bridgeServer.start()
                binding.btnBridge.setTextColor(ContextCompat.getColor(this, R.color.saravi_teal))
                requestOpenCamera(delayMs = 40L)
                Toast.makeText(this, "PC Bridge ON: :8765/stream", Toast.LENGTH_LONG).show()
            }
        }

        val flipAction: (View) -> Unit = { v -> flipCameraWithFeedback(v) }
        binding.btnFlipCamera.setOnClickListener(flipAction)
        binding.btnTopFlip.setOnClickListener(flipAction)

        binding.btnGallery.setOnClickListener { startActivity(Intent(this, GalleryActivity::class.java)) }

        binding.btnVolMode.setOnClickListener {
            val values = VolumeControlRole.entries
            volumeRole = values[(volumeRole.ordinal + 1) % values.size]
            binding.btnVolMode.text = volumeRole.label
        }

        binding.btnShutter.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            when (currentMode) {
                CaptureMode.VIDEO, CaptureMode.CINEMATIC -> toggleRecording()
                else -> triggerPhotoWithOptionalTimer(burstCount = 1)
            }
        }
        binding.btnShutter.setOnLongClickListener {
            if (currentMode == CaptureMode.VIDEO || currentMode == CaptureMode.CINEMATIC) return@setOnLongClickListener false
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            triggerPhotoWithOptionalTimer(burstCount = 5)
            true
        }

        binding.focusOverlay.onTapNormalized = { nx, ny ->
            val now = System.currentTimeMillis()
            if (now - lastTapMs < 280L) {
                lastTapMs = 0L
                flipCameraWithFeedback(binding.btnFlipCamera)
            } else {
                lastTapMs = now
                manualFocusOverride = false
                glEngine.clearAiMask()
                focusEngine.onTapFocus(nx, ny, latestFaces)
                sampleTapColor(nx, ny)
                binding.focusOverlay.focusZoneRadiusNorm = focusEngine.radiusX
                binding.focusOverlay.focusZoneMode = focusEngine.focusPlaneMode.ordinal
                triggerOpticalAfAt(nx, ny)

                // Immediately pop inline Tap-to-Blur controls!
                binding.tapBlurRow.visibility = View.VISIBLE
                uiHandler.removeCallbacks(hideTapBlurRunnable)
                uiHandler.postDelayed(hideTapBlurRunnable, 5500L)
            }
        }

        binding.focusOverlay.onDragNormalized = { nx, ny ->
            isUserDraggingFocus = true
            manualFocusOverride = false
            glEngine.clearAiMask()
            focusEngine.dragFocusSpot(nx, ny)
            val tNow = System.currentTimeMillis()
            if (tNow - lastDragColorSampleMs >= 280L) {
                lastDragColorSampleMs = tNow
                sampleTapColor(nx, ny)
            }
            binding.focusOverlay.focusZoneRadiusNorm = focusEngine.radiusX
        }

        binding.focusOverlay.onDragEndNormalized = { nx, ny ->
            isUserDraggingFocus = false
            sampleTapColor(nx, ny)
            triggerOpticalAfAt(nx, ny)
        }

        binding.focusOverlay.onPinchScaleRadius = { newRad ->
            focusEngine.setZoneRadius(newRad)
            val pct = (((newRad - 0.10f) / 0.42f) * 100f).roundToInt().coerceIn(0, 100)
            binding.seekFocusDist.progress = pct
            binding.tvFocusDist.text = "ZONE ${(newRad * 100).roundToInt()}%"
        }

        binding.zoomWheel.onZoomChanged = { z -> applyZoom(z) }

        binding.seekFocusDist.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val norm = progress / 100f
                focusEngine.targetFocusDistance = norm
                // On Galaxy A07 LIMITED HAL, control exact GPU selective-focus SPOTLIGHT ZONE SIZE
                // (never slam uncalibrated hardware LENS_FOCUS_DISTANCE into full-screen blur!).
                val zoneRad = 0.10f + norm * 0.42f
                focusEngine.setZoneRadius(zoneRad)
                binding.focusOverlay.focusZoneRadiusNorm = zoneRad
                binding.tvFocusDist.text = "ZONE ${(zoneRad * 100).roundToInt()}%"
                if (fromUser && cameraEngine.activeSensor?.hardwareLevel == android.hardware.camera2.CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3) {
                    manualFocusOverride = true
                    pushTuning()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekAperture.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                focusEngine.apertureF = 1.2f + (progress / 100f) * (16.0f - 1.2f)
                binding.tvAperture.text = String.format("f/%.1f", focusEngine.apertureF)
                if (fromUser && focusEngine.apertureF < 8.0f &&
                    focusEngine.focusPlaneMode == FocusPlaneMode.AUTO_SUBJECT &&
                    currentMode != CaptureMode.PORTRAIT && currentMode != CaptureMode.CINEMATIC
                ) {
                    focusEngine.focusPlaneMode = FocusPlaneMode.NEAR_BG_BLUR
                    durabilityGuard.focusModeName = FocusPlaneMode.NEAR_BG_BLUR.name
                    binding.focusOverlay.focusZoneMode = 1
                    if (binding.focusOverlay.tapReticle == null) {
                        binding.focusOverlay.tapReticle = PointF(focusEngine.currentX, focusEngine.currentY)
                    }
                    binding.focusOverlay.focusLockedBadge = "SHARP SPOT"
                    binding.focusOverlay.focusZoneRadiusNorm = focusEngine.radiusX
                    sampleTapColor(focusEngine.currentX, focusEngine.currentY)
                    updateOpticalToggleVisuals()
                    updateModePanels()
                    pushTuning()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekEv.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val range = cameraEngine.activeSensor?.aeCompRange ?: return
                val step = cameraEngine.activeSensor?.aeCompStep ?: 0.33f
                currentEvIndex = (range.lower + (progress / 100f) * (range.upper - range.lower)).roundToInt()
                binding.tvEvReadout.text = String.format("EV %+.1f", currentEvIndex * step)
                pushTuning()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekManualIso.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val sensor = cameraEngine.activeSensor
                val r = sensor?.isoRange
                if (sensor?.supportsManualSensor == true && r != null) {
                    computationalIsoGain = 0f
                    if (progress == 0) {
                        manualIso = null
                        binding.tvManualIso.text = "ISO A"
                    } else {
                        manualIso = (r.lower + (progress / 100f) * (r.upper - r.lower)).roundToInt()
                        binding.tvManualIso.text = "I:$manualIso"
                    }
                    if (fromUser) pushTuning()
                } else {
                    manualIso = null
                    if (progress == 0) {
                        computationalIsoGain = 0f
                        binding.tvManualIso.text = "ISO A"
                    } else {
                        computationalIsoGain = (progress / 100f) * 0.72f
                        val cIso = (400 + (progress / 100f) * 6000f).roundToInt()
                        binding.tvManualIso.text = "C:$cIso"
                    }
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekManualShutter.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val sensor = cameraEngine.activeSensor
                if (sensor?.supportsManualSensor == true) {
                    computationalLongExpFrames = 1
                    if (progress == 50) {
                        manualExposureNs = null
                        binding.tvManualShutter.text = "S:AUTO"
                    } else {
                        val frac = 1.0 / (4.0 * 500.0.pow((100 - progress) / 100.0))
                        manualExposureNs = (frac * 1_000_000_000.0).toLong().coerceAtLeast(100_000L)
                        binding.tvManualShutter.text = "1/${(1.0 / frac).roundToInt()}"
                    }
                    if (fromUser) pushTuning()
                } else {
                    manualExposureNs = null
                    when {
                        progress == 50 -> {
                            computationalLongExpFrames = 1
                            binding.tvManualShutter.text = "S:AUTO"
                        }
                        progress > 50 -> {
                            computationalLongExpFrames = 2 + ((progress - 50) / 16).coerceIn(0, 3)
                            val sec = 0.5f + ((progress - 50) / 50f) * 1.5f
                            binding.tvManualShutter.text = String.format("S:%.1fs", sec)
                        }
                        else -> {
                            computationalLongExpFrames = 1
                            val fast = 60 + ((50 - progress) * 38)
                            binding.tvManualShutter.text = "1/$fast"
                            sensor?.aeCompRange?.let { rng ->
                                currentEvIndex = (-((50 - progress) / 50f) * 2f).roundToInt().coerceIn(rng.lower, rng.upper)
                                if (fromUser) pushTuning()
                            }
                        }
                    }
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.btnPeaking.setOnClickListener {
            focusPeakingEnabled = !focusPeakingEnabled
            binding.btnPeaking.setTextColor(ContextCompat.getColor(this, if (focusPeakingEnabled) R.color.saravi_amber else R.color.text_secondary))
        }
    }

    private fun setFocusPlaneMode(mode: FocusPlaneMode) {
        focusEngine.focusPlaneMode = mode
        durabilityGuard.focusModeName = mode.name
        binding.focusOverlay.focusZoneMode = mode.ordinal
        if (mode != FocusPlaneMode.AUTO_SUBJECT) {
            if (binding.focusOverlay.tapReticle == null) {
                binding.focusOverlay.tapReticle = PointF(focusEngine.currentX, focusEngine.currentY)
            }
            binding.focusOverlay.focusLockedBadge = when (mode) {
                FocusPlaneMode.NEAR_BG_BLUR -> "SHARP SPOT"
                FocusPlaneMode.FAR_FG_BLUR -> "BLUR SPOT"
                FocusPlaneMode.TILT_PLANE -> "FOCAL PLANE"
                else -> null
            }
            if (focusEngine.apertureF > 4.0f) {
                focusEngine.apertureF = 1.8f
                binding.seekAperture.progress = apertureToProgress(1.8f)
                binding.tvAperture.text = "f/1.8"
            }
            binding.focusOverlay.focusZoneRadiusNorm = focusEngine.radiusX
            sampleTapColor(focusEngine.currentX, focusEngine.currentY)
        } else {
            binding.focusOverlay.focusZoneMode = 0
        }
        updateOpticalToggleVisuals()
        updateModePanels()
        pushTuning()
    }

    private fun apertureToProgress(f: Float): Int =
        (((f - 1.2f) / (16.0f - 1.2f)) * 100f).roundToInt().coerceIn(0, 100)

    private fun triggerOpticalAfAt(nx: Float, ny: Float) {
        val (ax, ay) = computeAspectCrop(cameraEngine.activeSensor, viewWidth, viewHeight)
        val sy = if (flipVerticalEnabled) 1f - ny else ny
        cameraEngine.triggerTapFocus(
            normX = nx,
            normY = sy,
            lockAeAf = aeAfLocked,
            aspectScaleX = ax,
            aspectScaleY = ay,
            isFrontMirrored = (isFrontFacing xor mirrorEnabled)
        )
    }

    private fun sampleTapColor(nx: Float, ny: Float) {
        try {
            val bmp = binding.viewfinderTexture.getBitmap(96, 96) ?: return
            val cx = (nx * (bmp.width - 1)).roundToInt().coerceIn(0, bmp.width - 1)
            val cy = (ny * (bmp.height - 1)).roundToInt().coerceIn(0, bmp.height - 1)
            // 9x9 patch computes BOTH object mean RGB and local variance -> adaptive object tolerance!
            var sumR = 0f; var sumG = 0f; var sumB = 0f; var cnt = 0
            val rs = FloatArray(81); val gs = FloatArray(81); val bs = FloatArray(81)
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val px = (cx + dx).coerceIn(0, bmp.width - 1)
                    val py = (cy + dy).coerceIn(0, bmp.height - 1)
                    val col = bmp.getPixel(px, py)
                    val r = Color.red(col) / 255f
                    val g = Color.green(col) / 255f
                    val b = Color.blue(col) / 255f
                    rs[cnt] = r; gs[cnt] = g; bs[cnt] = b
                    sumR += r; sumG += g; sumB += b
                    cnt++
                }
            }
            if (cnt > 0) {
                val mr = (sumR / cnt).coerceIn(0f, 1f)
                val mg = (sumG / cnt).coerceIn(0f, 1f)
                val mb = (sumB / cnt).coerceIn(0f, 1f)
                var varSum = 0f
                for (i in 0 until cnt) {
                    val dr = rs[i] - mr; val dg = gs[i] - mg; val db = bs[i] - mb
                    varSum += dr * dr + dg * dg + db * db
                }
                val std = kotlin.math.sqrt((varSum / cnt).toDouble()).toFloat()
                tapColorR = mr
                tapColorG = mg
                tapColorB = mb
                // Uniform objects (cup/lid) => tight 0.10..0.14; textured objects (face/fabric) => adaptive 0.18..0.34
                tapTolerance = (0.095f + std * 1.15f).coerceIn(0.09f, 0.34f)
            }
            bmp.recycle()
        } catch (_: Throwable) {
        }
    }

    private fun computeHistogram64(bmp: android.graphics.Bitmap): IntArray {
        val bins = IntArray(64)
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        for (c in px) {
            val y = (0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)).toInt()
            bins[(y shr 2).coerceIn(0, 63)]++
        }
        return bins
    }

    private fun updateOpticalToggleVisuals() {
        binding.btnMirror.setTextColor(ContextCompat.getColor(this, if (mirrorEnabled) R.color.saravi_amber else R.color.text_secondary))
        binding.btnFlipV.setTextColor(ContextCompat.getColor(this, if (flipVerticalEnabled) R.color.saravi_amber else R.color.text_secondary))
        binding.btnFocusMode.text = "FOCUS:${focusEngine.focusPlaneMode.shortLabel}"
        binding.btnFocusMode.setTextColor(ContextCompat.getColor(this, if (focusEngine.focusPlaneMode == FocusPlaneMode.AUTO_SUBJECT) R.color.saravi_amber else R.color.saravi_teal))
        binding.btnFpsToggle.text = "${fpsMode.fps}FPS"
        binding.btnFpsToggle.setTextColor(ContextCompat.getColor(this, if (fpsMode == VideoFpsMode.FPS_60) R.color.saravi_teal else R.color.saravi_amber))
        binding.btnHdr.setTextColor(ContextCompat.getColor(this, if (hdrEnabled) R.color.saravi_amber else R.color.text_secondary))
        binding.btnTimer.text = timerMode.shortLabel
        binding.btnTimer.setTextColor(ContextCompat.getColor(this, if (timerMode != TimerMode.OFF) R.color.saravi_amber else R.color.text_secondary))
        binding.btnGrid.text = gridMode.shortLabel
        binding.btnGrid.setTextColor(ContextCompat.getColor(this, if (gridMode != GridOverlayMode.OFF) R.color.saravi_amber else R.color.text_secondary))
        binding.btnZebra.setTextColor(ContextCompat.getColor(this, if (zebraEnabled) R.color.saravi_red else R.color.text_secondary))
        binding.btnHist.setTextColor(ContextCompat.getColor(this, if (histogramEnabled) R.color.saravi_amber else R.color.text_secondary))
        binding.btnSpeed.text = speedMode.shortLabel
        binding.btnSpeed.setTextColor(ContextCompat.getColor(this, if (speedMode != VideoSpeedMode.NORMAL_1X) R.color.saravi_amber else R.color.text_secondary))
        binding.btnDng.setTextColor(ContextCompat.getColor(this, if (captureRawDng) R.color.saravi_teal else R.color.text_secondary))
        binding.tvFocusDist.text = "ZONE ${(focusEngine.radiusX * 100).roundToInt()}%"
    }

    private fun formatFocusDistanceLabel(norm: Float): String {
        return if (norm >= 0.94f) "∞" else String.format("%.2fm", 0.25f + norm.pow(2.0f) * 9.75f)
    }

    private fun flipCameraWithFeedback(view: View) {
        if (isRecording) return
        if (cameraEngine.lensCoordinator.frontSelfie == null && !isFrontFacing) {
            Toast.makeText(this, getString(R.string.no_front_camera), Toast.LENGTH_SHORT).show()
            return
        }
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        isFrontFacing = !isFrontFacing
        currentUiZoom = 1.0f
        aeAfLocked = false
        manualFocusOverride = false
        binding.focusOverlay.focusZoneMode = 0
        focusEngine.unlockAutoTracking()
        glEngine.clearAiMask()
        if (isFrontFacing && flashMode == FlashMode.TORCH) {
            flashMode = FlashMode.AUTO
            binding.btnFlash.text = "F:AUTO"
        }
        updateFlipLabels()
        rebuildZoomPills()
        requestOpenCamera(delayMs = 50L)
    }

    private fun updateFlipLabels() {
        val nextLabel = getString(if (isFrontFacing) R.string.lens_rear else R.string.lens_front)
        binding.tvFlipLabel.text = nextLabel
        binding.btnTopFlip.text = nextLabel
    }

    private fun rebuildModeCarousel() {
        val row = binding.modeCarousel
        row.removeAllViews()
        val labels = mapOf(
            CaptureMode.CINEMATIC to getString(R.string.mode_cinematic),
            CaptureMode.VIDEO to getString(R.string.mode_video),
            CaptureMode.PHOTO to getString(R.string.mode_photo),
            CaptureMode.PORTRAIT to getString(R.string.mode_portrait),
            CaptureMode.PRO to getString(R.string.mode_pro),
            CaptureMode.NIGHT to getString(R.string.mode_night)
        )
        CaptureMode.entries.forEach { mode ->
            val tv = TextView(this).apply {
                text = labels[mode]
                textSize = 12f
                isAllCaps = true
                setPadding(24, 8, 24, 8)
                setTextColor(ContextCompat.getColor(context, if (mode == currentMode) R.color.saravi_amber else R.color.text_secondary))
                setOnClickListener {
                    if (isRecording) return@setOnClickListener
                    currentMode = mode
                    rebuildModeCarousel()
                    updateModePanels()
                    updateShutterVisual()
                    requestOpenCamera(delayMs = 40L)
                }
            }
            row.addView(tv)
        }
        updateModePanels()
    }

    private fun updateModePanels() {
        val showBokeh = currentMode == CaptureMode.CINEMATIC ||
            currentMode == CaptureMode.PORTRAIT ||
            focusEngine.focusPlaneMode != FocusPlaneMode.AUTO_SUBJECT
        binding.apertureBar.visibility = if (showBokeh) View.VISIBLE else View.GONE
        binding.focusBar.visibility = if (focusEngine.focusPlaneMode != FocusPlaneMode.AUTO_SUBJECT) View.VISIBLE else View.GONE
        binding.proBar.visibility = if (currentMode == CaptureMode.PRO) View.VISIBLE else View.GONE
        binding.proManualRow.visibility = if (currentMode == CaptureMode.PRO) View.VISIBLE else View.GONE
    }

    private fun rebuildStylePresets() {
        val row = binding.stylePresetRow
        row.removeAllViews()
        StylePreset.entries.forEach { preset ->
            val chip = TextView(this).apply {
                text = preset.label
                textSize = 10f
                setPadding(18, 10, 18, 10)
                setTextColor(ContextCompat.getColor(context, if (preset == currentStylePreset) R.color.saravi_amber else R.color.text_primary))
                setOnClickListener { applyStylePreset(preset) }
            }
            row.addView(chip)
        }
    }

    private fun applyStylePreset(preset: StylePreset) {
        currentStylePreset = preset
        styleTone = preset.tone
        styleColor = preset.color
        styleWarmth = preset.warmth
        durabilityGuard.stylePresetId = preset.id
        binding.stylePad.tone = styleTone
        binding.stylePad.colorIntensity = styleColor
        rebuildStylePresets()
        pushTuning()
    }

    private fun rebuildZoomPills() {
        val container = binding.zoomPills
        container.removeAllViews()
        val stops = cameraEngine.lensCoordinator.getLensFocalStops(isFrontFacing)
        binding.zoomWheel.minZoom = stops.first().first
        binding.zoomWheel.maxZoom = SaraviQuirks.activeProfile.defaultMaxVirtualZoom
        binding.zoomWheel.currentZoom = currentUiZoom

        stops.forEach { (step, label) ->
            val tv = TextView(this).apply {
                text = label
                textSize = 10.5f
                setPadding(16, 8, 16, 8)
                val selected = abs(currentUiZoom - step) < 0.22f
                setTextColor(ContextCompat.getColor(context, if (selected) R.color.saravi_amber else R.color.text_primary))
                setOnClickListener {
                    applyZoom(step)
                    binding.zoomWheel.visibility = View.GONE
                }
                setOnLongClickListener {
                    binding.zoomWheel.visibility = if (binding.zoomWheel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    true
                }
            }
            container.addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun applyZoom(targetUiZoom: Float) {
        val prevSensor = cameraEngine.activeSensor
        val targetSensor = cameraEngine.lensCoordinator.resolveSensorForZoom(isFrontFacing, targetUiZoom)
        currentUiZoom = targetUiZoom.coerceIn(
            if (!isFrontFacing && cameraEngine.lensCoordinator.rearUltra != null) 0.5f else 1.0f,
            SaraviQuirks.activeProfile.defaultMaxVirtualZoom
        )
        binding.zoomWheel.currentZoom = currentUiZoom
        rebuildZoomPills()

        if (targetSensor != null && prevSensor?.cameraId != targetSensor.cameraId) {
            requestOpenCamera(delayMs = 40L)
        } else {
            pushTuning()
            updateStatusBadge()
        }
    }

    private fun pushTuning() {
        val sensor = cameraEngine.activeSensor ?: return
        val split = cameraEngine.lensCoordinator.splitZoom(sensor, currentUiZoom)
        cameraEngine.updateTuning(buildCurrentTuning(split.hardwareZoom))
    }

    private fun buildCurrentTuning(hwZoom: Float): SaraviRequestTuner.CaptureTuning {
        return SaraviRequestTuner.CaptureTuning(
            mode = currentMode,
            hardwareZoom = hwZoom,
            flashMode = flashMode,
            evCompIndex = currentEvIndex,
            isLogFlat = currentStylePreset.isLogFlat,
            actionMode = actionModeEnabled,
            targetFps = fpsMode.fps,
            antiBanding50Hz = antiBanding50Hz,
            focusPlaneMode = focusEngine.focusPlaneMode,
            focusDistanceNorm = focusEngine.targetFocusDistance,
            manualFocusOverride = manualFocusOverride,
            afLockActive = aeAfLocked,
            manualIso = if (currentMode == CaptureMode.PRO) manualIso else null,
            manualExposureNs = if (currentMode == CaptureMode.PRO) manualExposureNs else null,
            lockAeAwb = aeAfLocked || (isRecording && currentMode == CaptureMode.PRO)
        )
    }

    private fun refreshGalleryThumbnail() {
        processingExecutor.execute {
            val latest = SaraviMediaStore.listRecentMedia(this, limit = 1).firstOrNull()
            val thumb = latest?.let { SaraviMediaStore.loadThumbnail(this, it, maxDim = 140) }
            runOnUiThread {
                if (thumb != null) binding.imgGalleryThumb.setImageBitmap(thumb)
                else binding.imgGalleryThumb.setImageResource(R.drawable.ic_saravi_portrait)
                binding.tvVideoPlayBadge.visibility = if (latest?.isVideo == true) View.VISIBLE else View.GONE
            }
        }
    }

    private fun playShutterFeedback() {
        try { actionSound.play(MediaActionSound.SHUTTER_CLICK) } catch (_: Throwable) {}
        binding.shutterFlashOverlay.visibility = View.VISIBLE
        uiHandler.postDelayed({ binding.shutterFlashOverlay.visibility = View.GONE }, 90L)
    }

    private fun triggerPhotoWithOptionalTimer(burstCount: Int) {
        if (timerMode == TimerMode.OFF || burstCount > 1) {
            burstRemaining = burstCount - 1
            triggerPhotoCapture()
            return
        }
        var remain = timerMode.seconds
        binding.tvTimerCountdown.visibility = View.VISIBLE
        val tick = object : Runnable {
            override fun run() {
                if (remain <= 0) {
                    binding.tvTimerCountdown.visibility = View.GONE
                    burstRemaining = 0
                    triggerPhotoCapture()
                } else {
                    binding.tvTimerCountdown.text = remain.toString()
                    try { actionSound.play(MediaActionSound.FOCUS_COMPLETE) } catch (_: Throwable) {}
                    remain--
                    uiHandler.postDelayed(this, 1000L)
                }
            }
        }
        uiHandler.post(tick)
    }

    private fun triggerPhotoCapture() {
        val sensor = cameraEngine.activeSensor ?: run {
            Toast.makeText(this, "Camera initializing...", Toast.LENGTH_SHORT).show()
            return
        }
        durabilityGuard.refreshVitals()
        if (durabilityGuard.isStorageLow) {
            Toast.makeText(this, getString(R.string.low_storage_warning), Toast.LENGTH_LONG).show()
        }
        if (!shutterBusy.compareAndSet(false, true)) return
        uiHandler.postDelayed({ shutterBusy.set(false) }, 3500L)

        val split = cameraEngine.lensCoordinator.splitZoom(sensor, currentUiZoom)
        val wantRetinaFlash = isFrontFacing && (flashMode == FlashMode.ON || flashMode == FlashMode.AUTO)

        val executeShot = {
            try {
                playShutterFeedback()
                val jpegOrientation = sensor.sensorOrientation % 360
                if (currentMode == CaptureMode.NIGHT || hdrEnabled || (currentMode == CaptureMode.PRO && computationalLongExpFrames > 1)) {
                    val onBurst: (List<RawYuvFrame>) -> Unit = { frames ->
                        processingExecutor.execute {
                            try {
                                val styleParams = MultiFrameEngine.StyleParams(styleTone, styleColor, styleWarmth, currentStylePreset.isLogFlat, currentStylePreset.isMonochrome)
                                val effMirror = (sensor.isFrontFacing && SaraviQuirks.activeProfile.mirrorSelfieOutputByDefault) xor mirrorEnabled
                                val effLl = maxOf(
                                    if (currentMode == CaptureMode.NIGHT) maxOf(0.55f, lightSensorEngine.lowLightGain) else lightSensorEngine.lowLightGain,
                                    if (currentMode == CaptureMode.PRO) computationalIsoGain else 0f
                                )
                                val bmp = MultiFrameEngine.fuseToBitmap(
                                    frames = frames,
                                    shaderZoom = split.shaderZoom,
                                    style = styleParams,
                                    rotationDegrees = if (sensor.isFrontFacing) (360 - sensor.sensorOrientation) % 360 else sensor.sensorOrientation,
                                    mirrorHorizontal = effMirror,
                                    flipVertical = flipVerticalEnabled,
                                    lowLightGain = effLl,
                                    isNightBoost = currentMode == CaptureMode.NIGHT || computationalLongExpFrames > 1,
                                    targetLongEdge = SaraviQuirks.activeProfile.target2KLongEdge
                                )
                                val tag = if (hdrEnabled) "SARAVI_2K_HDR" else if (computationalLongExpFrames > 1) "SARAVI_2K_LONG" else "SARAVI_2K_NIGHT"
                                SaraviMediaStore.saveBitmapJpeg(this, bmp, tag)
                                var savedDng = false
                                if (captureRawDng && !sensor.supportsRaw) {
                                    savedDng = SaraviMediaStore.saveLinearDngBitmap(
                                        this, bmp, "Saravi Optics", "${Build.MANUFACTURER} ${Build.MODEL}",
                                        if (sensor.isFrontFacing) "SARAVI_S_DNG16" else "SARAVI_R_DNG16"
                                    ) != null
                                }
                                bmp.recycle()
                                refreshGalleryThumbnail()
                                runOnUiThread {
                                    Toast.makeText(this, getString(if (savedDng) R.string.dng_saved else R.string.saved_media), Toast.LENGTH_SHORT).show()
                                }
                            } catch (t: Throwable) {
                                runOnUiThread { Toast.makeText(this, "Save failed: ${t.message}", Toast.LENGTH_SHORT).show() }
                            } finally {
                                shutterBusy.set(false)
                            }
                        }
                    }
                    if (hdrEnabled) cameraEngine.captureHdrBurstOrJpeg(jpegOrientation, onBurst)
                    else cameraEngine.captureNightBurstOrJpeg(jpegOrientation, onBurst)
                } else {
                    cameraEngine.captureFullResJpeg(jpegOrientation, captureRawDng = captureRawDng && sensor.supportsRaw)
                }
            } catch (t: Throwable) {
                shutterBusy.set(false)
                Toast.makeText(this, "Capture error: ${t.message}", Toast.LENGTH_SHORT).show()
            }
        }

        if (wantRetinaFlash) {
            val lp = window.attributes
            val prevBrightness = lp.screenBrightness
            lp.screenBrightness = SaraviQuirks.activeProfile.selfieRetinaFlashBoost
            window.attributes = lp
            binding.retinaFlashOverlay.visibility = View.VISIBLE
            uiHandler.postDelayed({
                executeShot()
                uiHandler.postDelayed({
                    binding.retinaFlashOverlay.visibility = View.GONE
                    val restore = window.attributes
                    restore.screenBrightness = prevBrightness
                    window.attributes = restore
                }, 220L)
            }, 140L)
        } else {
            executeShot()
        }
    }

    /**
     * Saravi v3.0.0: NEVER blocks recording!
     * Uses GPU GLES3/GLES2 encoder surface when active (now fixed on Mali-G57!),
     * and falls back automatically to Direct Camera2 Video Surface if GL bypass is active.
     */
    private fun toggleRecording() {
        if (!isRecording) {
            durabilityGuard.refreshVitals()
            if (durabilityGuard.isStorageLow) {
                Toast.makeText(this, getString(R.string.low_storage_warning), Toast.LENGTH_SHORT).show()
            }
            try { actionSound.play(MediaActionSound.START_VIDEO_RECORDING) } catch (_: Throwable) {}
            focusEngine.startRecording()
            val directSensor = cameraEngine.activeSensor
            val recMaxEdge = if (viewWidth <= 800) 1280 else 1920
            val started = if (useDirectBypass) {
                videoRecorder.start(
                    targetFps = fpsMode.fps,
                    forcedSize = directSensor?.bestDirectVideoSize,
                    rotationHint = directSensor?.sensorOrientation ?: 90,
                    maxLongEdge = recMaxEdge
                )
            } else {
                videoRecorder.start(
                    targetFps = if (directSensor?.fps60Range != null) fpsMode.fps else minOf(fpsMode.fps, 30),
                    forcedSize = null,
                    rotationHint = 0,
                    maxLongEdge = recMaxEdge
                )
            }
            if (started != null) {
                val (surf, profile) = started
                if (useDirectBypass) {
                    isDirectRecording = true
                    cameraEngine.attachDirectVideoSurface(surf)
                } else {
                    isDirectRecording = false
                    glEngine.pace60FpsEncoder = (fpsMode == VideoFpsMode.FPS_60) && (cameraEngine.activeSensor?.fps60Range == null)
                    glEngine.attachEncoderSurface(surf, profile.width, profile.height)
                }
                isRecording = true
                recordStartMs = System.currentTimeMillis()
                pushTuning()
                updateShutterVisual()
            } else {
                focusEngine.stopRecording()
                Toast.makeText(this, "Video encoder failed to start", Toast.LENGTH_SHORT).show()
            }
        } else {
            try { actionSound.play(MediaActionSound.STOP_VIDEO_RECORDING) } catch (_: Throwable) {}
            isRecording = false
            focusEngine.stopRecording()
            if (isDirectRecording) {
                isDirectRecording = false
                cameraEngine.attachDirectVideoSurface(null)
            } else {
                glEngine.attachEncoderSurface(null)
            }
            val exported = videoRecorder.stopAndExport(
                currentStylePreset.id,
                if (currentMode == CaptureMode.CINEMATIC) focusEngine.recordedKeyframes.toList() else null
            )
            updateShutterVisual()
            updateStatusBadge()
            if (exported != null) {
                refreshGalleryThumbnail()
                Toast.makeText(this, getString(R.string.saved_media), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun updateShutterVisual() {
        val isVid = currentMode == CaptureMode.VIDEO || currentMode == CaptureMode.CINEMATIC
        val shape = GradientDrawable().apply {
            shape = if (isRecording) GradientDrawable.RECTANGLE else GradientDrawable.OVAL
            cornerRadius = if (isRecording) 18f else 999f
            setColor(ContextCompat.getColor(this@MainActivity, if (isVid) R.color.saravi_red else R.color.text_primary))
        }
        binding.shutterInner.background = shape
    }

    private fun updateStatusBadge() {
        val s = cameraEngine.activeSensor ?: return
        val split = cameraEngine.lensCoordinator.splitZoom(s, currentUiZoom)
        val role = if (s.isFrontFacing) "SELFIE" else if (s.role == LensRole.REAR_ULTRA) "ULTRA" else "REAR"
        val live = if (useDirectBypass) directLiveFps else glEngine.liveFps
        val fpsLabel = if (live > 0) "${live}fps" else "${fpsMode.fps}fps"
        val gpuTag = if (useDirectBypass) "HW" else "${glEngine.lastGpuMs.roundToInt()}ms ${glEngine.activeShaderTier}"
        binding.tvStatusBadge.text = String.format(
            "%s %dmm • %s • %s",
            role, split.equivMm, fpsLabel, gpuTag
        )
    }

    private fun computeAspectCrop(sensor: CameraSensorProfile?, vw: Int, vh: Int): Pair<Float, Float> {
        if (sensor == null || vw <= 0 || vh <= 0) return 1f to 1f
        val rotated = sensor.sensorOrientation == 90 || sensor.sensorOrientation == 270
        val sw = (if (rotated) sensor.bestPreviewSize.height else sensor.bestPreviewSize.width).toFloat()
        val sh = (if (rotated) sensor.bestPreviewSize.width else sensor.bestPreviewSize.height).toFloat()
        if (sw <= 0f || sh <= 0f) return 1f to 1f
        val viewRatio = vw.toFloat() / vh.toFloat()
        val sensorRatio = sw / sh
        return if (viewRatio < sensorRatio) {
            (viewRatio / sensorRatio).coerceIn(0.3f, 1.0f) to 1.0f
        } else {
            1.0f to (sensorRatio / viewRatio).coerceIn(0.3f, 1.0f)
        }
    }

    private fun applyDirectTextureTransform(sensor: CameraSensorProfile?, vw: Int, vh: Int) {
        if (sensor == null || vw <= 0 || vh <= 0) return
        val (ax, ay) = computeAspectCrop(sensor, vw, vh)
        val matrix = Matrix()
        val cx = vw / 2f; val cy = vh / 2f
        val effMirror = sensor.isFrontFacing xor mirrorEnabled
        matrix.postScale(if (effMirror) -1f / ax else 1f / ax, if (flipVerticalEnabled) -1f / ay else 1f / ay, cx, cy)
        binding.viewfinderTexture.setTransform(matrix)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val dir = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1f else -1f
            when (volumeRole) {
                VolumeControlRole.ZOOM -> applyZoom(currentUiZoom + dir * 0.4f)
                VolumeControlRole.APERTURE -> {
                    focusEngine.apertureF = (focusEngine.apertureF - dir * 0.6f).coerceIn(1.2f, 16.0f)
                    binding.tvAperture.text = String.format("f/%.1f", focusEngine.apertureF)
                }
                VolumeControlRole.EV -> {
                    cameraEngine.activeSensor?.aeCompRange?.let { range ->
                        currentEvIndex = (currentEvIndex + dir.toInt()).coerceIn(range.lower, range.upper)
                        pushTuning()
                    }
                }
                VolumeControlRole.SHUTTER -> {
                    if (currentMode == CaptureMode.VIDEO || currentMode == CaptureMode.CINEMATIC) toggleRecording()
                    else triggerPhotoWithOptionalTimer(burstCount = 1)
                }
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun showHardwareInspectorDialog() {
        val quirks = SaraviQuirks.activeProfile
        val sb = StringBuilder()
        sb.appendLine("Saravi v3.6.0 • ${quirks.profileName}")
        sb.appendLine("Optics: Canon EOS R5 II + EF-S 18-55mm IS STM")
        sb.appendLine("Auto-Evolution: ${autoEvolution.statusSummary()}")
        sb.appendLine("AI Seg: ${if (segmenter.isAvailable) "ML Kit Selfie ACTIVE" else "fallback"} | Pipeline: $activeGlTag / $activeStreamMode | Tier: ${glEngine.activeShaderTier}")
        sb.appendLine("LiveFPS: ${if (useDirectBypass) directLiveFps else glEngine.liveFps} | GPU: ${String.format("%.1f", glEngine.lastGpuMs)}ms | AF State: ${cameraEngine.lastAfStateName}")
        sb.appendLine("FullShader: ${glEngine.isFullShaderActive} | DualKawase: ${glEngine.isBlurFboActive}")
        sb.appendLine("GL Diag: ${glEngine.lastInitDiagnostic}")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
        sb.appendLine("Safe HW ISP Zoom Cap: ${quirks.maxSafeHardwareZoom}x (GPU up to ${quirks.defaultMaxVirtualZoom}x)")
        sb.appendLine("Ambient Light: ${lightSensorEngine.statusSummary()}")
        sb.appendLine("Video Target: ${videoRecorder.selectBestEncoderProfile(targetFps = fpsMode.fps).let { "${it.width}x${it.height} @ ${it.fps}fps (${it.bitrateBps / 1_000_000}Mbps)" }}")
        sb.appendLine("--- Durability Guard ---")
        sb.appendLine(durabilityGuard.buildHealthReport())
        sb.appendLine("--- Discovered Sensors & OEM Extensions ---")
        cameraEngine.discoveredSensors.forEach { s ->
            val ext = if (s.supportedExtensions.isEmpty()) "none" else s.supportedExtensions.joinToString(",")
            val rawDesc = if (s.supportsRaw) "HW Bayer" else "LinearRaw 16-bit DNG 1.4"
            sb.appendLine("ID ${s.cameraId} [${s.role}] • ${s.hardwareLevelName}")
            sb.appendLine("  Max MP: ${String.format("%.1f", s.maxMegapixels)} | RAW: $rawDesc | Manual:${s.supportsManualSensor}")
            sb.appendLine("  DirectVid: ${s.bestDirectVideoSize.width}x${s.bestDirectVideoSize.height} | 60fps: ${s.fps60Range ?: "paced"} | MinFocus: ${s.minFocusDistance}")
            sb.appendLine("  OEM Ext: $ext")
        }
        AlertDialog.Builder(this).setTitle(R.string.inspector_title).setMessage(sb.toString()).setPositiveButton("OK", null).show()
    }

    override fun onCameraOpened(sensor: CameraSensorProfile, streamMode: String) {
        activeStreamMode = streamMode
        durabilityGuard.markFrameAlive()
        runOnUiThread {
            binding.btnHiRes.text = if (useHighResRaw50Mp && sensor.highResJpegSize != null) "${sensor.maxMegapixels.roundToInt()}MP" else "2K NR"
            updateModePanels()
            updateStatusBadge()
        }
    }

    override fun onFacesDetected(faces: List<SaraviCameraEngine.NormalizedFace>) {
        latestFaces = faces
        focusEngine.updateFaces(faces)
        binding.focusOverlay.faces = faces
        binding.focusOverlay.activeFaceIndex = focusEngine.activeFaceIndex
    }

    override fun onExposureTelemetry(iso: Int?, exposureNs: Long?) {
        lightSensorEngine.updateCameraTelemetry(iso, exposureNs)
    }

    override fun onFocusStateChanged(locked: Boolean, success: Boolean) {
        runOnUiThread {
            val zMode = binding.focusOverlay.focusZoneMode
            binding.focusOverlay.focusLockedBadge = if (zMode != 0) {
                val base = when (zMode) {
                    1 -> "SHARP SPOT"
                    2 -> "BLUR SPOT"
                    3 -> "FOCAL PLANE"
                    else -> "AF"
                }
                when {
                    locked && success -> "$base • AF LOCK"
                    locked -> "$base • TRY"
                    else -> base
                }
            } else {
                when {
                    locked && success -> "AF LOCK"
                    locked -> "AF TRY"
                    else -> null
                }
            }
        }
    }

    override fun onRawDngCaptured(dngBytes: ByteArray, sensor: CameraSensorProfile) {
        processingExecutor.execute {
            SaraviMediaStore.saveDngBytes(this, dngBytes, if (sensor.isFrontFacing) "SARAVI_S_RAW" else "SARAVI_R_RAW")
            refreshGalleryThumbnail()
            runOnUiThread { Toast.makeText(this, getString(R.string.dng_saved), Toast.LENGTH_SHORT).show() }
        }
    }

    override fun onRawJpegCaptured(bytes: ByteArray, sensor: CameraSensorProfile) {
        val split = cameraEngine.lensCoordinator.splitZoom(sensor, currentUiZoom)
        val rawDirect = useHighResRaw50Mp && sensor.highResJpegSize != null &&
            currentMode == CaptureMode.PHOTO && split.shaderZoom <= 1.05f &&
            !mirrorEnabled && !flipVerticalEnabled &&
            !(captureRawDng && !sensor.supportsRaw)
        val wantsBokeh = currentMode == CaptureMode.PORTRAIT ||
            currentMode == CaptureMode.CINEMATIC ||
            focusEngine.focusPlaneMode != FocusPlaneMode.AUTO_SUBJECT
        val bokeh = if (wantsBokeh && focusEngine.apertureF < 15.5f) focusEngine.bokehStrength else 0f
        val styleParams = MultiFrameEngine.StyleParams(styleTone, styleColor, styleWarmth, currentStylePreset.isLogFlat, currentStylePreset.isMonochrome)
        val effMirror = (sensor.isFrontFacing && SaraviQuirks.activeProfile.mirrorSelfieOutputByDefault) xor mirrorEnabled
        val effLowLight = maxOf(
            lightSensorEngine.lowLightGain,
            if (currentMode == CaptureMode.PRO) computationalIsoGain else 0f
        )

        processingExecutor.execute {
            try {
                var savedLinearDng = false
                if (rawDirect) {
                    SaraviMediaStore.saveRawJpegBytes(this, bytes, prefix = if (sensor.isFrontFacing) "SARAVI_SELFIE_HI" else "SARAVI_REAR_50MP")
                } else {
                    val bmp = MultiFrameEngine.enhanceJpegTo2K(
                        jpegBytes = bytes,
                        targetLongEdge = SaraviQuirks.activeProfile.target2KLongEdge,
                        shaderZoom = split.shaderZoom,
                        denoiseStrength = denoiseStrength,
                        style = styleParams,
                        mirrorHorizontal = effMirror,
                        flipVertical = flipVerticalEnabled,
                        lowLightGain = effLowLight,
                        bokehStrength = if (durabilityGuard.isThermalThrottled) bokeh * 0.5f else bokeh,
                        focusPlaneMode = focusEngine.focusPlaneMode,
                        focusDistance = focusEngine.currentFocusDistance,
                        focusX = focusEngine.currentX,
                        focusY = focusEngine.currentY,
                        focusRadiusX = focusEngine.radiusX,
                        focusRadiusY = focusEngine.radiusY,
                        aiMask = latestAiMask,
                        maskW = latestAiMaskW,
                        maskH = latestAiMaskH,
                        tapColorR = tapColorR,
                        tapColorG = tapColorG,
                        tapColorB = tapColorB,
                        tapTolerance = tapTolerance
                    )
                    SaraviMediaStore.saveBitmapJpeg(this, bmp, prefix = if (sensor.isFrontFacing) "SARAVI_2K_SELFIE" else "SARAVI_2K_REAR")
                    if (captureRawDng && !sensor.supportsRaw) {
                        savedLinearDng = SaraviMediaStore.saveLinearDngBitmap(
                            this, bmp, "Saravi Optics", "${Build.MANUFACTURER} ${Build.MODEL}",
                            if (sensor.isFrontFacing) "SARAVI_S_DNG16" else "SARAVI_R_DNG16"
                        ) != null
                    }
                    bmp.recycle()
                }
                refreshGalleryThumbnail()
                runOnUiThread {
                    if (burstRemaining <= 0) {
                        Toast.makeText(this, getString(if (savedLinearDng) R.string.dng_saved else R.string.saved_media), Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (t: Throwable) {
                try {
                    SaraviMediaStore.saveRawJpegBytes(this, bytes, "SARAVI_RAW")
                    refreshGalleryThumbnail()
                } catch (_: Throwable) {}
            } finally {
                shutterBusy.set(false)
                if (burstRemaining > 0) {
                    burstRemaining--
                    uiHandler.postDelayed({ triggerPhotoCapture() }, 180L)
                }
            }
        }
    }

    override fun onError(message: String) {
        runOnUiThread {
            shutterBusy.set(false)
            binding.tvStatusBadge.text = "ERR: $message"
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensurePermissions() {
        val needed = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.READ_MEDIA_IMAGES)
            needed.add(Manifest.permission.READ_MEDIA_VIDEO)
        }
        val missing = needed.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())
    }
}
