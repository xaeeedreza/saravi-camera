package com.saravi.camera.graphics

import android.graphics.SurfaceTexture
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Saravi v3.0.0 ARM Mali-G57 / Helio G99 Hardened EGL14 Engine:
 *  - ROOT FIX: COMPLETELY REMOVES eglCreatePbufferSurface!
 *    Window surface (EGL_WINDOW_BIT) is created & made current FIRST, THEN shaders/textures compile!
 *  - Adds GL_TEXTURE1 AI person segmentation matte upload (ML Kit Selfie Segmentation).
 *  - Strictly monotonic encoder presentation timestamps so MediaMuxer never drops frames.
 *  - Supports ES3+recordable -> ES3 -> ES2+recordable -> ES2 fallback chain.
 */
class SaraviGlEngine {

    data class RenderState(
        val aspectScaleX: Float = 1.0f,
        val aspectScaleY: Float = 1.0f,
        val shaderZoom: Float = 1.0f,
        val denoiseStrength: Float = 0.72f,
        val lowLightGain: Float = 0.12f,
        val opticalTime: Float = 0.0f,
        val stabOffsetX: Float = 0.0f,
        val stabOffsetY: Float = 0.0f,
        val actionCrop: Float = 1.0f,
        val mirrorX: Boolean = false,
        val flipY: Boolean = false,
        val styleTone: Float = 0.0f,
        val styleColor: Float = 0.0f,
        val styleWarmth: Float = 0.0f,
        val isLogFlat: Boolean = false,
        val isMono: Boolean = false,
        val bokehStrength: Float = 0.0f,
        val focusPlaneMode: Float = 0.0f,
        val focusDistance: Float = 0.35f,
        val focusX: Float = 0.5f,
        val focusY: Float = 0.45f,
        val focusRadiusX: Float = 0.24f,
        val focusRadiusY: Float = 0.30f,
        val tapColorR: Float = 0.5f,
        val tapColorG: Float = 0.5f,
        val tapColorB: Float = 0.5f,
        val tapTolerance: Float = 0.16f,
        val claheBoost: Float = 0.35f,
        val sharpBoost: Float = 0.36f,
        val portraitLight: Float = 0.0f,
        val focusPeaking: Boolean = false,
        val zebraEnabled: Boolean = false
    )

    private val glThread = HandlerThread("SaraviGlEngine", Process.THREAD_PRIORITY_URGENT_DISPLAY).also { it.start() }
    private val glHandler = Handler(glThread.looper)
    private val initialized = AtomicBoolean(false)

    @Volatile
    var activeGlVersion: Int = 0
        private set

    @Volatile
    var isUsingDirectBypass: Boolean = false
        private set

    @Volatile
    var isFullShaderActive: Boolean = false
        private set

    @Volatile
    var isBlurFboActive: Boolean = false
        private set

    @Volatile
    var shaderDiagnostic: String = "UNINIT"
        private set

    @Volatile
    var lastInitDiagnostic: String = "UNINIT"
        private set

    @Volatile
    var liveFps: Int = 0
        private set

    @Volatile
    var lastGpuMs: Float = 0f
        private set

    @Volatile
    var activeShaderTier: String = "1T"
        private set

    private var fpsWindowStartMs = 0L
    private var fpsWindowFrames = 0
    private var fastProgram = 0
    private var fullProgram = 0
    private var fastLocs: ProgramLocs? = null
    private var fullLocs: ProgramLocs? = null
    private var currentBoundEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var smoothGpuMs = 18.0f

    private class ProgramLocs(prog: Int) {
        val aPosition = GLES20.glGetAttribLocation(prog, "aPosition")
        val aTexCoord = GLES20.glGetAttribLocation(prog, "aTexCoord")
        val uStMatrix = GLES20.glGetUniformLocation(prog, "uStMatrix")
        val uAspectScale = GLES20.glGetUniformLocation(prog, "uAspectScale")
        val uShaderZoom = GLES20.glGetUniformLocation(prog, "uShaderZoom")
        val uStabOffset = GLES20.glGetUniformLocation(prog, "uStabOffset")
        val uActionCrop = GLES20.glGetUniformLocation(prog, "uActionCrop")
        val uMirrorX = GLES20.glGetUniformLocation(prog, "uMirrorX")
        val uFlipY = GLES20.glGetUniformLocation(prog, "uFlipY")
        val uCameraTex = GLES20.glGetUniformLocation(prog, "uCameraTex")
        val uMaskTex = GLES20.glGetUniformLocation(prog, "uMaskTex")
        val uBlurTex = GLES20.glGetUniformLocation(prog, "uBlurTex")
        val uBlurMidTex = GLES20.glGetUniformLocation(prog, "uBlurMidTex")
        val uTexelBlur = GLES20.glGetUniformLocation(prog, "uTexelBlur")
        val uOpticalParams = GLES20.glGetUniformLocation(prog, "uOpticalParams")
        val uStyleParams = GLES20.glGetUniformLocation(prog, "uStyleParams")
        val uFocusConfig = GLES20.glGetUniformLocation(prog, "uFocusConfig")
        val uFocusGeom = GLES20.glGetUniformLocation(prog, "uFocusGeom")
        val uTapColorData = GLES20.glGetUniformLocation(prog, "uTapColorData")
        val uEnhanceFlags = GLES20.glGetUniformLocation(prog, "uEnhanceFlags")
    }

    @Volatile
    var onFrameRendered: (() -> Unit)? = null

    @Volatile
    var pace60FpsEncoder: Boolean = false

    @Volatile
    var timeLapseFactor: Int = 1

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewWindowSurface: Surface? = null

    private var encoderWidth = 1080
    private var encoderHeight = 1920
    private var previewWidth = 1080
    private var previewHeight = 1920
    private var lastEncoderPtsNs = 0L
    private var encoderStartNs = 0L
    private var encoderFrameCounter = 0L

    private var program = 0
    private var oesTextureId = 0
    private var maskTextureId = 0

    // Arm Dual-Kawase Pyramid Blur resources (L1=1/4 midBlur, L2=1/8, L3=1/16, Up L3->L2 deepBlur)
    private var blurCopyProgram = 0
    private var kawaseDownProgram = 0
    private var kawaseUpProgram = 0
    private var fboL1 = 0
    private var fboL2 = 0
    private var fboL3 = 0
    private var texL1 = 0
    private var texL2 = 0
    private var texL3 = 0
    private var l1W = 0; private var l1H = 0
    private var l2W = 0; private var l2H = 0
    private var l3W = 0; private var l3H = 0
    private var blurFboReady = false
    private var bcPosLoc = -1
    private var bcTexLoc = -1
    private var bcStMatLoc = -1
    private var bcAspectLoc = -1
    private var bcZoomLoc = -1
    private var bcStabLoc = -1
    private var bcActionLoc = -1
    private var bcMirrorLoc = -1
    private var bcFlipLoc = -1
    private var bcCamTexLoc = -1
    private var kdPosLoc = -1
    private var kdTexLoc = -1
    private var kdSrcTexLoc = -1
    private var kdHalfPxLoc = -1
    private var kuPosLoc = -1
    private var kuTexLoc = -1
    private var kuSrcTexLoc = -1
    private var kuHalfPxLoc = -1
    @Volatile
    private var hasAiMask = false
    private var maskBuffer: ByteBuffer? = null
    private var maskWidth = 0
    private var maskHeight = 0
    @Volatile
    private var maskDirty = false
    private val maskLock = Any()

    var cameraSurfaceTexture: SurfaceTexture? = null
        private set

    private val stMatrix = FloatArray(16)
    @Volatile
    var renderState: RenderState = RenderState()

    private val quadVertices: FloatBuffer = ByteBuffer.allocateDirect(QUAD_COORDS.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(QUAD_COORDS); position(0)
        }
    private val quadTexCoords: FloatBuffer = ByteBuffer.allocateDirect(TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(TEX_COORDS); position(0)
        }

    // Uniform / attribute handles (packed vec4 FS uniforms: 7 vec4 + 4 samplers = 11 <= ES2 min 16!)
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var uStMatrixLoc = -1
    private var uAspectScaleLoc = -1
    private var uShaderZoomLoc = -1
    private var uStabOffsetLoc = -1
    private var uActionCropLoc = -1
    private var uMirrorXLoc = -1
    private var uFlipYLoc = -1
    private var uCameraTexLoc = -1
    private var uMaskTexLoc = -1
    private var uBlurTexLoc = -1
    private var uBlurMidTexLoc = -1
    private var uTexelBlurLoc = -1
    private var uOpticalParamsLoc = -1
    private var uStyleParamsLoc = -1
    private var uFocusConfigLoc = -1
    private var uFocusGeomLoc = -1
    private var uTapColorDataLoc = -1
    private var uEnhanceFlagsLoc = -1

    fun updateAiMask(bytes: ByteArray, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || bytes.size < width * height) return
        val count = width * height
        synchronized(maskLock) {
            val needBytes = count * 4
            if (maskBuffer == null || maskWidth != width || maskHeight != height || (maskBuffer?.capacity() ?: 0) < needBytes) {
                maskBuffer = ByteBuffer.allocateDirect(needBytes)
                maskWidth = width
                maskHeight = height
            }
            maskBuffer?.let { bb ->
                bb.clear()
                for (i in 0 until count) {
                    val m = bytes[i]
                    bb.put(m)
                    bb.put(m)
                    bb.put(m)
                    bb.put(0xFF.toByte())
                }
                bb.position(0)
            }
            hasAiMask = true
            maskDirty = true
        }
    }

    fun clearAiMask() {
        hasAiMask = false
    }

    fun attachPreviewSurface(
        viewSurfaceTexture: SurfaceTexture,
        width: Int,
        height: Int,
        onReady: (SurfaceTexture, Int) -> Unit,
        onFallbackDirectSurface: (String) -> Unit
    ) {
        glHandler.post {
            previewWidth = width.coerceAtLeast(1)
            previewHeight = height.coerceAtLeast(1)
            try {
                if (!initialized.get()) {
                    val attempts = listOf(
                        Triple(3, true, "ES3+REC"),
                        Triple(3, false, "ES3"),
                        Triple(2, true, "ES2+REC"),
                        Triple(2, false, "ES2")
                    )
                    val errors = mutableListOf<String>()
                    var success = false
                    var chosenVer = 0
                    for ((ver, wantRec, tag) in attempts) {
                        // Create a FRESH Surface per retry so Mali BufferQueue never inherits a tainted ANativeWindow!
                        val winSurf = Surface(viewSurfaceTexture)
                        previewWindowSurface = winSurf
                        if (tryInitWindowGl(winSurf, useEs3 = (ver == 3), includeRecordable = wantRec, tag = tag)) {
                            chosenVer = ver
                            success = true
                            lastInitDiagnostic = "$shaderDiagnostic | KAWASE:${if (blurFboReady) "${l1W}x${l1H}->${l3W}x${l3H}" else "OFF"}"
                            Log.i(TAG, "EGL window init succeeded: $lastInitDiagnostic")
                            break
                        }
                        errors.add(lastInitDiagnostic)
                        Log.w(TAG, "EGL window init attempt $tag failed ($lastInitDiagnostic), trying next...")
                        destroyEglObjects(keepWindowSurface = false)
                    }
                    if (!success) {
                        lastInitDiagnostic = errors.joinToString(" | ").ifBlank { "All window EGL attempts failed" }
                        isUsingDirectBypass = true
                        activeGlVersion = 0
                        onFallbackDirectSurface(lastInitDiagnostic)
                        return@post
                    }
                    activeGlVersion = chosenVer
                    isUsingDirectBypass = false
                    initialized.set(true)
                    cameraSurfaceTexture?.let { onReady(it, activeGlVersion) }
                    return@post
                }

                // Already initialized: rebind new preview window surface cleanly
                if (previewEglSurface !== EGL14.EGL_NO_SURFACE) {
                    try { EGL14.eglDestroySurface(eglDisplay, previewEglSurface) } catch (_: Throwable) {}
                    previewEglSurface = EGL14.EGL_NO_SURFACE
                }
                previewWindowSurface?.release()
                val winSurf = Surface(viewSurfaceTexture)
                previewWindowSurface = winSurf

                val attribs = intArrayOf(EGL14.EGL_NONE)
                previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, winSurf, attribs, 0)
                if (previewEglSurface === EGL14.EGL_NO_SURFACE) {
                    throw RuntimeException("eglCreateWindowSurface failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                }
                if (!EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) {
                    throw RuntimeException("eglMakeCurrent failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                }
                currentBoundEglSurface = previewEglSurface
                isUsingDirectBypass = false
                cameraSurfaceTexture?.let { onReady(it, activeGlVersion) }
            } catch (t: Throwable) {
                Log.e(TAG, "attachPreviewSurface failed: ${t.message}", t)
                destroyEglObjects(keepWindowSurface = false)
                initialized.set(false)
                isUsingDirectBypass = true
                activeGlVersion = 0
                onFallbackDirectSurface(t.message ?: "EGL window init error")
            }
        }
    }

    private fun tryInitWindowGl(winSurf: Surface, useEs3: Boolean, includeRecordable: Boolean, tag: String): Boolean {
        return try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay === EGL14.EGL_NO_DISPLAY) {
                lastInitDiagnostic = "$tag:noDisplay"
                return false
            }
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                lastInitDiagnostic = "$tag:eglInit(0x${Integer.toHexString(EGL14.eglGetError())})"
                return false
            }

            val renderableFlag = if (useEs3) EGL_OPENGL_ES3_BIT else EGL14.EGL_OPENGL_ES2_BIT
            eglConfig = chooseWindowConfig(renderableFlag, includeRecordable) ?: run {
                lastInitDiagnostic = "$tag:noConfig"
                return false
            }

            val ctxVersion = if (useEs3) 3 else 2
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, ctxVersion, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext === EGL14.EGL_NO_CONTEXT) {
                lastInitDiagnostic = "$tag:noCtx(0x${Integer.toHexString(EGL14.eglGetError())})"
                return false
            }

            val winAttribs = intArrayOf(EGL14.EGL_NONE)
            previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, winSurf, winAttribs, 0)
            if (previewEglSurface === EGL14.EGL_NO_SURFACE) {
                lastInitDiagnostic = "$tag:noWinSurf(0x${Integer.toHexString(EGL14.eglGetError())})"
                return false
            }

            if (!EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) {
                lastInitDiagnostic = "$tag:makeCurrent(0x${Integer.toHexString(EGL14.eglGetError())})"
                return false
            }

            val vsSrc = if (useEs3) SaraviShaders.VERTEX_SHADER_ES3 else SaraviShaders.VERTEX_SHADER_ES2
            val fastFs = if (useEs3) SaraviShaders.FAST_1TAP_FRAGMENT_ES3 else SaraviShaders.FAST_1TAP_FRAGMENT_ES2
            val fullFs = if (useEs3) SaraviShaders.FRAGMENT_SHADER_ES3 else SaraviShaders.FRAGMENT_SHADER_ES2
            fastProgram = linkProgram(vsSrc, fastFs)
            if (initProgram(vsSrc, fullFs)) {
                fullProgram = program
                fullLocs = ProgramLocs(fullProgram)
                if (fastProgram != 0) fastLocs = ProgramLocs(fastProgram)
                isFullShaderActive = true
                shaderDiagnostic = "1T+5T:$tag"
            } else if (fastProgram != 0) {
                program = fastProgram
                fastLocs = ProgramLocs(fastProgram)
                fullProgram = 0
                fullLocs = null
                isFullShaderActive = true
                shaderDiagnostic = "1T:$tag"
            } else {
                val fullErr = lastInitDiagnostic
                if (!useEs3 && initProgram(SaraviShaders.PASSTHROUGH_VERTEX_ES2, SaraviShaders.PASSTHROUGH_FRAGMENT_ES2)) {
                    isFullShaderActive = false
                    shaderDiagnostic = "PASSTHROUGH:$tag($fullErr)"
                    Log.w(TAG, "Using minimal ES2 passthrough shader after full shader compile/link failed ($fullErr)")
                } else {
                    isFullShaderActive = false
                    shaderDiagnostic = "$tag:shader($fullErr)"
                    lastInitDiagnostic = shaderDiagnostic
                    return false
                }
            }
            currentBoundEglSurface = previewEglSurface
            try { EGL14.eglSwapInterval(eglDisplay, 0) } catch (_: Throwable) {}

            // Create OES + GL_RGBA AI Mask textures + Dual-Kawase Blur FBOs WHILE window EGL context IS CURRENT!
            initTextures()
            if (isFullShaderActive) {
                initBlurFbos(useEs3, previewWidth, previewHeight)
            } else {
                isBlurFboActive = false
            }
            true
        } catch (t: Throwable) {
            lastInitDiagnostic = "$tag:ex(${t.message})"
            Log.e(TAG, "tryInitWindowGl($tag) error: ${t.message}")
            false
        }
    }

    private fun chooseWindowConfig(renderableBit: Int, includeRecordable: Boolean): EGLConfig? {
        val attribs = if (includeRecordable) {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE, renderableBit,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
        } else {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE, renderableBit,
                EGL14.EGL_NONE
            )
        }
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        return if (EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0) {
            configs[0]
        } else null
    }

    fun detachPreviewSurface() {
        glHandler.post {
            try {
                if (eglDisplay !== EGL14.EGL_NO_DISPLAY && previewEglSurface !== EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
                    previewEglSurface = EGL14.EGL_NO_SURFACE
                    currentBoundEglSurface = EGL14.EGL_NO_SURFACE
                }
                previewWindowSurface?.release()
                previewWindowSurface = null
            } catch (_: Throwable) {
            }
        }
    }

    fun updatePreviewSize(width: Int, height: Int) {
        previewWidth = width.coerceAtLeast(1)
        previewHeight = height.coerceAtLeast(1)
    }

    fun attachEncoderSurface(surface: Surface?, width: Int = 1080, height: Int = 1920) {
        glHandler.post {
            if (encoderEglSurface !== EGL14.EGL_NO_SURFACE) {
                try { EGL14.eglDestroySurface(eglDisplay, encoderEglSurface) } catch (_: Throwable) {}
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
            lastEncoderPtsNs = 0L
            encoderStartNs = 0L
            encoderFrameCounter = 0L
            if (surface != null && initialized.get() && !isUsingDirectBypass) {
                try {
                    encoderWidth = width.coerceAtLeast(1)
                    encoderHeight = height.coerceAtLeast(1)
                    val attribs = intArrayOf(EGL14.EGL_NONE)
                    encoderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0)
                } catch (t: Throwable) {
                    Log.e(TAG, "Encoder EGL surface failed: ${t.message}")
                    encoderEglSurface = EGL14.EGL_NO_SURFACE
                }
            }
        }
    }

    private fun initProgram(vsSrc: String, fsSrc: String): Boolean {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        if (vs == 0) return false
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        if (fs == 0) {
            GLES20.glDeleteShader(vs)
            return false
        }
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (linkStatus[0] == 0) {
            val info = GLES20.glGetProgramInfoLog(prog)
            lastInitDiagnostic = "link:$info".take(80)
            Log.e(TAG, "Shader link error: $info")
            GLES20.glDeleteProgram(prog)
            return false
        }
        program = prog

        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uStMatrixLoc = GLES20.glGetUniformLocation(program, "uStMatrix")
        uAspectScaleLoc = GLES20.glGetUniformLocation(program, "uAspectScale")
        uShaderZoomLoc = GLES20.glGetUniformLocation(program, "uShaderZoom")
        uStabOffsetLoc = GLES20.glGetUniformLocation(program, "uStabOffset")
        uActionCropLoc = GLES20.glGetUniformLocation(program, "uActionCrop")
        uMirrorXLoc = GLES20.glGetUniformLocation(program, "uMirrorX")
        uFlipYLoc = GLES20.glGetUniformLocation(program, "uFlipY")
        uCameraTexLoc = GLES20.glGetUniformLocation(program, "uCameraTex")
        uMaskTexLoc = GLES20.glGetUniformLocation(program, "uMaskTex")
        uBlurTexLoc = GLES20.glGetUniformLocation(program, "uBlurTex")
        uBlurMidTexLoc = GLES20.glGetUniformLocation(program, "uBlurMidTex")
        uTexelBlurLoc = GLES20.glGetUniformLocation(program, "uTexelBlur")
        uOpticalParamsLoc = GLES20.glGetUniformLocation(program, "uOpticalParams")
        uStyleParamsLoc = GLES20.glGetUniformLocation(program, "uStyleParams")
        uFocusConfigLoc = GLES20.glGetUniformLocation(program, "uFocusConfig")
        uFocusGeomLoc = GLES20.glGetUniformLocation(program, "uFocusGeom")
        uTapColorDataLoc = GLES20.glGetUniformLocation(program, "uTapColorData")
        uEnhanceFlagsLoc = GLES20.glGetUniformLocation(program, "uEnhanceFlags")
        return true
    }

    private fun initTextures() {
        val tex = IntArray(2)
        GLES20.glGenTextures(2, tex, 0)
        oesTextureId = tex[0]
        maskTextureId = tex[1]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // Initialize 1x1 dummy RGBA AI mask texture so sampler2D is strictly complete on ES2 & ES3
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTextureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val dummyRgba = ByteBuffer.allocateDirect(4).apply {
            put(0); put(0); put(0); put(0xFF.toByte()); position(0)
        }
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, dummyRgba)

        cameraSurfaceTexture = SurfaceTexture(oesTextureId).apply {
            setOnFrameAvailableListener({ st -> renderFrame(st) }, glHandler)
        }
    }

    private fun linkProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        if (vs == 0) return 0
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        if (fs == 0) { GLES20.glDeleteShader(vs); return 0 }
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, ok, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (ok[0] == 0) {
            Log.w(TAG, "Aux shader link failed: ${GLES20.glGetProgramInfoLog(prog)}")
            GLES20.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun initBlurFbos(useEs3: Boolean, viewW: Int, viewH: Int) {
        releaseBlurFbos()
        try {
            val div = if (useEs3) 4 else 6
            l1W = (viewW / div).coerceIn(96, 220)
            l1H = (viewH / div).coerceIn(144, 384)
            l2W = (l1W / 2).coerceIn(48, 112)
            l2H = (l1H / 2).coerceIn(72, 192)
            l3W = (l2W / 2).coerceIn(28, 60)
            l3H = (l2H / 2).coerceIn(36, 96)

            val bcVs = if (useEs3) SaraviShaders.BLUR_COPY_VERTEX_ES3 else SaraviShaders.BLUR_COPY_VERTEX_ES2
            val bcFs = if (useEs3) SaraviShaders.BLUR_COPY_FRAGMENT_ES3 else SaraviShaders.BLUR_COPY_FRAGMENT_ES2
            blurCopyProgram = linkProgram(bcVs, bcFs)

            val kVs = if (useEs3) SaraviShaders.KAWASE_VERTEX_ES3 else SaraviShaders.KAWASE_VERTEX_ES2
            val kdFs = if (useEs3) SaraviShaders.KAWASE_DOWN_FRAGMENT_ES3 else SaraviShaders.KAWASE_DOWN_FRAGMENT_ES2
            val kuFs = if (useEs3) SaraviShaders.KAWASE_UP_FRAGMENT_ES3 else SaraviShaders.KAWASE_UP_FRAGMENT_ES2
            kawaseDownProgram = linkProgram(kVs, kdFs)
            kawaseUpProgram = linkProgram(kVs, kuFs)

            if (blurCopyProgram == 0 || kawaseDownProgram == 0 || kawaseUpProgram == 0) {
                releaseBlurFbos()
                return
            }

            bcPosLoc = GLES20.glGetAttribLocation(blurCopyProgram, "aPosition")
            bcTexLoc = GLES20.glGetAttribLocation(blurCopyProgram, "aTexCoord")
            bcStMatLoc = GLES20.glGetUniformLocation(blurCopyProgram, "uStMatrix")
            bcAspectLoc = GLES20.glGetUniformLocation(blurCopyProgram, "uAspectScale")
            bcZoomLoc = GLES20.glGetUniformLocation(blurCopyProgram, "uShaderZoom")
            bcStabLoc = GLES20.glGetUniformLocation(blurCopyProgram, "uStabOffset")
            bcActionLoc = GLES20.glGetUniformLocation(blurCopyProgram, "uActionCrop")
            bcMirrorLoc = GLES20.glGetUniformLocation(blurCopyProgram, "uMirrorX")
            bcFlipLoc = GLES20.glGetUniformLocation(blurCopyProgram, "uFlipY")
            bcCamTexLoc = GLES20.glGetUniformLocation(blurCopyProgram, "uCameraTex")

            kdPosLoc = GLES20.glGetAttribLocation(kawaseDownProgram, "aPosition")
            kdTexLoc = GLES20.glGetAttribLocation(kawaseDownProgram, "aTexCoord")
            kdSrcTexLoc = GLES20.glGetUniformLocation(kawaseDownProgram, "uSourceTex")
            kdHalfPxLoc = GLES20.glGetUniformLocation(kawaseDownProgram, "uHalfPixel")

            kuPosLoc = GLES20.glGetAttribLocation(kawaseUpProgram, "aPosition")
            kuTexLoc = GLES20.glGetAttribLocation(kawaseUpProgram, "aTexCoord")
            kuSrcTexLoc = GLES20.glGetUniformLocation(kawaseUpProgram, "uSourceTex")
            kuHalfPxLoc = GLES20.glGetUniformLocation(kawaseUpProgram, "uHalfPixel")

            val tex = IntArray(3)
            val fbos = IntArray(3)
            GLES20.glGenTextures(3, tex, 0)
            GLES20.glGenFramebuffers(3, fbos, 0)
            texL1 = tex[0]; texL2 = tex[1]; texL3 = tex[2]
            fboL1 = fbos[0]; fboL2 = fbos[1]; fboL3 = fbos[2]

            val levels = listOf(
                Triple(fboL1, texL1, l1W to l1H),
                Triple(fboL2, texL2, l2W to l2H),
                Triple(fboL3, texL3, l3W to l3H)
            )
            for ((fbo, tId, dims) in levels) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tId)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, dims.first, dims.second, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tId, 0)
                if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                    Log.w(TAG, "Dual-Kawase FBO incomplete, disabling FBO blur")
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                    releaseBlurFbos()
                    return
                }
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            blurFboReady = true
            isBlurFboActive = true
            Log.i(TAG, "Dual-Kawase Pyramid ready: L1=${l1W}x${l1H} L2=${l2W}x${l2H} L3=${l3W}x${l3H}")
        } catch (t: Throwable) {
            Log.w(TAG, "initBlurFbos fallback: ${t.message}")
            try { GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0) } catch (_: Throwable) {}
            releaseBlurFbos()
        }
    }

    private fun renderBlurFboPasses(s: RenderState) {
        if (!blurFboReady || s.bokehStrength <= 0.02f) return
        try {
            // Pass 0: Copy transformed OES camera texture into L1 (1/4 res midBlur + specular bloom)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboL1)
            GLES20.glViewport(0, 0, l1W, l1H)
            GLES20.glUseProgram(blurCopyProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            if (bcCamTexLoc >= 0) GLES20.glUniform1i(bcCamTexLoc, 0)
            if (bcStMatLoc >= 0) GLES20.glUniformMatrix4fv(bcStMatLoc, 1, false, stMatrix, 0)
            if (bcAspectLoc >= 0) GLES20.glUniform2f(bcAspectLoc, s.aspectScaleX, s.aspectScaleY)
            if (bcZoomLoc >= 0) GLES20.glUniform1f(bcZoomLoc, s.shaderZoom)
            if (bcStabLoc >= 0) GLES20.glUniform2f(bcStabLoc, s.stabOffsetX, s.stabOffsetY)
            if (bcActionLoc >= 0) GLES20.glUniform1f(bcActionLoc, s.actionCrop)
            if (bcMirrorLoc >= 0) GLES20.glUniform1f(bcMirrorLoc, if (s.mirrorX) 1f else 0f)
            if (bcFlipLoc >= 0) GLES20.glUniform1f(bcFlipLoc, if (s.flipY) 1f else 0f)
            drawQuad(bcPosLoc, bcTexLoc)

            // Pass 1 & 2: Arm Dual-Kawase Downsample L1 -> L2 (1/8) -> L3 (1/16) (only 5 taps each!)
            val kScale = 0.85f + s.bokehStrength * 0.95f
            GLES20.glUseProgram(kawaseDownProgram)
            if (kdSrcTexLoc >= 0) GLES20.glUniform1i(kdSrcTexLoc, 0)
            runKawasePass(fboL2, l2W, l2H, texL1, kdPosLoc, kdTexLoc, kdHalfPxLoc, kScale * 0.5f / l1W.toFloat(), kScale * 0.5f / l1H.toFloat())
            if (s.bokehStrength > 0.22f) {
                runKawasePass(fboL3, l3W, l3H, texL2, kdPosLoc, kdTexLoc, kdHalfPxLoc, kScale * 0.5f / l2W.toFloat(), kScale * 0.5f / l2H.toFloat())
                // Pass 3: Dual-Kawase Upsample L3 -> L2 produces ultra-creamy deepBlur in texL2!
                GLES20.glUseProgram(kawaseUpProgram)
                if (kuSrcTexLoc >= 0) GLES20.glUniform1i(kuSrcTexLoc, 0)
                runKawasePass(fboL2, l2W, l2H, texL3, kuPosLoc, kuTexLoc, kuHalfPxLoc, kScale * 0.5f / l3W.toFloat(), kScale * 0.5f / l3H.toFloat())
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        } catch (t: Throwable) {
            try { GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0) } catch (_: Throwable) {}
            Log.w(TAG, "renderBlurFboPasses skipped: ${t.message}")
        }
    }

    private fun runKawasePass(
        targetFbo: Int,
        targetW: Int,
        targetH: Int,
        sourceTex: Int,
        posLoc: Int,
        texLoc: Int,
        halfPxLoc: Int,
        hx: Float,
        hy: Float
    ) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, targetFbo)
        GLES20.glViewport(0, 0, targetW, targetH)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sourceTex)
        if (halfPxLoc >= 0) GLES20.glUniform2f(halfPxLoc, hx, hy)
        drawQuad(posLoc, texLoc)
    }

    private fun drawQuad(posLoc: Int, texLoc: Int) {
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, quadVertices)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, quadTexCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)
    }

    private fun releaseBlurFbos() {
        blurFboReady = false
        isBlurFboActive = false
        try {
            if (blurCopyProgram != 0) { GLES20.glDeleteProgram(blurCopyProgram); blurCopyProgram = 0 }
            if (kawaseDownProgram != 0) { GLES20.glDeleteProgram(kawaseDownProgram); kawaseDownProgram = 0 }
            if (kawaseUpProgram != 0) { GLES20.glDeleteProgram(kawaseUpProgram); kawaseUpProgram = 0 }
            val fbos = intArrayOf(fboL1, fboL2, fboL3).filter { it != 0 }.toIntArray()
            if (fbos.isNotEmpty()) GLES20.glDeleteFramebuffers(fbos.size, fbos, 0)
            val texs = intArrayOf(texL1, texL2, texL3).filter { it != 0 }.toIntArray()
            if (texs.isNotEmpty()) GLES20.glDeleteTextures(texs.size, texs, 0)
        } catch (_: Throwable) {}
        fboL1 = 0; fboL2 = 0; fboL3 = 0; texL1 = 0; texL2 = 0; texL3 = 0
    }

    private fun uploadMaskIfDirty() {
        if (!maskDirty) return
        synchronized(maskLock) {
            val bb = maskBuffer ?: return
            if (maskWidth <= 0 || maskHeight <= 0) return
            bb.position(0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTextureId)
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                maskWidth, maskHeight, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bb
            )
            maskDirty = false
        }
    }

    private fun ensureCurrent(surf: EGLSurface): Boolean {
        if (currentBoundEglSurface === surf) return true
        if (EGL14.eglMakeCurrent(eglDisplay, surf, surf, eglContext)) {
            currentBoundEglSurface = surf
            return true
        }
        return false
    }

    private fun renderFrame(st: SurfaceTexture) {
        if (!initialized.get() || previewEglSurface === EGL14.EGL_NO_SURFACE || (program == 0 && fastProgram == 0)) return
        val tStartNs = System.nanoTime()
        try {
            if (!ensureCurrent(previewEglSurface)) return
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            uploadMaskIfDirty()

            val s = renderState
            renderBlurFboPasses(s)
            drawPass(previewWidth, previewHeight, s)
            EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)

            val nowMs = System.currentTimeMillis()
            if (fpsWindowStartMs == 0L) fpsWindowStartMs = nowMs
            fpsWindowFrames++
            val elapsedMs = nowMs - fpsWindowStartMs
            if (elapsedMs >= 1000L) {
                liveFps = ((fpsWindowFrames * 1000f) / elapsedMs.toFloat()).toInt().coerceAtLeast(1)
                fpsWindowFrames = 0
                fpsWindowStartMs = nowMs
            }
            onFrameRendered?.invoke()

            if (encoderEglSurface !== EGL14.EGL_NO_SURFACE) {
                encoderFrameCounter++
                val tl = timeLapseFactor.coerceIn(1, 10)
                if (tl == 1 || (encoderFrameCounter % tl.toLong() == 0L)) {
                    val nowNs = System.nanoTime()
                    if (encoderStartNs == 0L) encoderStartNs = nowNs
                    val relNs = (nowNs - encoderStartNs).coerceAtLeast(0L)
                    if (lastEncoderPtsNs == 0L || (relNs - lastEncoderPtsNs) >= 14_000_000L) {
                        val baseTsNs = relNs.coerceAtLeast(lastEncoderPtsNs + 16_666_666L)
                        val encodeState = s.copy(focusPeaking = false, zebraEnabled = false)
                        if (ensureCurrent(encoderEglSurface)) {
                            try { EGL14.eglSwapInterval(eglDisplay, 0) } catch (_: Throwable) {}
                            drawPass(encoderWidth, encoderHeight, encodeState)
                            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, baseTsNs)
                            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
                            lastEncoderPtsNs = baseTsNs
                        }
                    }
                }
            }
            val gpuMs = ((System.nanoTime() - tStartNs) / 1_000_000.0f)
            lastGpuMs = gpuMs
            smoothGpuMs = smoothGpuMs * 0.85f + gpuMs * 0.15f
        } catch (t: Throwable) {
            Log.w(TAG, "renderFrame skipped: ${t.message}")
        }
    }

    private fun drawPass(width: Int, height: Int, s: RenderState) {
        GLES20.glViewport(0, 0, width, height)
        // Adaptive shader tier: use blazing 1-tap OES by default on GLES2 or slow GPUs (>=20ms),
        // upgrade to 5-tap CAS only when explicitly needed (Peaking/Zebra) or fast GPU (<20ms)!
        val wantFull = fullProgram != 0 && fullLocs != null &&
            (s.focusPeaking || s.zebraEnabled || (activeGlVersion >= 3 && smoothGpuMs < 20.0f))
        val useFast = fastProgram != 0 && fastLocs != null && !wantFull
        val activeProg = when {
            useFast -> fastProgram
            fullProgram != 0 -> fullProgram
            else -> program
        }
        activeShaderTier = when {
            !isFullShaderActive -> "RAW"
            useFast -> "1T"
            else -> "5T"
        }
        GLES20.glUseProgram(activeProg)

        val locs = if (useFast) fastLocs else fullLocs
        val pPos = locs?.aPosition ?: aPositionLoc
        val pTex = locs?.aTexCoord ?: aTexCoordLoc
        val pSt = locs?.uStMatrix ?: uStMatrixLoc
        val pAsp = locs?.uAspectScale ?: uAspectScaleLoc
        val pZm = locs?.uShaderZoom ?: uShaderZoomLoc
        val pStab = locs?.uStabOffset ?: uStabOffsetLoc
        val pAct = locs?.uActionCrop ?: uActionCropLoc
        val pMir = locs?.uMirrorX ?: uMirrorXLoc
        val pFlp = locs?.uFlipY ?: uFlipYLoc
        val pCam = locs?.uCameraTex ?: uCameraTexLoc
        val pMsk = locs?.uMaskTex ?: uMaskTexLoc
        val pBlr = locs?.uBlurTex ?: uBlurTexLoc
        val pMid = locs?.uBlurMidTex ?: uBlurMidTexLoc
        val pTxB = locs?.uTexelBlur ?: uTexelBlurLoc
        val pOpt = locs?.uOpticalParams ?: uOpticalParamsLoc
        val pSty = locs?.uStyleParams ?: uStyleParamsLoc
        val pFc = locs?.uFocusConfig ?: uFocusConfigLoc
        val pFg = locs?.uFocusGeom ?: uFocusGeomLoc
        val pTap = locs?.uTapColorData ?: uTapColorDataLoc
        val pEnh = locs?.uEnhanceFlags ?: uEnhanceFlagsLoc

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        if (pCam >= 0) GLES20.glUniform1i(pCam, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTextureId)
        if (pMsk >= 0) GLES20.glUniform1i(pMsk, 1)

        val useFboBlur = blurFboReady && s.bokehStrength > 0.02f
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (useFboBlur) texL2 else maskTextureId)
        if (pBlr >= 0) GLES20.glUniform1i(pBlr, 2)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (useFboBlur) texL1 else maskTextureId)
        if (pMid >= 0) GLES20.glUniform1i(pMid, 3)

        if (pSt >= 0) GLES20.glUniformMatrix4fv(pSt, 1, false, stMatrix, 0)
        if (pAsp >= 0) GLES20.glUniform2f(pAsp, s.aspectScaleX, s.aspectScaleY)
        if (pZm >= 0) GLES20.glUniform1f(pZm, s.shaderZoom)
        if (pStab >= 0) GLES20.glUniform2f(pStab, s.stabOffsetX, s.stabOffsetY)
        if (pAct >= 0) GLES20.glUniform1f(pAct, s.actionCrop)
        if (pMir >= 0) GLES20.glUniform1f(pMir, if (s.mirrorX) 1f else 0f)
        if (pFlp >= 0) GLES20.glUniform1f(pFlp, if (s.flipY) 1f else 0f)

        val styleFlags = when {
            s.isLogFlat -> 1f
            s.isMono -> 2f
            else -> 0f
        }
        if (pTxB >= 0) GLES20.glUniform4f(
            pTxB,
            1f / width.toFloat(),
            1f / height.toFloat(),
            if (useFboBlur) 1f else 0f,
            if (hasAiMask) 1f else 0f
        )
        if (pOpt >= 0) GLES20.glUniform4f(pOpt, s.shaderZoom, s.denoiseStrength, s.lowLightGain, s.opticalTime)
        if (pSty >= 0) GLES20.glUniform4f(pSty, s.styleTone, s.styleColor, s.styleWarmth, styleFlags)
        if (pFc >= 0) GLES20.glUniform4f(pFc, s.bokehStrength, s.focusPlaneMode, s.focusDistance, s.portraitLight)
        if (pFg >= 0) GLES20.glUniform4f(pFg, s.focusX, 1f - s.focusY, s.focusRadiusX, s.focusRadiusY)
        if (pTap >= 0) GLES20.glUniform4f(pTap, s.tapColorR, s.tapColorG, s.tapColorB, s.tapTolerance)
        if (pEnh >= 0) GLES20.glUniform4f(pEnh, s.claheBoost, s.sharpBoost, if (s.focusPeaking) 1f else 0f, if (s.zebraEnabled) 1f else 0f)

        GLES20.glEnableVertexAttribArray(pPos)
        GLES20.glVertexAttribPointer(pPos, 2, GLES20.GL_FLOAT, false, 0, quadVertices)
        GLES20.glEnableVertexAttribArray(pTex)
        GLES20.glVertexAttribPointer(pTex, 2, GLES20.GL_FLOAT, false, 0, quadTexCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(pPos)
        GLES20.glDisableVertexAttribArray(pTex)
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) return 0
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val info = GLES20.glGetShaderInfoLog(shader)
            lastInitDiagnostic = "comp($type):$info".take(80)
            Log.e(TAG, "Shader compile error ($type): $info")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun destroyEglObjects(keepWindowSurface: Boolean = false) {
        try {
            cameraSurfaceTexture?.release()
            cameraSurfaceTexture = null
            if (fastProgram != 0 && fastProgram != fullProgram) {
                GLES20.glDeleteProgram(fastProgram)
            }
            if (fullProgram != 0) {
                GLES20.glDeleteProgram(fullProgram)
            } else if (program != 0 && program != fastProgram) {
                GLES20.glDeleteProgram(program)
            }
            fastProgram = 0; fullProgram = 0; program = 0; fastLocs = null; fullLocs = null
            currentBoundEglSurface = EGL14.EGL_NO_SURFACE
            releaseBlurFbos()
            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                // Always unbind current context/surfaces before destroying on Mali EGL!
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            if (encoderEglSurface !== EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (previewEglSurface !== EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
                previewEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (!keepWindowSurface) {
                previewWindowSurface?.release()
                previewWindowSurface = null
            }
            if (eglContext !== EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
        } catch (_: Throwable) {
        }
    }

    fun release() {
        glHandler.post {
            destroyEglObjects(keepWindowSurface = false)
            initialized.set(false)
            glThread.quitSafely()
        }
    }

    companion object {
        private const val TAG = "SaraviGlEngine"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val EGL_OPENGL_ES3_BIT = 0x0040

        private val QUAD_COORDS = floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
        )

        private val TEX_COORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )
    }
}
