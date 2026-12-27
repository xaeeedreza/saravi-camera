package com.saravi.camera.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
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
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), SaraviCameraEngine.Listener {

    private enum class VolumeControlRole(val label: String) {
        ZOOM("VOL\nZOOM"),
        APERTURE("VOL\nf/STOP"),
        EV("VOL\nEV"),
        SHUTTER("VOL\nSHOT")
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraEngine: SaraviCameraEngine
    private val glEngine = SaraviGlEngine()
    private val focusEngine = CinematicFocusEngine()
    private lateinit var actionStabilizer: ActionStabilizer
    private lateinit var videoRecorder: SaraviVideoRecorder
    private lateinit var bridgeServer: SaraviBridgeServer
    private val processingExecutor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())

    private var isFrontFacing = false
    private var currentMode = CaptureMode.PHOTO
    private var flashMode = FlashMode.OFF
    private var useHighRes50Mp = false
    private var actionModeEnabled = false
    private var focusPeakingEnabled = false
    private var isRecording = false
    private var recordStartMs = 0L

    private var currentUiZoom = 1.0f
    private var currentEvIndex = 0
    private var currentStylePreset = StylePreset.STANDARD
    private var styleTone = 0.0f
    private var styleColor = 0.0f
    private var styleWarmth = 0.0f
    private var volumeRole = VolumeControlRole.ZOOM

    private var latestFaces: List<SaraviCameraEngine.NormalizedFace> = emptyList()
    private var surfaceReady = false

    private val renderSyncRunnable = object : Runnable {
        override fun run() {
            focusEngine.tickSmoothing()
            val activeSensor = cameraEngine.activeSensor
            val split = activeSensor?.let {
                cameraEngine.lensCoordinator.splitZoom(it, currentUiZoom)
            }
            val bokeh = if (currentMode == CaptureMode.CINEMATIC || currentMode == CaptureMode.PORTRAIT) {
                focusEngine.bokehStrength
            } else 0f
            val portraitLight = if (currentMode == CaptureMode.PORTRAIT) 0.85f else 0f

            glEngine.renderState = SaraviGlEngine.RenderState(
                shaderZoom = split?.shaderZoom ?: 1.0f,
                stabOffsetX = if (actionModeEnabled) actionStabilizer.offsetX else 0f,
                stabOffsetY = if (actionModeEnabled) actionStabilizer.offsetY else 0f,
                actionCrop = if (actionModeEnabled) 1f + SaraviQuirks.activeProfile.cropStabilizationMargin else 1f,
                mirrorX = isFrontFacing,
                styleTone = styleTone,
                styleColor = styleColor,
                styleWarmth = styleWarmth,
                isLogFlat = currentStylePreset.isLogFlat,
                isMono = currentStylePreset.isMonochrome,
                bokehStrength = bokeh,
                focusX = focusEngine.currentX,
                focusY = focusEngine.currentY,
                focusRadiusX = focusEngine.radiusX,
                focusRadiusY = focusEngine.radiusY,
                portraitLight = portraitLight,
                focusPeaking = focusPeakingEnabled && currentMode == CaptureMode.PRO
            )

            if (isRecording) {
                val sec = ((System.currentTimeMillis() - recordStartMs) / 1000L).coerceAtLeast(0L)
                val mm = sec / 60L
                val ss = sec % 60L
                val vu = (videoRecorder.lastAudioLevel * 100).roundToInt()
                val lensTag = if (isFrontFacing) "SELFIE" else "REAR"
                binding.tvStatusBadge.text = String.format("REC %02d:%02d • %s %.1fx • MIC %d%%", mm, ss, lensTag, currentUiZoom, vu)
            }
            uiHandler.postDelayed(this, 33L)
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted[Manifest.permission.CAMERA] == true) {
            if (surfaceReady) openActiveCamera()
        } else {
            Toast.makeText(this, getString(R.string.permission_needed), Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        cameraEngine = SaraviCameraEngine(this).also { it.listener = this }
        actionStabilizer = ActionStabilizer(this)
        videoRecorder = SaraviVideoRecorder(this)
        bridgeServer = SaraviBridgeServer(cameraEngine.yuvRingBuffer, port = 8765)

        setupUiControls()
        setupViewfinderSurface()
        rebuildModeCarousel()
        rebuildStylePresets()
        rebuildZoomPills()
        updateShutterVisual()
        ensurePermissions()
    }

    override fun onResume() {
        super.onResume()
        actionStabilizer.start()
        uiHandler.post(renderSyncRunnable)
        if (surfaceReady && hasCameraPermission()) {
            openActiveCamera()
        }
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(renderSyncRunnable)
        if (isRecording) toggleRecording()
        actionStabilizer.stop()
        cameraEngine.close()
    }

    override fun onDestroy() {
        super.onDestroy()
        bridgeServer.stop()
        cameraEngine.shutdown()
        glEngine.release()
        processingExecutor.shutdown()
    }

    private fun setupViewfinderSurface() {
        binding.viewfinderSurface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                glEngine.attachPreviewSurface(
                    holder.surface,
                    binding.viewfinderSurface.width,
                    binding.viewfinderSurface.height
                ) {
                    runOnUiThread {
                        if (hasCameraPermission()) openActiveCamera()
                    }
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                glEngine.updatePreviewSize(width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                cameraEngine.close()
            }
        })
    }

    private fun setupUiControls() {
        binding.btnFlash.setOnClickListener {
            flashMode = when (flashMode) {
                FlashMode.OFF -> FlashMode.AUTO
                FlashMode.AUTO -> FlashMode.ON
                FlashMode.ON -> if (!isFrontFacing) FlashMode.TORCH else FlashMode.OFF
                FlashMode.TORCH -> FlashMode.OFF
            }
            binding.btnFlash.text = "FLASH: ${flashMode.name}"
            pushTuning()
        }

        binding.btnHiRes.setOnClickListener {
            useHighRes50Mp = !useHighRes50Mp
            val mpLabel = cameraEngine.activeSensor?.let {
                if (useHighRes50Mp && it.highResJpegSize != null) "${it.maxMegapixels.roundToInt()}MP"
                else "HDR YUV"
            } ?: if (useHighRes50Mp) "HI-RES" else "HDR YUV"
            binding.btnHiRes.text = mpLabel
            openActiveCamera()
        }

        binding.btnAction.setOnClickListener {
            actionModeEnabled = !actionModeEnabled
            actionStabilizer.enabled = actionModeEnabled
            binding.btnAction.setTextColor(
                ContextCompat.getColor(this, if (actionModeEnabled) R.color.saravi_amber else R.color.text_secondary)
            )
            pushTuning()
        }

        binding.btnStyles.setOnClickListener {
            binding.stylePanel.visibility = if (binding.stylePanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        binding.btnResetStyle.setOnClickListener {
            applyStylePreset(StylePreset.STANDARD)
        }

        binding.stylePad.onChanged = { tone, color ->
            styleTone = tone
            styleColor = color
        }

        binding.btnProbe.setOnClickListener { showHardwareInspectorDialog() }

        binding.btnBridge.setOnClickListener {
            if (bridgeServer.isRunning) {
                bridgeServer.stop()
                cameraEngine.bridgeStreamingEnabled = false
                binding.btnBridge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                Toast.makeText(this, "PC Bridge OFF", Toast.LENGTH_SHORT).show()
            } else {
                cameraEngine.bridgeStreamingEnabled = true
                bridgeServer.start()
                binding.btnBridge.setTextColor(ContextCompat.getColor(this, R.color.saravi_teal))
                openActiveCamera()
                Toast.makeText(this, "PC Bridge ON: :8765/stream", Toast.LENGTH_LONG).show()
            }
        }

        binding.btnFlipCamera.setOnClickListener {
            if (isRecording) return@setOnClickListener
            isFrontFacing = !isFrontFacing
            currentUiZoom = 1.0f
            focusEngine.unlockAutoTracking()
            if (isFrontFacing && flashMode == FlashMode.TORCH) {
                flashMode = FlashMode.AUTO
                binding.btnFlash.text = "FLASH: AUTO"
            }
            rebuildZoomPills()
            openActiveCamera()
        }

        binding.btnVolMode.setOnClickListener {
            val values = VolumeControlRole.entries
            volumeRole = values[(volumeRole.ordinal + 1) % values.size]
            binding.btnVolMode.text = volumeRole.label
        }

        binding.btnShutter.setOnClickListener {
            when (currentMode) {
                CaptureMode.VIDEO, CaptureMode.CINEMATIC -> toggleRecording()
                else -> triggerPhotoCapture()
            }
        }

        binding.focusOverlay.onTapNormalized = { nx, ny ->
            focusEngine.onTapFocus(nx, ny, latestFaces)
            cameraEngine.triggerTapFocus(nx, ny)
        }

        binding.zoomWheel.onZoomChanged = { z ->
            applyZoom(z)
        }

        binding.seekAperture.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                focusEngine.apertureF = 1.4f + (progress / 100f) * (16.0f - 1.4f)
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
                setPadding(24, 10, 24, 10)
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
                    openActiveCamera()
                }
            }
            row.addView(tv)
        }
        updateModePanels()
    }

    private fun updateModePanels() {
        binding.apertureBar.visibility =
            if (currentMode == CaptureMode.CINEMATIC || currentMode == CaptureMode.PORTRAIT) View.VISIBLE else View.GONE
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
        binding.stylePad.tone = styleTone
        binding.stylePad.colorIntensity = styleColor
        rebuildStylePresets()
        pushTuning()
    }

    private fun rebuildZoomPills() {
        val container = binding.zoomPills
        container.removeAllViews()
        val steps = cameraEngine.lensCoordinator.getZoomSteps(isFrontFacing)
        binding.zoomWheel.minZoom = steps.first()
        binding.zoomWheel.maxZoom = SaraviQuirks.activeProfile.defaultMaxVirtualZoom
        binding.zoomWheel.currentZoom = currentUiZoom

        steps.forEach { step ->
            val tv = TextView(this).apply {
                text = if (step == 0.5f) "0.5x" else "${step.toInt()}x"
                textSize = 11f
                setPadding(20, 10, 20, 10)
                val selected = kotlin.math.abs(currentUiZoom - step) < 0.25f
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
            openActiveCamera()
        } else {
            pushTuning()
            updateStatusBadge()
        }
    }

    private fun openActiveCamera() {
        val st = glEngine.cameraSurfaceTexture ?: return
        val sensor = cameraEngine.lensCoordinator.resolveSensorForZoom(isFrontFacing, currentUiZoom) ?: return
        val split = cameraEngine.lensCoordinator.splitZoom(sensor, currentUiZoom)
        val tuning = buildCurrentTuning(split.hardwareZoom)
        cameraEngine.openSensor(sensor, st, tuning, useHighResJpeg = useHighRes50Mp)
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
            lockAeAwb = isRecording && currentMode == CaptureMode.PRO
        )
    }

    private fun triggerPhotoCapture() {
        val sensor = cameraEngine.activeSensor ?: return
        val split = cameraEngine.lensCoordinator.splitZoom(sensor, currentUiZoom)
        val wantRetinaFlash = isFrontFacing && (flashMode == FlashMode.ON || flashMode == FlashMode.AUTO)

        val executeShot = {
            if (useHighRes50Mp && sensor.highResJpegSize != null && currentMode == CaptureMode.PHOTO && split.shaderZoom <= 1.05f) {
                cameraEngine.captureFullResJpeg(sensor.sensorOrientation)
            } else {
                val burstOffsets = when (currentMode) {
                    CaptureMode.NIGHT -> intArrayOf(-2, 0, 1, 2)
                    CaptureMode.PHOTO, CaptureMode.PORTRAIT -> intArrayOf(-1, 0, 1)
                    else -> intArrayOf(0)
                }
                cameraEngine.captureEvBurst(burstOffsets) { frames ->
                    if (frames.isEmpty()) return@captureEvBurst
                    val styleParams = MultiFrameEngine.StyleParams(
                        tone = styleTone,
                        color = styleColor,
                        warmth = styleWarmth,
                        isLogFlat = currentStylePreset.isLogFlat,
                        isMonochrome = currentStylePreset.isMonochrome
                    )
                    processingExecutor.execute {
                        val bmp = MultiFrameEngine.fuseToBitmap(
                            frames = frames,
                            shaderZoom = split.shaderZoom,
                            style = styleParams,
                            rotationDegrees = if (sensor.isFrontFacing) (360 - sensor.sensorOrientation) % 360 else sensor.sensorOrientation,
                            mirrorHorizontal = sensor.isFrontFacing && SaraviQuirks.activeProfile.mirrorSelfieOutputByDefault,
                            isNightBoost = currentMode == CaptureMode.NIGHT
                        )
                        SaraviMediaStore.saveBitmapJpeg(
                            this,
                            bmp,
                            prefix = if (sensor.isFrontFacing) "SARAVI_SELFIE" else "SARAVI_REAR"
                        )
                        bmp.recycle()
                        runOnUiThread {
                            Toast.makeText(this, getString(R.string.saved_media), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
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
        val sensor = cameraEngine.activeSensor ?: return
        if (!isRecording) {
            val videoW = sensor.bestVideoSize.height.coerceAtLeast(720)
            val videoH = sensor.bestVideoSize.width.coerceAtLeast(1280)
            focusEngine.startRecording()
            val surf = videoRecorder.start(videoW, videoH)
            if (surf != null) {
                glEngine.attachEncoderSurface(surf, videoW, videoH)
                isRecording = true
                recordStartMs = System.currentTimeMillis()
                pushTuning()
                updateShutterVisual()
            }
        } else {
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
        binding.tvStatusBadge.text = String.format(
            "SARAVI • %s %.1fx • %dmm • %s",
            role, split.uiZoom, split.equivMm, s.hardwareLevelName
        )
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val dir = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1f else -1f
            when (volumeRole) {
                VolumeControlRole.ZOOM -> applyZoom(currentUiZoom + dir * 0.4f)
                VolumeControlRole.APERTURE -> {
                    focusEngine.apertureF = (focusEngine.apertureF - dir * 0.6f).coerceIn(1.4f, 16.0f)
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
        sb.appendLine("Profile: ${quirks.profileName}")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
        sb.appendLine("Gyroscope Action Mode: ${if (actionStabilizer.hasGyroscope) "YES" else "NO"}")
        sb.appendLine("Target Video Bitrate: ${quirks.targetVideoBitrateBps / 1_000_000} Mbps")
        sb.appendLine("--------------------------------")
        cameraEngine.discoveredSensors.forEach { s ->
            sb.appendLine("ID ${s.cameraId} [${s.role}] • ${s.hardwareLevelName}")
            sb.appendLine("  Max MP: ${String.format("%.1f", s.maxMegapixels)} MP | HiRes: ${s.highResJpegSize ?: "none"}")
            sb.appendLine("  YUV Burst: ${s.bestYuvBurstSize} | Video: ${s.bestVideoSize}")
            sb.appendLine("  HW Zoom: ${String.format("%.1f", s.maxHardwareZoom)}x (Virtual 10x GPU)")
            sb.appendLine("  RAW:${s.supportsRaw} EIS:${s.supportsEis} OIS:${s.supportsOis} Manual:${s.supportsManualSensor}")
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.inspector_title)
            .setMessage(sb.toString())
            .setPositiveButton("OK", null)
            .show()
    }

    override fun onCameraOpened(sensor: CameraSensorProfile) {
        runOnUiThread {
            binding.btnHiRes.text = if (useHighRes50Mp && sensor.highResJpegSize != null) {
                "${sensor.maxMegapixels.roundToInt()}MP"
            } else "HDR YUV"
            updateStatusBadge()
        }
    }

    override fun onFacesDetected(faces: List<SaraviCameraEngine.NormalizedFace>) {
        latestFaces = faces
        focusEngine.updateFaces(faces)
        binding.focusOverlay.faces = faces
        binding.focusOverlay.activeFaceIndex = focusEngine.activeFaceIndex
    }

    override fun onRawJpegCaptured(bytes: ByteArray, sensor: CameraSensorProfile) {
        processingExecutor.execute {
            SaraviMediaStore.saveRawJpegBytes(
                this,
                bytes,
                prefix = if (sensor.isFrontFacing) "SARAVI_SELFIE_HI" else "SARAVI_REAR_50MP"
            )
            runOnUiThread {
                Toast.makeText(this, getString(R.string.saved_media), Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onError(message: String) {
        runOnUiThread {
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
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permLauncher.launch(missing.toTypedArray())
        }
    }
}
