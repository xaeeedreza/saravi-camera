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
 * Full EGL14 + OpenGL ES 3.0 rendering engine replacing default SurfaceProcessor.
 * Renders the live camera OES texture through Saravi's Cinematic Bokeh + Photographic Styles
 * + CAS Zoom Sharpen + Action Stabilization shaders into BOTH:
 *   1. The on-screen Preview Surface
 *   2. The optional high-bitrate MediaCodec Video Recorder Input Surface
 */
class SaraviGlEngine {

    data class RenderState(
        val shaderZoom: Float = 1.0f,
        val stabOffsetX: Float = 0.0f,
        val stabOffsetY: Float = 0.0f,
        val actionCrop: Float = 1.0f,
        val mirrorX: Boolean = false,
        val styleTone: Float = 0.0f,
        val styleColor: Float = 0.0f,
        val styleWarmth: Float = 0.0f,
        val isLogFlat: Boolean = false,
        val isMono: Boolean = false,
        val bokehStrength: Float = 0.0f,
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

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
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

    private var onFrameReadyCallback: ((SurfaceTexture) -> Unit)? = null

    private val quadVertices: FloatBuffer = ByteBuffer.allocateDirect(QUAD_COORDS.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(QUAD_COORDS); position(0)
        }
    private val quadTexCoords: FloatBuffer = ByteBuffer.allocateDirect(TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(TEX_COORDS); position(0)
        }

    // Uniform/Attribute handles
    private var aPositionLoc = 0
    private var aTexCoordLoc = 0
    private var uStMatrixLoc = 0
    private var uShaderZoomLoc = 0
    private var uStabOffsetLoc = 0
    private var uActionCropLoc = 0
    private var uMirrorXLoc = 0
    private var uCameraTexLoc = 0
    private var uTexelSizeLoc = 0
    private var uStyleToneLoc = 0
    private var uStyleColorLoc = 0
    private var uStyleWarmthLoc = 0
    private var uIsLogFlatLoc = 0
    private var uIsMonoLoc = 0
    private var uBokehStrengthLoc = 0
    private var uFocusPointLoc = 0
    private var uFocusRadiiLoc = 0
    private var uPortraitLightLoc = 0
    private var uFocusPeakingLoc = 0

    fun attachPreviewSurface(
        surface: Surface,
        width: Int,
        height: Int,
        onReady: (SurfaceTexture) -> Unit
    ) {
        onFrameReadyCallback = onReady
        glHandler.post {
            previewWidth = width.coerceAtLeast(1)
            previewHeight = height.coerceAtLeast(1)
            if (!initialized.get()) {
                initEgl()
                initProgram()
                initOesTexture()
                initialized.set(true)
            }
            if (previewEglSurface !== EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            }
            val attribs = intArrayOf(EGL14.EGL_NONE)
            previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0)
            EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
            cameraSurfaceTexture?.let { onFrameReadyCallback?.invoke(it) }
        }
    }

    fun updatePreviewSize(width: Int, height: Int) {
        previewWidth = width.coerceAtLeast(1)
        previewHeight = height.coerceAtLeast(1)
    }

    fun attachEncoderSurface(surface: Surface?, width: Int = 1080, height: Int = 1920) {
        glHandler.post {
            if (encoderEglSurface !== EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (surface != null && initialized.get()) {
                encoderWidth = width.coerceAtLeast(1)
                encoderHeight = height.coerceAtLeast(1)
                val attribs = intArrayOf(EGL14.EGL_NONE)
                encoderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0)
            }
        }
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
        eglConfig = configs[0] ?: error("No suitable EGLConfig found")

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)

        // Bind a temporary pbuffer so shader compilation always has a current context
        val pbuf = EGL14.eglCreatePbufferSurface(
            eglDisplay, eglConfig, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        EGL14.eglMakeCurrent(eglDisplay, pbuf, pbuf, eglContext)
    }

    private fun initProgram() {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, SaraviShaders.VERTEX_SHADER)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, SaraviShaders.FRAGMENT_SHADER)
        program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(program)
            Log.e(TAG, "Shader link error: $log")
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)

        aPositionLoc = GLES30.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES30.glGetAttribLocation(program, "aTexCoord")
        uStMatrixLoc = GLES30.glGetUniformLocation(program, "uStMatrix")
        uShaderZoomLoc = GLES30.glGetUniformLocation(program, "uShaderZoom")
        uStabOffsetLoc = GLES30.glGetUniformLocation(program, "uStabOffset")
        uActionCropLoc = GLES30.glGetUniformLocation(program, "uActionCrop")
        uMirrorXLoc = GLES30.glGetUniformLocation(program, "uMirrorX")
        uCameraTexLoc = GLES30.glGetUniformLocation(program, "uCameraTex")
        uTexelSizeLoc = GLES30.glGetUniformLocation(program, "uTexelSize")
        uStyleToneLoc = GLES30.glGetUniformLocation(program, "uStyleTone")
        uStyleColorLoc = GLES30.glGetUniformLocation(program, "uStyleColor")
        uStyleWarmthLoc = GLES30.glGetUniformLocation(program, "uStyleWarmth")
        uIsLogFlatLoc = GLES30.glGetUniformLocation(program, "uIsLogFlat")
        uIsMonoLoc = GLES30.glGetUniformLocation(program, "uIsMono")
        uBokehStrengthLoc = GLES30.glGetUniformLocation(program, "uBokehStrength")
        uFocusPointLoc = GLES30.glGetUniformLocation(program, "uFocusPoint")
        uFocusRadiiLoc = GLES30.glGetUniformLocation(program, "uFocusRadii")
        uPortraitLightLoc = GLES30.glGetUniformLocation(program, "uPortraitLight")
        uFocusPeakingLoc = GLES30.glGetUniformLocation(program, "uFocusPeaking")
    }

    private fun initOesTexture() {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        oesTextureId = tex[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        cameraSurfaceTexture = SurfaceTexture(oesTextureId).apply {
            setOnFrameAvailableListener({ st -> renderFrame(st) }, glHandler)
        }
    }

    private fun renderFrame(st: SurfaceTexture) {
        if (!initialized.get() || previewEglSurface === EGL14.EGL_NO_SURFACE) return
        try {
            EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)

            val s = renderState
            drawPass(previewWidth, previewHeight, s)
            EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)

            if (encoderEglSurface !== EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
                drawPass(encoderWidth, encoderHeight, s)
                EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, st.timestamp)
                EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
            }
        } catch (e: Exception) {
            Log.w(TAG, "renderFrame skipped: ${e.message}")
        }
    }

    private fun drawPass(width: Int, height: Int, s: RenderState) {
        GLES30.glViewport(0, 0, width, height)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(uCameraTexLoc, 0)

        GLES30.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
        GLES30.glUniform1f(uShaderZoomLoc, s.shaderZoom)
        GLES30.glUniform2f(uStabOffsetLoc, s.stabOffsetX, s.stabOffsetY)
        GLES30.glUniform1f(uActionCropLoc, s.actionCrop)
        GLES30.glUniform1f(uMirrorXLoc, if (s.mirrorX) 1f else 0f)
        GLES30.glUniform2f(uTexelSizeLoc, 1f / width.toFloat(), 1f / height.toFloat())
        GLES30.glUniform1f(uStyleToneLoc, s.styleTone)
        GLES30.glUniform1f(uStyleColorLoc, s.styleColor)
        GLES30.glUniform1f(uStyleWarmthLoc, s.styleWarmth)
        GLES30.glUniform1f(uIsLogFlatLoc, if (s.isLogFlat) 1f else 0f)
        GLES30.glUniform1f(uIsMonoLoc, if (s.isMono) 1f else 0f)
        GLES30.glUniform1f(uBokehStrengthLoc, s.bokehStrength)
        GLES30.glUniform2f(uFocusPointLoc, s.focusX, 1f - s.focusY)
        GLES30.glUniform2f(uFocusRadiiLoc, s.focusRadiusX, s.focusRadiusY)
        GLES30.glUniform1f(uPortraitLightLoc, s.portraitLight)
        GLES30.glUniform1f(uFocusPeakingLoc, if (s.focusPeaking) 1f else 0f)

        GLES30.glEnableVertexAttribArray(aPositionLoc)
        GLES30.glVertexAttribPointer(aPositionLoc, 2, GLES30.GL_FLOAT, false, 0, quadVertices)
        GLES30.glEnableVertexAttribArray(aTexCoordLoc)
        GLES30.glVertexAttribPointer(aTexCoordLoc, 2, GLES30.GL_FLOAT, false, 0, quadTexCoords)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(aPositionLoc)
        GLES30.glDisableVertexAttribArray(aTexCoordLoc)
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Shader compile error ($type): ${GLES30.glGetShaderInfoLog(shader)}")
        }
        return shader
    }

    fun release() {
        glHandler.post {
            cameraSurfaceTexture?.release()
            cameraSurfaceTexture = null
            if (encoderEglSurface !== EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (previewEglSurface !== EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
                previewEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext !== EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
            initialized.set(false)
            glThread.quitSafely()
        }
    }

    companion object {
        private const val TAG = "SaraviGlEngine"
        private const val EGL_RECORDABLE_ANDROID = 0x3142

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
