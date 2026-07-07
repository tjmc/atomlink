package com.atomlink.aoabridge.video

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Bridges decoder output Surface to encoder input Surface with a zero-copy
 * GPU blit via EGL.
 *
 * v1: no effects, no rotation/crop, simple stretch, one render thread.
 */
class GlFrameRelay(
    private val outputWidth: Int,
    private val outputHeight: Int,
) {

    companion object {
        private const val TAG = "GlFrameRelay"
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VERTEX_SHADER =
                "attribute vec4 vPosition;\n" +
                "attribute vec2 vTexCoord;\n" +
                "uniform mat4 uTexMatrix;\n" +
                "varying vec2 vTexCoordVarying;\n" +
                "void main() {\n" +
                "    gl_Position = vPosition;\n" +
                "    vec4 tex = uTexMatrix * vec4(vTexCoord, 0.0, 1.0);\n" +
                "    vTexCoordVarying = tex.xy;\n" +
                "}\n"

        private const val FRAGMENT_SHADER =
                "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;\n" +
                "uniform samplerExternalOES uTexture;\n" +
                "varying vec2 vTexCoordVarying;\n" +
                "void main() {\n" +
                "    gl_FragColor = texture2D(uTexture, vTexCoordVarying);\n" +
                "}\n"

        private val QUAD_VERTICES = floatArrayOf(
            // x     y      u     v
            -1.0f, -1.0f,  0.0f, 0.0f,  // bottom-left
             1.0f, -1.0f,  1.0f, 0.0f,  // bottom-right
            -1.0f,  1.0f,  0.0f, 1.0f,  // top-left
             1.0f,  1.0f,  1.0f, 1.0f,  // top-right
        )
    }

    // EGL state.
    private var eglDisplay: EGLDisplay? = null
    private var eglContext: EGLContext? = null
    private var eglConfig: EGLConfig? = null
    private var eglSurface: EGLSurface? = null

    // Optional secondary EGL window surface for in-app preview (SurfaceView).
    // Owned entirely by the render thread — never touched from other threads.
    private var previewEglSurface: EGLSurface? = null
    private var previewSurfaceCurrent: Surface? = null  // render-thread-only view
    @Volatile private var previewSurfacePending: Surface? = null
    @Volatile private var previewSurfaceDirty = false   // set when pending != current

    // SurfaceTexture for decoder output.
    private var surfaceTexture: SurfaceTexture? = null
    private var decoderSurface: Surface? = null
    private var surfaceTextureId = 0

    // OpenGL program state.
    private var program = 0
    private var vPositionHandle = 0
    private var vTexCoordHandle = 0
    private var uTextureHandle = 0
    private var uTexMatrixHandle = 0
    private var vertexBuffer: ByteBuffer? = null
    private val texMatrix = FloatArray(16)

    // Render thread.
    private var renderThread: Thread? = null
    @Volatile private var running = false
    @Volatile private var frameAvailable = false

    // Stats.
    @Volatile var framesRendered = 0L

    private var inputSurface: Surface? = null

    /** Get the decoder-facing input surface (after start). */
    fun getInputSurface(): Surface? = inputSurface

    /**
     * Start the relay: create EGL context, surfaces, shaders, and render thread.
     * @param encoderSurface The encoder's input Surface to render to.
     * @return The decoder-facing Surface, or null on failure.
     */
    fun start(encoderSurface: Surface): Surface? {
        if (running) {
            Log.w(TAG, "Already running")
            return null
        }

        return try {
            // Initialize EGL.
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                throw RuntimeException("eglGetDisplay failed")
            }

            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay!!, version, 0, version, 1)) {
                throw RuntimeException("eglInitialize failed")
            }

            // Choose EGL config first.
            // Important: EGL_RECORDABLE_ANDROID is its own attribute, not a bit in EGL_SURFACE_TYPE.
            // Also request PBUFFER support because we create a temporary pbuffer surface before the
            // encoder window surface.
            val configAttrs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_BUFFER_SIZE, 24,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(
                    eglDisplay!!, configAttrs, 0,
                    configs, 0, 1,
                    numConfigs, 0
                ) || numConfigs[0] <= 0 || configs[0] == null) {
                throw RuntimeException("eglChooseConfig failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
            }
            eglConfig = configs[0]!!

            // Create EGL context (OpenGL ES 2.0).
            val ctxAttrs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE, 0,
            )
            eglContext = EGL14.eglCreateContext(
                eglDisplay!!, eglConfig!!, EGL14.EGL_NO_CONTEXT,
                ctxAttrs, 0
            )
            if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) {
                throw RuntimeException("eglCreateContext failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
            }

            // Create a temporary surface for context initialization.
            val tempSurfAttrs = intArrayOf(
                EGL14.EGL_WIDTH, 1,
                EGL14.EGL_HEIGHT, 1,
                EGL14.EGL_NONE, 0,
            )
            val tempSurface = EGL14.eglCreatePbufferSurface(
                eglDisplay!!, eglConfig!!, tempSurfAttrs, 0
            )
            if (tempSurface == null || tempSurface == EGL14.EGL_NO_SURFACE) {
                throw RuntimeException("eglCreatePbufferSurface failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
            }

            // Make context current with temp surface.
            if (!EGL14.eglMakeCurrent(eglDisplay!!, tempSurface, tempSurface, eglContext!!)) {
                throw RuntimeException("eglMakeCurrent failed: ${EGL14.eglGetError()}")
            }

            // Create SurfaceTexture + decoder Surface.
            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            surfaceTextureId = texIds[0]

            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, surfaceTextureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

            surfaceTexture = SurfaceTexture(surfaceTextureId).apply {
                setOnFrameAvailableListener { _ ->
                    frameAvailable = true
                }
            }

            decoderSurface = Surface(surfaceTexture)
            inputSurface = decoderSurface

            // Destroy temp surface.
            EGL14.eglDestroySurface(eglDisplay!!, tempSurface)

            // Create EGL window surface for encoder output.
            // For window surfaces, width/height are derived from the native window,
            // and EGL_RECORDABLE_ANDROID belongs in config selection, not here.
            val surfAttrs = intArrayOf(
                EGL14.EGL_NONE
            )

            eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay!!, eglConfig!!, encoderSurface, surfAttrs, 0
            )

            if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
                throw RuntimeException("eglCreateWindowSurface failed: ${EGL14.eglGetError()}")
            }

            // Make context current with real surface.
            if (!EGL14.eglMakeCurrent(eglDisplay!!, eglSurface!!, eglSurface!!, eglContext!!)) {
                throw RuntimeException("eglMakeCurrent failed: ${EGL14.eglGetError()}")
            }

            // Compile shaders and link program while context is current.
            initGlProgram()

            // Unbind on this thread; the render thread will own the EGL context.
            EGL14.eglMakeCurrent(
                eglDisplay!!,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )

            // Start render thread.
            running = true
            renderThread = Thread({ renderLoop() }, "GlRelayRender").apply {
                priority = Thread.MAX_PRIORITY - 2
            }
            renderThread?.start()

            Log.i(TAG, "GL relay started (${outputWidth}x${outputHeight})")
            decoderSurface
        } catch (e: Exception) {
            Log.e(TAG, "GL relay start failed", e)
            stop()
            null
        }
    }

    /**
     * Attach/detach an in-app preview SurfaceView surface. May be called from
     * any thread; the render thread picks the change up on the next tick and
     * creates or destroys a secondary EGL window surface accordingly.
     */
    fun setPreviewSurface(surface: Surface?) {
        previewSurfacePending = surface
        previewSurfaceDirty = true
    }

    /** Stop the relay and release all resources. */
    fun stop() {
        running = false
        renderThread?.interrupt()
        renderThread = null

        if (eglDisplay != null && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay!!, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (previewEglSurface != null && previewEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay!!, previewEglSurface!!)
            }
            if (eglSurface != null && eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay!!, eglSurface!!)
            }
            if (eglContext != null && eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay!!, eglContext!!)
            }
            EGL14.eglTerminate(eglDisplay!!)
        }

        decoderSurface?.release()
        decoderSurface = null
        surfaceTexture?.release()
        surfaceTexture = null
        inputSurface = null

        previewEglSurface = null
        previewSurfaceCurrent = null
        previewSurfacePending = null
        previewSurfaceDirty = false

        eglDisplay = null
        eglContext = null
        eglConfig = null
        eglSurface = null

        // Avoid issuing GL deletes on a thread without a current context.
        program = 0

        Log.i(TAG, "GL relay stopped (frames rendered: $framesRendered)")
    }

    private fun initGlProgram() {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)

        if (vs == 0 || fs == 0) {
            throw RuntimeException("Shader compilation failed")
        }

        program = GLES20.glCreateProgram()
        if (program == 0) {
            throw RuntimeException("glCreateProgram failed")
        }

        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)

        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] != GLES20.GL_TRUE) {
            throw RuntimeException("Program link failed: ${GLES20.glGetProgramInfoLog(program)}")
        }

        GLES20.glUseProgram(program)

        vPositionHandle = GLES20.glGetAttribLocation(program, "vPosition")
        vTexCoordHandle = GLES20.glGetAttribLocation(program, "vTexCoord")
        uTextureHandle = GLES20.glGetUniformLocation(program, "uTexture")
        uTexMatrixHandle = GLES20.glGetUniformLocation(program, "uTexMatrix")

        // Upload quad vertices.
        vertexBuffer = ByteBuffer.allocateDirect(QUAD_VERTICES.size * 4)
            .order(ByteOrder.nativeOrder())
        for (v in QUAD_VERTICES) {
            vertexBuffer!!.putFloat(v)
        }
        vertexBuffer!!.rewind()

        GLES20.glEnableVertexAttribArray(vPositionHandle)
        vertexBuffer!!.position(0)
        GLES20.glVertexAttribPointer(vPositionHandle, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer!!)

        vertexBuffer!!.position(8)
        GLES20.glEnableVertexAttribArray(vTexCoordHandle)
        GLES20.glVertexAttribPointer(vTexCoordHandle, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer!!)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, surfaceTextureId)
        GLES20.glUniform1i(uTextureHandle, 0)
        android.opengl.Matrix.setIdentityM(texMatrix, 0)
        GLES20.glUniformMatrix4fv(uTexMatrixHandle, 1, false, texMatrix, 0)
    }

    private fun renderLoop() {
        try {
            if (eglDisplay == null || eglSurface == null || eglContext == null) {
                Log.e(TAG, "Render loop started without EGL state")
                return
            }
            if (!EGL14.eglMakeCurrent(eglDisplay!!, eglSurface!!, eglSurface!!, eglContext!!)) {
                Log.e(TAG, "Render thread eglMakeCurrent failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                return
            }

            // Rebind GL state on the thread that owns the context.
            GLES20.glViewport(0, 0, outputWidth, outputHeight)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, surfaceTextureId)
            GLES20.glUniform1i(uTextureHandle, 0)
            GLES20.glEnableVertexAttribArray(vPositionHandle)
            vertexBuffer?.position(0)
            GLES20.glVertexAttribPointer(vPositionHandle, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
            GLES20.glEnableVertexAttribArray(vTexCoordHandle)
            vertexBuffer?.position(8)
            GLES20.glVertexAttribPointer(vTexCoordHandle, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
            GLES20.glClearColor(0f, 0f, 0f, 1f)

            while (running) {
                if (!frameAvailable) {
                    try {
                        Thread.sleep(5)
                    } catch (e: InterruptedException) {
                        break
                    }
                    continue
                }
                frameAvailable = false

                // Apply pending preview-surface change before rendering.
                if (previewSurfaceDirty) {
                    previewSurfaceDirty = false
                    val next = previewSurfacePending
                    if (next !== previewSurfaceCurrent) {
                        // Tear down old preview EGL surface, if any.
                        if (previewEglSurface != null && previewEglSurface != EGL14.EGL_NO_SURFACE) {
                            EGL14.eglMakeCurrent(
                                eglDisplay!!, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, eglContext!!
                            )
                            EGL14.eglDestroySurface(eglDisplay!!, previewEglSurface!!)
                            previewEglSurface = null
                            // Restore encoder EGL surface as current.
                            EGL14.eglMakeCurrent(eglDisplay!!, eglSurface!!, eglSurface!!, eglContext!!)
                        }
                        previewSurfaceCurrent = next
                        if (next != null && next.isValid && eglConfig != null) {
                            try {
                                val previewAttrs = intArrayOf(EGL14.EGL_NONE)
                                previewEglSurface = EGL14.eglCreateWindowSurface(
                                    eglDisplay!!, eglConfig!!, next, previewAttrs, 0
                                )
                                if (previewEglSurface == null || previewEglSurface == EGL14.EGL_NO_SURFACE) {
                                    Log.w(TAG, "Preview eglCreateWindowSurface failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                                    previewEglSurface = null
                                } else {
                                    Log.i(TAG, "Preview EGL surface attached")
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "Preview EGL attach failed", e)
                                previewEglSurface = null
                            }
                        } else if (next == null) {
                            Log.i(TAG, "Preview EGL surface detached")
                        }
                    }
                }

                try {
                    surfaceTexture?.updateTexImage()
                    surfaceTexture?.getTransformMatrix(texMatrix)
                    var timestamp = surfaceTexture?.timestamp ?: 0
                    if (timestamp == 0L) {
                        timestamp = System.nanoTime()
                    }

                    // ── Draw #1: encoder input surface (RTSP path) ──
                    if (!EGL14.eglMakeCurrent(eglDisplay!!, eglSurface!!, eglSurface!!, eglContext!!)) {
                        Log.w(TAG, "eglMakeCurrent(encoder) failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                    }
                    GLES20.glUniformMatrix4fv(uTexMatrixHandle, 1, false, texMatrix, 0)
                    GLES20.glViewport(0, 0, outputWidth, outputHeight)
                    GLES20.glUseProgram(program)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, surfaceTextureId)
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    EGLExt.eglPresentationTimeANDROID(eglDisplay!!, eglSurface!!, timestamp)
                    EGL14.eglSwapBuffers(eglDisplay!!, eglSurface!!)

                    // ── Draw #2: in-app preview surface (optional) ──
                    val preview = previewEglSurface
                    if (preview != null && preview != EGL14.EGL_NO_SURFACE) {
                        if (EGL14.eglMakeCurrent(eglDisplay!!, preview, preview, eglContext!!)) {
                            val pw = IntArray(1)
                            val ph = IntArray(1)
                            EGL14.eglQuerySurface(eglDisplay!!, preview, EGL14.EGL_WIDTH, pw, 0)
                            EGL14.eglQuerySurface(eglDisplay!!, preview, EGL14.EGL_HEIGHT, ph, 0)
                            val vw = if (pw[0] > 0) pw[0] else outputWidth
                            val vh = if (ph[0] > 0) ph[0] else outputHeight
                            GLES20.glViewport(0, 0, vw, vh)
                            GLES20.glUseProgram(program)
                            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, surfaceTextureId)
                            GLES20.glUniformMatrix4fv(uTexMatrixHandle, 1, false, texMatrix, 0)
                            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                            EGL14.eglSwapBuffers(eglDisplay!!, preview)
                        } else {
                            Log.w(TAG, "eglMakeCurrent(preview) failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
                        }
                    }

                    framesRendered++
                } catch (e: Exception) {
                    Log.e(TAG, "Render error", e)
                }
            }
        } finally {
            if (eglDisplay != null) {
                EGL14.eglMakeCurrent(
                    eglDisplay!!,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
            }
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) return 0

        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)

        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            Log.e(TAG, "Shader compile failed (${if (type == GLES20.GL_VERTEX_SHADER) "VS" else "FS"}): " +
                GLES20.glGetShaderInfoLog(shader))
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    val isRunning: Boolean get() = running
}
