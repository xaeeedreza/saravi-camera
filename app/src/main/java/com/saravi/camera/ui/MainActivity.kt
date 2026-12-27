package com.saravi.camera.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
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
import com.saravi.camera.camera.SaraviCameraEngine
import com.saravi.camera.camera.SaraviRequestTuner
import com.saravi.camera.core.*
import com.saravi.camera.databinding.ActivityMainBinding
import com.saravi.camera.graphics.ActionStabilizer
import com.saravi.camera.graphics.CinematicFocusEngine
import com.saravi.camera.graphics.SaraviGlEngine
import com.saravi.camera.media.SaraviBridgeServer
import com.saravi.camera.media.SaraviMediaStore
import com.saravi.camera.media.SaraviVideoRecorder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), SaraviCameraEngine.Listener {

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
    private lateinit var actionStabilizer: ActionStabilizer
    private lateinit var lightSensorEngine: SaraviLightSensorEngine
    private lateinit var durabilityGuard: SaraviDurabilityGuard
    private lateinit var videoRecorder: SaraviVideoRecorder
    private lateinit var bridgeServer: SaraviBridgeServer
    private val processingExecutor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())
    private val actionSound = MediaActionSound()
    private val shutterBusy = AtomicBoolean(false)

    private var isFrontFacing = false
    private var currentMode = CaptureMode.PHOTO
    private var flashMode = FlashMode.OFF
    private var useHighResRaw50Mp = false
    private var actionModeEnabled = false
    private var focusPeakingEnabled = false
    private var isRecording = false
    private var recordStartMs = 0L
    private var activeStreamMode = "INIT"
    private var activeGlTag = "GLES"
    private var useDirectBypass = false

    private var mirrorEnabled = false
    private var flipVerticalEnabled = false
    private var prefer60Fps = true
    private var antiBanding50Hz = true
    private var currentUiZoom = 1.0f
    private var denoiseStrength = SaraviQuirks.activeProfile.defaultDenoiseStrength
    private var currentEvIndex = 0
    private var currentStylePreset = StylePreset.STANDARD
    private var styleTone = 0.0f
    private var styleColor = 0.0f
    private var styleWarmth = 0.0f
    private var volumeRole = VolumeControlRole.ZOOM

    private var latestFaces: List<SaraviCameraEngine.NormalizedFace> = emptyList()
    private var viewSurfaceTexture: SurfaceTexture? = null
    private var viewWidth = 0
    private var viewHeight = 0
    private var lastTapMs = 0L
    private var lastWatchdogCheckMs = 0L
    private var baseStatusTopMargin = 0
    private val startTimeMs = System.currentTimeMillis()

    private val openRunnable = Runnable { performOpenActiveCamera() }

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
                focusEngine.focusPlaneMode != FocusPlaneMode.AUTO_SUBJECT
            val rawBokeh = if (wantsBokeh) focusEngine.bokehStrength else 0f
            val effectiveBokeh = if (durabilityGuard.isThermalThrottled) rawBokeh * 0.5f else rawBokeh
            val portraitLight = if (currentMode == CaptureMode.PORTRAIT) 0.85f else 0f
            val effectiveMirror = isFrontFacing xor mirrorEnabled
            val opticalTime = ((System.currentTimeMillis() - startTimeMs) % 60_000L) / 1000f

            glEngine.renderState = SaraviGlEngine.RenderState(
                aspectScaleX = ax,
                aspectScaleY = ay,
                shaderZoom = split?.shaderZoom ?: 1.0f,
                denoiseStrength = denoiseStrength,
                lowLightGain = lightSensorEngine.lowLightGain,
                opticalTime = opticalTime,
                stabOffsetX = if (actionModeEnabled) actionStabilizer.offsetX else 0f,
                stabOffsetY = if (actionModeEnabled) actionStabilizer.offsetY else 0f,
                actionCrop = if (actionModeEnabled) 1f + SaraviQuirks.activeProfile.cropStabilizationMargin else 1f,
                mirrorX = effectiveMirror,
                flipY = flipVerticalEnabled,
                styleTone = styleTone,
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
                portraitLight = portraitLight,
                focusPeaking = focusPeakingEnabled && currentMode == CaptureMode.PRO
            )

            // Watchdog auto-recovery if preview stalls > 4.2s while app is active
            val now = System.currentTimeMillis()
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
                val lensTag = if (isFrontFacing) "SELFIE" else "REAR"
                val fpsTag = if (prefer60Fps) "60" else "30"
                val resTag = videoRecorder.activeProfile?.let { "${it.width}x${it.height}" } ?: "REC"
                binding.tvStatusBadge.text = String.format("REC %02d:%02d • %s %sfps • %s %.1fx • MIC %d%%", mm, ss, resTag, fpsTag, lensTag, currentUiZoom, vu)
            }
            uiHandler.postDelayed(this, 33L)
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

        // Restore persisted preferences
        mirrorEnabled = durabilityGuard.mirrorEnabled
        flipVerticalEnabled = durabilityGuard.flipVerticalEnabled
        prefer60Fps = durabilityGuard.prefer60Fps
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
            binding.topBar.setPadding(
                binding.topBar.paddingLeft,
                baseTopPad + bars.top,
                binding.topBar.paddingRight,
                binding.topBar.paddingBottom
            )
            (binding.statusRow.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.topMargin = baseStatusTopMargin + bars.top + 8
                binding.statusRow.layoutParams = lp
            }
            binding.bottomDeck.setPadding(
                binding.bottomDeck.paddingLeft,
                binding.bottomDeck.paddingTop,
                binding.bottomDeck.paddingRight,
                baseBottomPad + bars.bottom + 8
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    override fun onResume() {
        super.onResume()
        actionStabilizer.start()
        lightSensorEngine.start()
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
        cameraEngine.close()
    }

    override fun onDestroy() {
        super.onDestroy()
        bridgeServer.stop()
        cameraEngine.shutdown()
        glEngine.release()
        processingExecutor.shutdown()
        try { actionSound.release() } catch (_: Throwable) {}
    }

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
                if (useDirectBypass) {
                    applyDirectTextureTransform(cameraEngine.activeSensor, viewWidth, viewHeight)
                }
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                uiHandler.removeCallbacks(openRunnable)
                cameraEngine.close()
                glEngine.detachPreviewSurface()
                viewSurfaceTexture = null
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                if (useDirectBypass) durabilityGuard.markFrameAlive()
            }
        }
    }

    private fun attachGlAndOpen(surface: SurfaceTexture, w: Int, h: Int) {
        glEngine.attachPreviewSurface(
            viewSurfaceTexture = surface,
            width = w,
            height = h,
            onReady = { _, glVer ->
                useDirectBypass = false
                activeGlTag = "GLES$glVer"
                runOnUiThread {
                    if (hasCameraPermission()) requestOpenCamera(delayMs = 40L)
                }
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
        glEngine.pace60FpsEncoder = prefer60Fps && sensor.fps60Range == null
        if (useDirectBypass) {
            applyDirectTextureTransform(sensor, viewWidth, viewHeight)
        }
        val split = cameraEngine.lensCoordinator.splitZoom(sensor, currentUiZoom)
        val tuning = buildCurrentTuning(split.hardwareZoom)
        cameraEngine.openSensor(sensor, targetTex, tuning, useHighResJpeg = useHighResRaw50Mp)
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
            binding.btnDenoise.setTextColor(
                ContextCompat.getColor(this, if (pct == 0) R.color.text_secondary else R.color.saravi_teal)
            )
        }

        binding.btnAction.setOnClickListener {
            actionModeEnabled = !actionModeEnabled
            actionStabilizer.enabled = actionModeEnabled
            binding.btnAction.setTextColor(
                ContextCompat.getColor(this, if (actionModeEnabled) R.color.saravi_amber else R.color.text_secondary)
            )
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
            focusEngine.focusPlaneMode = modes[(focusEngine.focusPlaneMode.ordinal + 1) % modes.size]
            durabilityGuard.focusModeName = focusEngine.focusPlaneMode.name
            if (focusEngine.focusPlaneMode == FocusPlaneMode.NEAR_BG_BLUR) {
                focusEngine.targetFocusDistance = 0.22f
                binding.seekFocusDist.progress = 22
            } else if (focusEngine.focusPlaneMode == FocusPlaneMode.FAR_FG_BLUR) {
                focusEngine.targetFocusDistance = 0.85f
                binding.seekFocusDist.progress = 85
            }
            updateOpticalToggleVisuals()
            updateModePanels()
            pushTuning()
        }

        binding.btnFpsToggle.setOnClickListener {
            if (isRecording) return@setOnClickListener
            prefer60Fps = !prefer60Fps
            durabilityGuard.prefer60Fps = prefer60Fps
            cameraEngine.activeSensor?.let { s ->
                glEngine.pace60FpsEncoder = prefer60Fps && s.fps60Range == null
            }
            updateOpticalToggleVisuals()
            pushTuning()
        }

        binding.btnStyles.setOnClickListener {
            binding.stylePanel.visibility = if (binding.stylePanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        binding.btnResetStyle.setOnClickListener { applyStylePreset(StylePreset.STANDARD) }

        binding.stylePad.onChanged = { tone, color ->
            styleTone = tone
            styleColor = color
        }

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

        binding.btnGallery.setOnClickListener {
            startActivity(Intent(this, GalleryActivity::class.java))
        }

        binding.btnVolMode.setOnClickListener {
            val values = VolumeControlRole.entries
            volumeRole = values[(volumeRole.ordinal + 1) % values.size]
            binding.btnVolMode.text = volumeRole.label
        }

        binding.btnShutter.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            when (currentMode) {
                CaptureMode.VIDEO, CaptureMode.CINEMATIC -> toggleRecording()
                else -> triggerPhotoCapture()
            }
        }

        binding.focusOverlay.onTapNormalized = { nx, ny ->
            val now = System.currentTimeMillis()
            if (now - lastTapMs < 280L) {
                lastTapMs = 0L
                flipCameraWithFeedback(binding.btnFlipCamera)
            } else {
                lastTapMs = now
                focusEngine.onTapFocus(nx, ny, latestFaces)
                val sx = if (mirrorEnabled) 1f - nx else nx
                val sy = if (flipVerticalEnabled) 1f - ny else ny
                cameraEngine.triggerTapFocus(sx, sy)
            }
        }

        binding.zoomWheel.onZoomChanged = { z -> applyZoom(z) }

        binding.seekFocusDist.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val norm = progress / 100f
                focusEngine.targetFocusDistance = norm
                binding.tvFocusDist.text = formatFocusDistanceLabel(norm)
                if (fromUser) pushTuning()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekAperture.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                focusEngine.apertureF = 1.2f + (progress / 100f) * (16.0f - 1.2f)
                binding.tvAperture.text = String.format("f/%.1f", focusEngine.apertureF)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.seekEv.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val range = cameraEngine.activeSensor?.aeCompRange ?: return
                val step = cameraEngine.activeSensor?.aeCompStep ?: 0.33f
                val t = progress / 100f
                currentEvIndex = (range.lower + t * (range.upper - range.lower)).roundToInt()
                binding.tvEvReadout.text = String.format("EV %+.1f", currentEvIndex * step)
                pushTuning()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.btnPeaking.setOnClickListener {
            focusPeakingEnabled = !focusPeakingEnabled
            binding.btnPeaking.setTextColor(
                ContextCompat.getColor(this, if (focusPeakingEnabled) R.color.saravi_amber else R.color.text_secondary)
            )
        }
    }

    private fun updateOpticalToggleVisuals() {
        binding.btnMirror.setTextColor(
            ContextCompat.getColor(this, if (mirrorEnabled) R.color.saravi_amber else R.color.text_secondary)
        )
        binding.btnFlipV.setTextColor(
            ContextCompat.getColor(this, if (flipVerticalEnabled) R.color.saravi_amber else R.color.text_secondary)
        )
        binding.btnFocusMode.text = "FOCUS:${focusEngine.focusPlaneMode.shortLabel}"
        binding.btnFocusMode.setTextColor(
            ContextCompat.getColor(
                this,
                if (focusEngine.focusPlaneMode == FocusPlaneMode.AUTO_SUBJECT) R.color.saravi_amber else R.color.saravi_teal
            )
        )
        binding.btnFpsToggle.text = if (prefer60Fps) "60FPS" else "30FPS"
        binding.btnFpsToggle.setTextColor(
            ContextCompat.getColor(this, if (prefer60Fps) R.color.saravi_teal else R.color.text_secondary)
        )
        binding.tvFocusDist.text = formatFocusDistanceLabel(focusEngine.targetFocusDistance)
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
        focusEngine.unlockAutoTracking()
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
                setTextColor(
                    ContextCompat.getColor(
                        context,
                        if (mode == currentMode) R.color.saravi_amber else R.color.text_secondary
                    )
                )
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
    }

    private fun rebuildStylePresets() {
        val row = binding.stylePresetRow
        row.removeAllViews()
        StylePreset.entries.forEach { preset ->
            val chip = TextView(this).apply {
                text = preset.label
                textSize = 10f
                setPadding(18, 10, 18, 10)
                setTextColor(
                    ContextCompat.getColor(
                        context,
                        if (preset == currentStylePreset) R.color.saravi_amber else R.color.text_primary
                    )
                )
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
                    binding.zoomWheel.visibility =
                        if (binding.zoomWheel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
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
            prefer60Fps = prefer60Fps,
            antiBanding50Hz = antiBanding50Hz,
            focusPlaneMode = focusEngine.focusPlaneMode,
            focusDistanceNorm = focusEngine.targetFocusDistance,
            lockAeAwb = isRecording && currentMode == CaptureMode.PRO
        )
    }

    private fun refreshGalleryThumbnail() {
        processingExecutor.execute {
            val latest = SaraviMediaStore.listRecentMedia(this, limit = 1).firstOrNull()
            val thumb = latest?.let { SaraviMediaStore.loadThumbnail(this, it, maxDim = 140) }
            runOnUiThread {
                if (thumb != null) {
                    binding.imgGalleryThumb.setImageBitmap(thumb)
                } else {
                    binding.imgGalleryThumb.setImageResource(R.drawable.ic_saravi_portrait)
                }
                binding.tvVideoPlayBadge.visibility = if (latest?.isVideo == true) View.VISIBLE else View.GONE
            }
        }
    }

    private fun playShutterFeedback() {
        try {
            actionSound.play(MediaActionSound.SHUTTER_CLICK)
        } catch (_: Throwable) {
        }
        binding.shutterFlashOverlay.visibility = View.VISIBLE
        uiHandler.postDelayed({ binding.shutterFlashOverlay.visibility = View.GONE }, 90L)
    }

    private fun triggerPhotoCapture() {
        val sensor = cameraEngine.activeSensor ?: run {
            Toast.makeText(this, "Camera initializing...", Toast.LENGTH_SHORT).show()
            return
        }
        durabilityGuard.refreshVitals()
        if (durabilityGuard.isStorageLow) {
            Toast.makeText(this, getString(R.string.low_storage_warning), Toast.LENGTH_SHORT).show()
        }
        if (!shutterBusy.compareAndSet(false, true)) return
        uiHandler.postDelayed({ shutterBusy.set(false) }, 3500L)

        val split = cameraEngine.lensCoordinator.splitZoom(sensor, currentUiZoom)
        val wantRetinaFlash = isFrontFacing && (flashMode == FlashMode.ON || flashMode == FlashMode.AUTO)

        val executeShot = {
            try {
                playShutterFeedback()
                val jpegOrientation = sensor.sensorOrientation % 360
                if (currentMode == CaptureMode.NIGHT) {
                    cameraEngine.captureNightBurstOrJpeg(jpegOrientation) { frames ->
                        processingExecutor.execute {
                            try {
                                val styleParams = MultiFrameEngine.StyleParams(
                                    tone = styleTone,
                                    color = styleColor,
                                    warmth = styleWarmth,
                                    isLogFlat = currentStylePreset.isLogFlat,
                                    isMonochrome = currentStylePreset.isMonochrome
                                )
                                val effMirror = (sensor.isFrontFacing && SaraviQuirks.activeProfile.mirrorSelfieOutputByDefault) xor mirrorEnabled
                                val bmp = MultiFrameEngine.fuseToBitmap(
                                    frames = frames,
                                    shaderZoom = split.shaderZoom,
                                    style = styleParams,
                                    rotationDegrees = if (sensor.isFrontFacing) (360 - sensor.sensorOrientation) % 360 else sensor.sensorOrientation,
                                    mirrorHorizontal = effMirror,
                                    flipVertical = flipVerticalEnabled,
                                    lowLightGain = maxOf(0.55f, lightSensorEngine.lowLightGain),
                                    isNightBoost = true,
                                    targetLongEdge = SaraviQuirks.activeProfile.target2KLongEdge
                                )
                                SaraviMediaStore.saveBitmapJpeg(this, bmp, if (sensor.isFrontFacing) "SARAVI_2K_NIGHT_S" else "SARAVI_2K_NIGHT")
                                bmp.recycle()
                                refreshGalleryThumbnail()
                                runOnUiThread {
                                    Toast.makeText(this, getString(R.string.saved_media), Toast.LENGTH_SHORT).show()
                                }
                            } catch (t: Throwable) {
                                runOnUiThread { Toast.makeText(this, "Night save failed: ${t.message}", Toast.LENGTH_SHORT).show() }
                            } finally {
                                shutterBusy.set(false)
                            }
                        }
                    }
                } else {
                    cameraEngine.captureFullResJpeg(jpegOrientation)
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

    private fun toggleRecording() {
        if (!isRecording) {
            if (useDirectBypass) {
                Toast.makeText(this, "Video recording requires GL pipeline", Toast.LENGTH_SHORT).show()
                return
            }
            durabilityGuard.refreshVitals()
            if (durabilityGuard.isStorageLow) {
                Toast.makeText(this, getString(R.string.low_storage_warning), Toast.LENGTH_SHORT).show()
            }
            try {
                actionSound.play(MediaActionSound.START_VIDEO_RECORDING)
            } catch (_: Throwable) {}
            focusEngine.startRecording()
            val reqFps = if (prefer60Fps) 60 else 30
            val started = videoRecorder.start(targetFps = reqFps)
            if (started != null) {
                val (surf, profile) = started
                glEngine.pace60FpsEncoder = prefer60Fps && (cameraEngine.activeSensor?.fps60Range == null)
                glEngine.attachEncoderSurface(surf, profile.width, profile.height)
                isRecording = true
                recordStartMs = System.currentTimeMillis()
                pushTuning()
                updateShutterVisual()
            } else {
                focusEngine.stopRecording()
                Toast.makeText(this, "Video encoder failed to start", Toast.LENGTH_SHORT).show()
            }
        } else {
            try {
                actionSound.play(MediaActionSound.STOP_VIDEO_RECORDING)
            } catch (_: Throwable) {}
            isRecording = false
            focusEngine.stopRecording()
            glEngine.attachEncoderSurface(null)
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
        val fpsTag = if (prefer60Fps) "60" else "30"
        binding.tvStatusBadge.text = String.format(
            "2K %sfps • %s %dmm (%.1fx) • %s",
            fpsTag, role, split.equivMm, split.uiZoom, activeGlTag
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
        val cx = vw / 2f
        val cy = vh / 2f
        val effMirror = sensor.isFrontFacing xor mirrorEnabled
        val sx = if (effMirror) -1f / ax else 1f / ax
        val sy = if (flipVerticalEnabled) -1f / ay else 1f / ay
        matrix.postScale(sx, sy, cx, cy)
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
                    val range = cameraEngine.activeSensor?.aeCompRange
                    if (range != null) {
                        currentEvIndex = (currentEvIndex + dir.toInt()).coerceIn(range.lower, range.upper)
                        pushTuning()
                    }
                }
                VolumeControlRole.SHUTTER -> {
                    if (currentMode == CaptureMode.VIDEO || currentMode == CaptureMode.CINEMATIC) toggleRecording()
                    else triggerPhotoCapture()
                }
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun showHardwareInspectorDialog() {
        val quirks = SaraviQuirks.activeProfile
        val sb = StringBuilder()
        sb.appendLine("Saravi v2.0.0 • ${quirks.profileName}")
        sb.appendLine("Optics: Canon EOS R5 II + EF-S 18-55mm IS STM")
        sb.appendLine("Pipeline: $activeGlTag / $activeStreamMode")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
        sb.appendLine("Safe HW ISP Zoom Cap: ${quirks.maxSafeHardwareZoom}x (GPU up to ${quirks.defaultMaxVirtualZoom}x)")
        sb.appendLine("Ambient Light: ${lightSensorEngine.statusSummary()}")
        sb.appendLine("Gyroscope Action Mode: ${if (actionStabilizer.hasGyroscope) "YES" else "NO"}")
        sb.appendLine("Video Target: ${videoRecorder.selectBestEncoderProfile(targetFps = if (prefer60Fps) 60 else 30).let { "${it.width}x${it.height} @ ${it.fps}fps (${it.bitrateBps / 1_000_000}Mbps)" }}")
        sb.appendLine("--- Durability Guard ---")
        sb.appendLine(durabilityGuard.buildHealthReport())
        sb.appendLine("--- Discovered Sensors ---")
        cameraEngine.discoveredSensors.forEach { s ->
            sb.appendLine("ID ${s.cameraId} [${s.role}] • ${s.hardwareLevelName}")
            sb.appendLine("  Max MP: ${String.format("%.1f", s.maxMegapixels)} MP | HiRes: ${s.highResJpegSize ?: "none"}")
            sb.appendLine("  Preview: ${s.bestPreviewSize} | 60fps: ${s.fps60Range ?: "paced"} | MinFocus: ${s.minFocusDistance}")
            sb.appendLine("  RAW HW Zoom: ${String.format("%.1f", s.maxHardwareZoom)}x (Capped to ${quirks.maxSafeHardwareZoom}x)")
            sb.appendLine("  RAW:${s.supportsRaw} EIS:${s.supportsEis} OIS:${s.supportsOis} Manual:${s.supportsManualSensor}")
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.inspector_title)
            .setMessage(sb.toString())
            .setPositiveButton("OK", null)
            .show()
    }

    override fun onCameraOpened(sensor: CameraSensorProfile, streamMode: String) {
        activeStreamMode = streamMode
        durabilityGuard.markFrameAlive()
        runOnUiThread {
            binding.btnHiRes.text = if (useHighResRaw50Mp && sensor.highResJpegSize != null) {
                "${sensor.maxMegapixels.roundToInt()}MP"
            } else "2K NR"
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

    override fun onRawJpegCaptured(bytes: ByteArray, sensor: CameraSensorProfile) {
        val split = cameraEngine.lensCoordinator.splitZoom(sensor, currentUiZoom)
        val rawDirect = useHighResRaw50Mp && sensor.highResJpegSize != null &&
            currentMode == CaptureMode.PHOTO && split.shaderZoom <= 1.05f &&
            !mirrorEnabled && !flipVerticalEnabled
        val wantsBokeh = currentMode == CaptureMode.PORTRAIT ||
            currentMode == CaptureMode.CINEMATIC ||
            focusEngine.focusPlaneMode != FocusPlaneMode.AUTO_SUBJECT
        val bokeh = if (wantsBokeh) focusEngine.bokehStrength else 0f
        val styleParams = MultiFrameEngine.StyleParams(
            tone = styleTone,
            color = styleColor,
            warmth = styleWarmth,
            isLogFlat = currentStylePreset.isLogFlat,
            isMonochrome = currentStylePreset.isMonochrome
        )
        val effMirror = (sensor.isFrontFacing && SaraviQuirks.activeProfile.mirrorSelfieOutputByDefault) xor mirrorEnabled
        processingExecutor.execute {
            try {
                if (rawDirect) {
                    SaraviMediaStore.saveRawJpegBytes(
                        this,
                        bytes,
                        prefix = if (sensor.isFrontFacing) "SARAVI_SELFIE_HI" else "SARAVI_REAR_50MP"
                    )
                } else {
                    val bmp = MultiFrameEngine.enhanceJpegTo2K(
                        jpegBytes = bytes,
                        targetLongEdge = SaraviQuirks.activeProfile.target2KLongEdge,
                        shaderZoom = split.shaderZoom,
                        denoiseStrength = denoiseStrength,
                        style = styleParams,
                        mirrorHorizontal = effMirror,
                        flipVertical = flipVerticalEnabled,
                        lowLightGain = lightSensorEngine.lowLightGain,
                        bokehStrength = if (durabilityGuard.isThermalThrottled) bokeh * 0.5f else bokeh,
                        focusPlaneMode = focusEngine.focusPlaneMode,
                        focusDistance = focusEngine.currentFocusDistance,
                        focusX = focusEngine.currentX,
                        focusY = focusEngine.currentY
                    )
                    SaraviMediaStore.saveBitmapJpeg(
                        this,
                        bmp,
                        prefix = if (sensor.isFrontFacing) "SARAVI_2K_SELFIE" else "SARAVI_2K_REAR"
                    )
                    bmp.recycle()
                }
                refreshGalleryThumbnail()
                runOnUiThread {
                    Toast.makeText(this, getString(R.string.saved_media), Toast.LENGTH_SHORT).show()
                }
            } catch (t: Throwable) {
                try {
                    SaraviMediaStore.saveRawJpegBytes(this, bytes, "SARAVI_RAW")
                    refreshGalleryThumbnail()
                    runOnUiThread { Toast.makeText(this, "Saved raw (${t.message})", Toast.LENGTH_SHORT).show() }
                } catch (_: Throwable) {
                    runOnUiThread { Toast.makeText(this, "Save failed: ${t.message}", Toast.LENGTH_LONG).show() }
                }
            } finally {
                shutterBusy.set(false)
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
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permLauncher.launch(missing.toTypedArray())
        }
    }
}
