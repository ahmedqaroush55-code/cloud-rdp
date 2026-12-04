package com.cloudrdp.app.session

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.Log
import android.view.Surface
import com.cloudrdp.app.CrashDiagnostics
import com.cloudrdp.input.ViewportCoordinateMapper
import com.cloudrdp.nativeengine.VideoPipelineMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.roundToInt

/**
 * Dual-path OpenGL ES 2.0 renderer:
 * 1. Zero-copy hardware H.264 path via `GL_TEXTURE_EXTERNAL_OES` (`SurfaceTexture` fed by NDK `AMediaCodec`).
 * 2. Automatic software/RFX fallback path via `GL_TEXTURE_2D` uploaded directly from native C++ memory.
 *
 * Applies [uViewportMatrix] on GPU so real-time pinch-to-zoom and panning run at 60fps with zero CPU cost.
 */
class RdpGlRenderer(
    private val appContext: Context,
    private val onRequestRender: () -> Unit,
    private val onCodecSurfaceReady: (Surface) -> Unit,
    /**
     * Invoked with the old producer [Surface] and a callback that releases the consumer
     * [SurfaceTexture]. The receiver must detach the surface from native code first and only
     * then release both, so `Surface.release()` never races `ANativeWindow_fromSurface`.
     */
    private val onCodecSurfaceReleased: (Surface, () -> Unit) -> Unit,
    private val videoModeProvider: () -> VideoPipelineMode,
    private val desktopSizeProvider: () -> Pair<Int, Int>,
    private val uploadSoftwareTexture: (texId: Int) -> Boolean,
    private val onFatalGlError: (String) -> Unit,
) : GLSurfaceView.Renderer {

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_COORDS)
            position(0)
        }

    private val quadTexCoords: FloatBuffer = ByteBuffer
        .allocateDirect(TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(TEX_COORDS)
            position(0)
        }

    private val viewportMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val oesTexMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val swFlipTexMatrix = FloatArray(16).apply {
        Matrix.setIdentityM(this, 0)
        // Flip V (v' = 1.0 - v) because top-down GDI scanline 0 maps to top of screen
        Matrix.translateM(this, 0, 0f, 1f, 0f)
        Matrix.scaleM(this, 0, 1f, -1f, 1f)
    }

    private val oesFrameAvailable = AtomicBoolean(false)

    @Volatile
    private var fatalReported = false

    private var surfaceWidth: Int = 1
    private var surfaceHeight: Int = 1

    private var oesProgram: Int = 0
    private var swProgram: Int = 0
    private var oesTexId: Int = 0
    private var swTexId: Int = 0
    private var hasValidSwTexture: Boolean = false

    private var surfaceTexture: SurfaceTexture? = null
    private var codecSurface: Surface? = null

    private val matrixLock = Any()
    private val pendingViewportMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

    private fun reportFatalOnce(where: String, t: Throwable) {
        Log.e("RdpGlRenderer", "GL failure in $where", t)
        CrashDiagnostics.breadcrumb(appContext, "gl:ERROR:$where:${t::class.java.simpleName}:${t.message}")
        if (!fatalReported) {
            fatalReported = true
            runCatching { onFatalGlError("$where: ${t::class.java.simpleName}: ${t.message}") }
        }
    }

    private fun safeRoundPx(value: Float, fallback: Int = 0): Int =
        if (!value.isNaN() && value.isFinite()) value.roundToInt() else fallback

    /**
     * Updates the GPU 2D zoom/pan transformation matrix (thread-safe).
     */
    fun setViewportTransform(scale: Float, translateXNorm: Float, translateYNorm: Float) {
        synchronized(matrixLock) {
            Matrix.setIdentityM(pendingViewportMatrix, 0)
            Matrix.translateM(pendingViewportMatrix, 0, translateXNorm, translateYNorm, 0f)
            Matrix.scaleM(pendingViewportMatrix, 0, scale, scale, 1f)
        }
        onRequestRender()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        CrashDiagnostics.installOnCurrentThread(appContext)
        CrashDiagnostics.breadcrumb(appContext, "gl:onSurfaceCreated:start")
        try {
            GLES20.glClearColor(0.03f, 0.05f, 0.09f, 1.0f)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)

            oesProgram = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER_OES)
            swProgram = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER_2D)

            val textures = IntArray(2)
            GLES20.glGenTextures(2, textures, 0)
            oesTexId = textures[0]
            swTexId = textures[1]
            hasValidSwTexture = false

            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR,
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR,
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE,
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE,
            )

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, swTexId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE,
            )
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D,
                GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE,
            )

            releaseCodecSurfaceInternal()
            val st = SurfaceTexture(oesTexId).apply {
                setOnFrameAvailableListener {
                    oesFrameAvailable.set(true)
                    onRequestRender()
                }
            }
            val surf = Surface(st)
            surfaceTexture = st
            codecSurface = surf
            onCodecSurfaceReady(surf)
            CrashDiagnostics.breadcrumb(appContext, "gl:onSurfaceCreated:ok")
        } catch (t: Throwable) {
            reportFatalOnce("onSurfaceCreated", t)
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        try {
            surfaceWidth = width.coerceAtLeast(1)
            surfaceHeight = height.coerceAtLeast(1)
        } catch (t: Throwable) {
            reportFatalOnce("onSurfaceChanged", t)
        }
    }

    override fun onDrawFrame(gl: GL10?) {
        try {
            GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            val st = surfaceTexture
            if (oesFrameAvailable.compareAndSet(true, false) && st != null) {
                runCatching {
                    st.updateTexImage()
                    st.getTransformMatrix(oesTexMatrix)
                }
            }

            val (deskW, deskH) = desktopSizeProvider()
            val fitted = ViewportCoordinateMapper.computeFittedViewport(
                viewWidth = surfaceWidth,
                viewHeight = surfaceHeight,
                desktopWidth = deskW,
                desktopHeight = deskH,
            )
            GLES20.glViewport(
                safeRoundPx(fitted.offsetX, 0),
                safeRoundPx(fitted.offsetY, 0),
                safeRoundPx(fitted.drawnWidth, surfaceWidth).coerceAtLeast(1),
                safeRoundPx(fitted.drawnHeight, surfaceHeight).coerceAtLeast(1),
            )

            synchronized(matrixLock) {
                System.arraycopy(pendingViewportMatrix, 0, viewportMatrix, 0, 16)
            }

            val mode = videoModeProvider()
            if (mode == VideoPipelineMode.HARDWARE_H264_OES) {
                drawQuad(
                    program = oesProgram,
                    textureTarget = GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    textureId = oesTexId,
                    texMatrix = oesTexMatrix,
                )
            } else {
                if (uploadSoftwareTexture(swTexId)) {
                    hasValidSwTexture = true
                }
                if (hasValidSwTexture) {
                    drawQuad(
                        program = swProgram,
                        textureTarget = GLES20.GL_TEXTURE_2D,
                        textureId = swTexId,
                        texMatrix = swFlipTexMatrix,
                    )
                }
            }
        } catch (t: Throwable) {
            reportFatalOnce("onDrawFrame", t)
        }
    }

    fun releaseResources() {
        releaseCodecSurfaceInternal()
    }

    private fun releaseCodecSurfaceInternal() {
        val oldSurface = codecSurface
        val oldSt = surfaceTexture
        codecSurface = null
        surfaceTexture = null
        val releaseConsumer: () -> Unit = { runCatching { oldSt?.release() } }
        if (oldSurface != null) {
            val handedOff = runCatching { onCodecSurfaceReleased(oldSurface, releaseConsumer) }.isSuccess
            if (!handedOff) {
                runCatching { oldSurface.release() }
                releaseConsumer()
            }
        } else {
            releaseConsumer()
        }
    }

    private fun drawQuad(
        program: Int,
        textureTarget: Int,
        textureId: Int,
        texMatrix: FloatArray,
    ) {
        if (program == 0 || textureId == 0) return
        GLES20.glUseProgram(program)

        val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        val texLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        val vpMatLoc = GLES20.glGetUniformLocation(program, "uViewportMatrix")
        val texMatLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        val samplerLoc = GLES20.glGetUniformLocation(program, "uTexture")

        quadVertices.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, quadVertices)

        quadTexCoords.position(0)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, quadTexCoords)

        GLES20.glUniformMatrix4fv(vpMatLoc, 1, false, viewportMatrix, 0)
        GLES20.glUniformMatrix4fv(texMatLoc, 1, false, texMatrix, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(textureTarget, textureId)
        GLES20.glUniform1i(samplerLoc, 0)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        if (vs == 0 || fs == 0) return 0
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            GLES20.glDeleteProgram(program)
            return 0
        }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    companion object {
        private val QUAD_COORDS = floatArrayOf(
            -1.0f, -1.0f,
            1.0f, -1.0f,
            -1.0f, 1.0f,
            1.0f, 1.0f,
        )

        private val TEX_COORDS = floatArrayOf(
            0.0f, 0.0f,
            1.0f, 0.0f,
            0.0f, 1.0f,
            1.0f, 1.0f,
        )

        private const val VERTEX_SHADER = """
            uniform mat4 uViewportMatrix;
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uViewportMatrix * aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """

        private const val FRAGMENT_SHADER_2D = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}
