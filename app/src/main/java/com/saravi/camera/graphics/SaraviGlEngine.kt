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
 * Black-screen-proof EGL14 rendering engine with Canon EOS R5 II + 18-55mm IS STM shader uniforms,
 * Mirror/Flip-V, Dual-Plane Near/Far Focus, autonomous ISO 3200/6400 low-light push, watchdog heartbeat,
 * and 60fps paced encoder output!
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
        val portraitLight: Float = 0.0f,
        val focusPeaking: Boolean = false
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
    var onFrameRendered: (() -> Unit)? = null

    @Volatile
    var pace60FpsEncoder: Boolean = false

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

    private var program = 0
    private var oesTextureId = 0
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
    private var uPortraitLightLoc = -1
    private var uFocusPeakingLoc = -1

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
                    val okEs3 = tryInitGl(useEs3 = true)
                    if (okEs3) {
                        activeGlVersion = 3
                    } else {
                        destroyEglObjects()
                        val okEs2 = tryInitGl(useEs3 = false)
                        if (!okEs2) {
                            destroyEglObjects()
                            isUsingDirectBypass = true
                            activeGlVersion = 0
                            onFallbackDirectSurface("Both GLES3 and GLES2 init failed")
                            return@post
                        }
                        activeGlVersion = 2
                    }
                    initOesTexture()
                    initialized.set(true)
                }

                if (previewEglSurface !== EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
                    previewEglSurface = EGL14.EGL_NO_SURFACE
                }
                previewWindowSurface?.release()
                val winSurf = Surface(viewSurfaceTexture)
                previewWindowSurface = winSurf

                val attribs = intArrayOf(EGL14.EGL_NONE)
                previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, winSurf, attribs, 0)
                if (previewEglSurface === EGL14.EGL_NO_SURFACE) {
                    throw RuntimeException("eglCreateWindowSurface returned EGL_NO_SURFACE")
                }
                if (!EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) {
                    throw RuntimeException("eglMakeCurrent failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                }
                isUsingDirectBypass = false
                cameraSurfaceTexture?.let { onReady(it, activeGlVersion) }
            } catch (t: Throwable) {
                Log.e(TAG, "attachPreviewSurface failed: ${t.message}", t)
                destroyEglObjects()
                initialized.set(false)
                isUsingDirectBypass = true
                activeGlVersion = 0
                onFallbackDirectSurface(t.message ?: "EGL init error")
            }
        }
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

    private fun tryInitGl(useEs3: Boolean): Boolean {
        return try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay === EGL14.EGL_NO_DISPLAY) return false
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return false

            val renderableFlag = if (useEs3) EGL_OPENGL_ES3_BIT else EGL14.EGL_OPENGL_ES2_BIT
            eglConfig = chooseConfig(renderableFlag, includeRecordable = true)
                ?: chooseConfig(EGL14.EGL_OPENGL_ES2_BIT, includeRecordable = true)
                ?: chooseConfig(EGL14.EGL_OPENGL_ES2_BIT, includeRecordable = false)
                ?: return false

            val ctxVersion = if (useEs3) 3 else 2
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, ctxVersion, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext === EGL14.EGL_NO_CONTEXT) return false

            val pbuf = EGL14.eglCreatePbufferSurface(
                eglDisplay, eglConfig, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
            )
            if (pbuf === EGL14.EGL_NO_SURFACE) return false
            if (!EGL14.eglMakeCurrent(eglDisplay, pbuf, pbuf, eglContext)) {
                EGL14.eglDestroySurface(eglDisplay, pbuf)
                return false
            }

            val vsSrc = if (useEs3) SaraviShaders.VERTEX_SHADER_ES3 else SaraviShaders.VERTEX_SHADER_ES2
            val fsSrc = if (useEs3) SaraviShaders.FRAGMENT_SHADER_ES3 else SaraviShaders.FRAGMENT_SHADER_ES2
            val ok = initProgram(vsSrc, fsSrc)
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, pbuf)
            ok
        } catch (t: Throwable) {
            Log.e(TAG, "tryInitGl(es3=$useEs3) error: ${t.message}")
            false
        }
    }

    private fun chooseConfig(renderableBit: Int, includeRecordable: Boolean): EGLConfig? {
        val attribs = if (includeRecordable) {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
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
            Log.e(TAG, "Shader link error: ${GLES20.glGetProgramInfoLog(prog)}")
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
        uPortraitLightLoc = GLES20.glGetUniformLocation(program, "uPortraitLight")
        uFocusPeakingLoc = GLES20.glGetUniformLocation(program, "uFocusPeaking")
        return true
    }

    private fun initOesTexture() {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        oesTextureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        cameraSurfaceTexture = SurfaceTexture(oesTextureId).apply {
            setOnFrameAvailableListener({ st -> renderFrame(st) }, glHandler)
        }
    }

    private fun renderFrame(st: SurfaceTexture) {
        if (!initialized.get() || previewEglSurface === EGL14.EGL_NO_SURFACE || program == 0) return
        try {
            if (!EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) return
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)

            val s = renderState
            drawPass(previewWidth, previewHeight, s)
            EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
            onFrameRendered?.invoke()

            if (encoderEglSurface !== EGL14.EGL_NO_SURFACE) {
                val baseTsNs = st.timestamp
                if (EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)) {
                    drawPass(encoderWidth, encoderHeight, s)
                    EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, baseTsNs)
                    EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)

                    // Optional 60fps temporal pacing when sensor delivers 30fps
                    if (pace60FpsEncoder) {
                        glHandler.postDelayed({
                            try {
                                if (encoderEglSurface !== EGL14.EGL_NO_SURFACE &&
                                    EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
                                ) {
                                    drawPass(encoderWidth, encoderHeight, renderState)
                                    EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, baseTsNs + 16_666_666L)
                                    EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
                                }
                            } catch (_: Throwable) {
                            }
                        }, 16L)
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
        if (uPortraitLightLoc >= 0) GLES20.glUniform1f(uPortraitLightLoc, s.portraitLight)
        if (uFocusPeakingLoc >= 0) GLES20.glUniform1f(uFocusPeakingLoc, if (s.focusPeaking) 1f else 0f)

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
            Log.e(TAG, "Shader compile error ($type): ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun destroyEglObjects() {
        try {
            cameraSurfaceTexture?.release()
            cameraSurfaceTexture = null
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
            if (encoderEglSurface !== EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (previewEglSurface !== EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
                previewEglSurface = EGL14.EGL_NO_SURFACE
            }
            previewWindowSurface?.release()
            previewWindowSurface = null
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
            destroyEglObjects()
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
