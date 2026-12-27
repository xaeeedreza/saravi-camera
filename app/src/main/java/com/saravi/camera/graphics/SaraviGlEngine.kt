package com.saravi.camera.graphics

import android.graphics.SurfaceTexture
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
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
        val claheBoost: Float = 0.35f,
        val sharpBoost: Float = 0.36f,
        val portraitLight: Float = 0.0f,
        val focusPeaking: Boolean = false,
        val zebraEnabled: Boolean = false
    )

    private val glThread = HandlerThread("SaraviGlEngine").also { it.start() }
    private val glHandler = Handler(glThread.looper)
    private val initialized = AtomicBoolean(false)

    @Volatile
    var activeGlVersion: Int = 0
        private set

    @Volatile
    var isUsingDirectBypass: Boolean = false
        private set

    @Volatile
    var lastInitDiagnostic: String = "UNINIT"
        private set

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

    // 2-Pass GPU FBO Separable Blur resources (true creamy DSLR bokeh on GLES2 & GLES3!)
    private var blurCopyProgram = 0
    private var sepBlurProgram = 0
    private var fboA = 0
    private var fboB = 0
    private var blurTexA = 0
    private var blurTexB = 0
    private var blurFboW = 0
    private var blurFboH = 0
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
    private var sbPosLoc = -1
    private var sbTexLoc = -1
    private var sbSrcTexLoc = -1
    private var sbStepLoc = -1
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

    // Uniform / attribute handles
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var uStMatrixLoc = -1
    private var uAspectScaleLoc = -1
    private var uShaderZoomLoc = -1
    private var uDenoiseStrengthLoc = -1
    private var uLowLightGainLoc = -1
    private var uOpticalTimeLoc = -1
    private var uStabOffsetLoc = -1
    private var uActionCropLoc = -1
    private var uMirrorXLoc = -1
    private var uFlipYLoc = -1
    private var uCameraTexLoc = -1
    private var uMaskTexLoc = -1
    private var uHasAiMaskLoc = -1
    private var uBlurTexLoc = -1
    private var uHasBlurTexLoc = -1
    private var uTexelSizeLoc = -1
    private var uStyleToneLoc = -1
    private var uStyleColorLoc = -1
    private var uStyleWarmthLoc = -1
    private var uIsLogFlatLoc = -1
    private var uIsMonoLoc = -1
    private var uBokehStrengthLoc = -1
    private var uFocusPlaneModeLoc = -1
    private var uFocusDistanceLoc = -1
    private var uFocusPointLoc = -1
    private var uFocusRadiiLoc = -1
    private var uTapColorLoc = -1
    private var uClaheBoostLoc = -1
    private var uSharpBoostLoc = -1
    private var uPortraitLightLoc = -1
    private var uFocusPeakingLoc = -1
    private var uZebraEnabledLoc = -1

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
                            lastInitDiagnostic = "OK:$tag"
                            Log.i(TAG, "EGL window init succeeded via $tag")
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
            val fsSrc = if (useEs3) SaraviShaders.FRAGMENT_SHADER_ES3 else SaraviShaders.FRAGMENT_SHADER_ES2
            if (!initProgram(vsSrc, fsSrc)) {
                if (!useEs3 && initProgram(SaraviShaders.PASSTHROUGH_VERTEX_ES2, SaraviShaders.PASSTHROUGH_FRAGMENT_ES2)) {
                    Log.w(TAG, "Using minimal ES2 passthrough shader after full shader compile failed ($lastInitDiagnostic)")
                } else {
                    lastInitDiagnostic = "$tag:shader($lastInitDiagnostic)"
                    return false
                }
            }

            // Create OES + GL_RGBA AI Mask textures + 2-Pass Blur FBOs WHILE window EGL context IS CURRENT!
            initTextures()
            initBlurFbos(useEs3, previewWidth, previewHeight)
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
        uDenoiseStrengthLoc = GLES20.glGetUniformLocation(program, "uDenoiseStrength")
        uLowLightGainLoc = GLES20.glGetUniformLocation(program, "uLowLightGain")
        uOpticalTimeLoc = GLES20.glGetUniformLocation(program, "uOpticalTime")
        uStabOffsetLoc = GLES20.glGetUniformLocation(program, "uStabOffset")
        uActionCropLoc = GLES20.glGetUniformLocation(program, "uActionCrop")
        uMirrorXLoc = GLES20.glGetUniformLocation(program, "uMirrorX")
        uFlipYLoc = GLES20.glGetUniformLocation(program, "uFlipY")
        uCameraTexLoc = GLES20.glGetUniformLocation(program, "uCameraTex")
        uMaskTexLoc = GLES20.glGetUniformLocation(program, "uMaskTex")
        uHasAiMaskLoc = GLES20.glGetUniformLocation(program, "uHasAiMask")
        uBlurTexLoc = GLES20.glGetUniformLocation(program, "uBlurTex")
        uHasBlurTexLoc = GLES20.glGetUniformLocation(program, "uHasBlurTex")
        uTexelSizeLoc = GLES20.glGetUniformLocation(program, "uTexelSize")
        uStyleToneLoc = GLES20.glGetUniformLocation(program, "uStyleTone")
        uStyleColorLoc = GLES20.glGetUniformLocation(program, "uStyleColor")
        uStyleWarmthLoc = GLES20.glGetUniformLocation(program, "uStyleWarmth")
        uIsLogFlatLoc = GLES20.glGetUniformLocation(program, "uIsLogFlat")
        uIsMonoLoc = GLES20.glGetUniformLocation(program, "uIsMono")
        uBokehStrengthLoc = GLES20.glGetUniformLocation(program, "uBokehStrength")
        uFocusPlaneModeLoc = GLES20.glGetUniformLocation(program, "uFocusPlaneMode")
        uFocusDistanceLoc = GLES20.glGetUniformLocation(program, "uFocusDistance")
        uFocusPointLoc = GLES20.glGetUniformLocation(program, "uFocusPoint")
        uFocusRadiiLoc = GLES20.glGetUniformLocation(program, "uFocusRadii")
        uTapColorLoc = GLES20.glGetUniformLocation(program, "uTapColor")
        uClaheBoostLoc = GLES20.glGetUniformLocation(program, "uClaheBoost")
        uSharpBoostLoc = GLES20.glGetUniformLocation(program, "uSharpBoost")
        uPortraitLightLoc = GLES20.glGetUniformLocation(program, "uPortraitLight")
        uFocusPeakingLoc = GLES20.glGetUniformLocation(program, "uFocusPeaking")
        uZebraEnabledLoc = GLES20.glGetUniformLocation(program, "uZebraEnabled")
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
            blurFboW = (viewW / 3).coerceIn(180, 400)
            blurFboH = (viewH / 3).coerceIn(240, 640)

            val bcVs = if (useEs3) SaraviShaders.VERTEX_SHADER_ES3 else SaraviShaders.VERTEX_SHADER_ES2
            val bcFs = if (useEs3) SaraviShaders.BLUR_COPY_FRAGMENT_ES3 else SaraviShaders.BLUR_COPY_FRAGMENT_ES2
            blurCopyProgram = linkProgram(bcVs, bcFs)

            val sbVs = if (useEs3) SaraviShaders.SEP_BLUR_VERTEX_ES3 else SaraviShaders.SEP_BLUR_VERTEX_ES2
            val sbFs = if (useEs3) SaraviShaders.SEP_BLUR_FRAGMENT_ES3 else SaraviShaders.SEP_BLUR_FRAGMENT_ES2
            sepBlurProgram = linkProgram(sbVs, sbFs)

            if (blurCopyProgram == 0 || sepBlurProgram == 0) {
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

            sbPosLoc = GLES20.glGetAttribLocation(sepBlurProgram, "aPosition")
            sbTexLoc = GLES20.glGetAttribLocation(sepBlurProgram, "aTexCoord")
            sbSrcTexLoc = GLES20.glGetUniformLocation(sepBlurProgram, "uSourceTex")
            sbStepLoc = GLES20.glGetUniformLocation(sepBlurProgram, "uTexelStep")

            val tex = IntArray(2)
            val fbos = IntArray(2)
            GLES20.glGenTextures(2, tex, 0)
            GLES20.glGenFramebuffers(2, fbos, 0)
            blurTexA = tex[0]; blurTexB = tex[1]
            fboA = fbos[0]; fboB = fbos[1]

            for ((fbo, tId) in listOf(fboA to blurTexA, fboB to blurTexB)) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tId)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, blurFboW, blurFboH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tId, 0)
                if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                    Log.w(TAG, "Blur FBO incomplete, falling back to single-pass disc bokeh")
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                    releaseBlurFbos()
                    return
                }
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            blurFboReady = true
            Log.i(TAG, "2-Pass GPU FBO Blur ready: ${blurFboW}x${blurFboH}")
        } catch (t: Throwable) {
            Log.w(TAG, "initBlurFbos fallback: ${t.message}")
            try { GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0) } catch (_: Throwable) {}
            releaseBlurFbos()
        }
    }

    private fun renderBlurFboPasses(s: RenderState) {
        if (!blurFboReady || s.bokehStrength <= 0.02f) return
        try {
            // Pass 0: Copy transformed external camera texture into screen-space blurTexA
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboA)
            GLES20.glViewport(0, 0, blurFboW, blurFboH)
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

            // Pass 1 (H -> fboB) + Pass 2 (V -> fboA): 121-tap equivalent smooth Gaussian bokeh
            GLES20.glUseProgram(sepBlurProgram)
            if (sbSrcTexLoc >= 0) GLES20.glUniform1i(sbSrcTexLoc, 0)

            val spread1 = 1.6f * (0.65f + s.bokehStrength * 0.85f)
            runSepBlurStep(fboB, blurTexA, spread1 / blurFboW.toFloat(), 0f)
            runSepBlurStep(fboA, blurTexB, 0f, spread1 / blurFboH.toFloat())

            // Second ping-pong pass for ultra-creamy f/1.2 optical DSLR defocus
            if (s.bokehStrength > 0.45f) {
                val spread2 = 2.6f * (0.75f + s.bokehStrength * 0.70f)
                runSepBlurStep(fboB, blurTexA, spread2 / blurFboW.toFloat(), 0f)
                runSepBlurStep(fboA, blurTexB, 0f, spread2 / blurFboH.toFloat())
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        } catch (t: Throwable) {
            try { GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0) } catch (_: Throwable) {}
            Log.w(TAG, "renderBlurFboPasses skipped: ${t.message}")
        }
    }

    private fun runSepBlurStep(targetFbo: Int, sourceTex: Int, stepX: Float, stepY: Float) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, targetFbo)
        GLES20.glViewport(0, 0, blurFboW, blurFboH)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sourceTex)
        if (sbStepLoc >= 0) GLES20.glUniform2f(sbStepLoc, stepX, stepY)
        drawQuad(sbPosLoc, sbTexLoc)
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
        try {
            if (blurCopyProgram != 0) { GLES20.glDeleteProgram(blurCopyProgram); blurCopyProgram = 0 }
            if (sepBlurProgram != 0) { GLES20.glDeleteProgram(sepBlurProgram); sepBlurProgram = 0 }
            val fbos = intArrayOf(fboA, fboB).filter { it != 0 }.toIntArray()
            if (fbos.isNotEmpty()) GLES20.glDeleteFramebuffers(fbos.size, fbos, 0)
            val texs = intArrayOf(blurTexA, blurTexB).filter { it != 0 }.toIntArray()
            if (texs.isNotEmpty()) GLES20.glDeleteTextures(texs.size, texs, 0)
        } catch (_: Throwable) {}
        fboA = 0; fboB = 0; blurTexA = 0; blurTexB = 0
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

    private fun renderFrame(st: SurfaceTexture) {
        if (!initialized.get() || previewEglSurface === EGL14.EGL_NO_SURFACE || program == 0) return
        try {
            if (!EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) return
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            uploadMaskIfDirty()

            val s = renderState
            renderBlurFboPasses(s)
            drawPass(previewWidth, previewHeight, s)
            EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
            onFrameRendered?.invoke()

            if (encoderEglSurface !== EGL14.EGL_NO_SURFACE) {
                encoderFrameCounter++
                val tl = timeLapseFactor.coerceIn(1, 10)
                if (tl == 1 || (encoderFrameCounter % tl.toLong() == 0L)) {
                    val nowNs = System.nanoTime()
                    if (encoderStartNs == 0L) encoderStartNs = nowNs
                    val relNs = (nowNs - encoderStartNs).coerceAtLeast(0L)
                    val baseTsNs = relNs.coerceAtLeast(lastEncoderPtsNs + 16_666_666L)
                    val encodeState = s.copy(focusPeaking = false, zebraEnabled = false)
                    if (EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)) {
                        drawPass(encoderWidth, encoderHeight, encodeState)
                        EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, baseTsNs)
                        EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
                        lastEncoderPtsNs = baseTsNs

                        if (pace60FpsEncoder && tl == 1) {
                            val halfStepPts = baseTsNs + 16_666_666L
                            glHandler.postDelayed({
                                try {
                                    if (encoderEglSurface !== EGL14.EGL_NO_SURFACE &&
                                        halfStepPts > lastEncoderPtsNs &&
                                        EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
                                    ) {
                                        drawPass(encoderWidth, encoderHeight, renderState.copy(focusPeaking = false, zebraEnabled = false))
                                        EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, halfStepPts)
                                        EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
                                        lastEncoderPtsNs = halfStepPts
                                    }
                                } catch (_: Throwable) {
                                }
                            }, 16L)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "renderFrame skipped: ${t.message}")
        }
    }

    private fun drawPass(width: Int, height: Int, s: RenderState) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        if (uCameraTexLoc >= 0) GLES20.glUniform1i(uCameraTexLoc, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTextureId)
        if (uMaskTexLoc >= 0) GLES20.glUniform1i(uMaskTexLoc, 1)
        if (uHasAiMaskLoc >= 0) GLES20.glUniform1f(uHasAiMaskLoc, if (hasAiMask) 1f else 0f)

        val useFboBlur = blurFboReady && s.bokehStrength > 0.02f
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (useFboBlur) blurTexA else maskTextureId)
        if (uBlurTexLoc >= 0) GLES20.glUniform1i(uBlurTexLoc, 2)
        if (uHasBlurTexLoc >= 0) GLES20.glUniform1f(uHasBlurTexLoc, if (useFboBlur) 1f else 0f)

        if (uStMatrixLoc >= 0) GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
        if (uAspectScaleLoc >= 0) GLES20.glUniform2f(uAspectScaleLoc, s.aspectScaleX, s.aspectScaleY)
        if (uShaderZoomLoc >= 0) GLES20.glUniform1f(uShaderZoomLoc, s.shaderZoom)
        if (uDenoiseStrengthLoc >= 0) GLES20.glUniform1f(uDenoiseStrengthLoc, s.denoiseStrength)
        if (uLowLightGainLoc >= 0) GLES20.glUniform1f(uLowLightGainLoc, s.lowLightGain)
        if (uOpticalTimeLoc >= 0) GLES20.glUniform1f(uOpticalTimeLoc, s.opticalTime)
        if (uStabOffsetLoc >= 0) GLES20.glUniform2f(uStabOffsetLoc, s.stabOffsetX, s.stabOffsetY)
        if (uActionCropLoc >= 0) GLES20.glUniform1f(uActionCropLoc, s.actionCrop)
        if (uMirrorXLoc >= 0) GLES20.glUniform1f(uMirrorXLoc, if (s.mirrorX) 1f else 0f)
        if (uFlipYLoc >= 0) GLES20.glUniform1f(uFlipYLoc, if (s.flipY) 1f else 0f)
        if (uTexelSizeLoc >= 0) GLES20.glUniform2f(uTexelSizeLoc, 1f / width.toFloat(), 1f / height.toFloat())
        if (uStyleToneLoc >= 0) GLES20.glUniform1f(uStyleToneLoc, s.styleTone)
        if (uStyleColorLoc >= 0) GLES20.glUniform1f(uStyleColorLoc, s.styleColor)
        if (uStyleWarmthLoc >= 0) GLES20.glUniform1f(uStyleWarmthLoc, s.styleWarmth)
        if (uIsLogFlatLoc >= 0) GLES20.glUniform1f(uIsLogFlatLoc, if (s.isLogFlat) 1f else 0f)
        if (uIsMonoLoc >= 0) GLES20.glUniform1f(uIsMonoLoc, if (s.isMono) 1f else 0f)
        if (uBokehStrengthLoc >= 0) GLES20.glUniform1f(uBokehStrengthLoc, s.bokehStrength)
        if (uFocusPlaneModeLoc >= 0) GLES20.glUniform1f(uFocusPlaneModeLoc, s.focusPlaneMode)
        if (uFocusDistanceLoc >= 0) GLES20.glUniform1f(uFocusDistanceLoc, s.focusDistance)
        if (uFocusPointLoc >= 0) GLES20.glUniform2f(uFocusPointLoc, s.focusX, 1f - s.focusY)
        if (uFocusRadiiLoc >= 0) GLES20.glUniform2f(uFocusRadiiLoc, s.focusRadiusX, s.focusRadiusY)
        if (uTapColorLoc >= 0) GLES20.glUniform3f(uTapColorLoc, s.tapColorR, s.tapColorG, s.tapColorB)
        if (uClaheBoostLoc >= 0) GLES20.glUniform1f(uClaheBoostLoc, s.claheBoost)
        if (uSharpBoostLoc >= 0) GLES20.glUniform1f(uSharpBoostLoc, s.sharpBoost)
        if (uPortraitLightLoc >= 0) GLES20.glUniform1f(uPortraitLightLoc, s.portraitLight)
        if (uFocusPeakingLoc >= 0) GLES20.glUniform1f(uFocusPeakingLoc, if (s.focusPeaking) 1f else 0f)
        if (uZebraEnabledLoc >= 0) GLES20.glUniform1f(uZebraEnabledLoc, if (s.zebraEnabled) 1f else 0f)

        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, quadVertices)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, quadTexCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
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
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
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
