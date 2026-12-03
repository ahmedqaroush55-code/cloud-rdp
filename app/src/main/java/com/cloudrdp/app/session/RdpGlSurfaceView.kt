package com.cloudrdp.app.session

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLSurfaceView
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import com.cloudrdp.input.RdpScancodes
import com.cloudrdp.input.ViewportCoordinateMapper
import com.cloudrdp.nativeengine.VideoPipelineMode
import kotlin.math.hypot

/**
 * OpenGL ES 2.0 [GLSurfaceView] hosting [RdpGlRenderer] (`RENDERMODE_WHEN_DIRTY`),
 * dynamic `DISP` viewport change detection (rotation / soft-keyboard open-close),
 * raw no-suggestions [InputConnection], and touch dispatch.
 */
@SuppressLint("ViewConstructor")
class RdpGlSurfaceView(
    context: Context,
    onCodecSurfaceReady: (Surface) -> Unit,
    onCodecSurfaceReleased: () -> Unit,
    videoModeProvider: () -> VideoPipelineMode,
    uploadSoftwareTexture: (texId: Int) -> Boolean,
    private val onViewportSizeChanged: (widthPx: Int, heightPx: Int) -> Unit,
    private val onSingleTapClick: (rdpX: Int, rdpY: Int) -> Unit,
    private val onPointerMove: (rdpX: Int, rdpY: Int) -> Unit,
    private val onScancodeKey: (code: Int, extended: Boolean, down: Boolean) -> Unit,
    private val onCommitUnicodeText: (CharSequence) -> Unit,
) : GLSurfaceView(context) {

    @Volatile
    var desktopWidth: Int = 1280

    @Volatile
    var desktopHeight: Int = 720

    val glRenderer: RdpGlRenderer

    private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var isDragging: Boolean = false

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setEGLContextClientVersion(2)
        preserveEGLContextOnPause = true

        glRenderer = RdpGlRenderer(
            onRequestRender = { requestRender() },
            onCodecSurfaceReady = onCodecSurfaceReady,
            onCodecSurfaceReleased = onCodecSurfaceReleased,
            videoModeProvider = videoModeProvider,
            desktopSizeProvider = { desktopWidth to desktopHeight },
            uploadSoftwareTexture = uploadSoftwareTexture,
        )
        setRenderer(glRenderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && (w != oldw || h != oldh)) {
            onViewportSizeChanged(w, h)
            requestRender()
        }
    }

    override fun onDetachedFromWindow() {
        glRenderer.releaseResources()
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.pointerCount > 1) {
            return true
        }
        val pt = ViewportCoordinateMapper.mapTouchToDesktop(
            touchX = event.x,
            touchY = event.y,
            viewWidth = width,
            viewHeight = height,
            desktopWidth = desktopWidth,
            desktopHeight = desktopHeight,
        )
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestFocus()
                downX = event.x
                downY = event.y
                isDragging = false
                onPointerMove(pt.x, pt.y)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDragging && hypot(event.x - downX, event.y - downY) > touchSlop) {
                    isDragging = true
                }
                if (isDragging) {
                    onPointerMove(pt.x, pt.y)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!isDragging) {
                    onSingleTapClick(pt.x, pt.y)
                } else {
                    onPointerMove(pt.x, pt.y)
                }
                isDragging = false
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType =
            InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        outAttrs.imeOptions =
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                EditorInfo.IME_ACTION_NONE

        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!text.isNullOrEmpty()) {
                    if (text.length == 1 && text[0] == '\n') {
                        tapScancode(RdpScancodes.ENTER.code, RdpScancodes.ENTER.extended)
                    } else {
                        onCommitUnicodeText(text)
                    }
                }
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceAtLeast(0)) {
                    tapScancode(RdpScancodes.BACKSPACE.code, RdpScancodes.BACKSPACE.extended)
                }
                repeat(afterLength.coerceAtLeast(0)) {
                    tapScancode(RdpScancodes.DELETE.code, RdpScancodes.DELETE.extended)
                }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                return handleAndroidKeyEvent(event)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            return super.onKeyDown(keyCode, event)
        }
        return handleAndroidKeyEvent(event) || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            return super.onKeyUp(keyCode, event)
        }
        return handleAndroidKeyEvent(event) || super.onKeyUp(keyCode, event)
    }

    private fun handleAndroidKeyEvent(event: KeyEvent): Boolean {
        val mapped = RdpScancodes.fromAndroidKeyCode(event.keyCode)
        if (mapped != null) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> onScancodeKey(mapped.code, mapped.extended, true)
                KeyEvent.ACTION_UP -> onScancodeKey(mapped.code, mapped.extended, false)
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.unicodeChar != 0) {
            val chars = String(Character.toChars(event.unicodeChar))
            onCommitUnicodeText(chars)
            return true
        }
        return false
    }

    private fun tapScancode(code: Int, extended: Boolean) {
        onScancodeKey(code, extended, true)
        onScancodeKey(code, extended, false)
    }

    fun showSoftKeyboard() {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun hideSoftKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }
}
