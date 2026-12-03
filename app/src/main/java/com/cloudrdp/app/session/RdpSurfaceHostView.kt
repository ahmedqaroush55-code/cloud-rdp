package com.cloudrdp.app.session

import android.annotation.SuppressLint
import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import com.cloudrdp.input.RdpScancodes
import com.cloudrdp.input.ViewportCoordinateMapper
import kotlin.math.hypot

/**
 * Hardware-composited [SurfaceView] backing the native FreeRDP `ANativeWindow` surface,
 * paired with a no-suggestions raw [InputConnection] and touch-to-RDP coordinate dispatch.
 */
@SuppressLint("ViewConstructor")
class RdpSurfaceHostView(
    context: Context,
    private val onSurfaceReady: (Surface) -> Unit,
    private val onSurfaceDestroyedCallback: () -> Unit,
    private val onSingleTapClick: (rdpX: Int, rdpY: Int) -> Unit,
    private val onPointerMove: (rdpX: Int, rdpY: Int) -> Unit,
    private val onScancodeKey: (code: Int, extended: Boolean, down: Boolean) -> Unit,
    private val onCommitUnicodeText: (CharSequence) -> Unit,
) : SurfaceView(context), SurfaceHolder.Callback {

    var desktopWidth: Int = 1280
        set(value) {
            if (field != value && value > 0) {
                field = value
                requestLayout()
            }
        }

    var desktopHeight: Int = 720
        set(value) {
            if (field != value && value > 0) {
                field = value
                requestLayout()
            }
        }

    private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var isDragging: Boolean = false

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        holder.addCallback(this)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availW = MeasureSpec.getSize(widthMeasureSpec)
        val availH = MeasureSpec.getSize(heightMeasureSpec)
        if (availW <= 0 || availH <= 0 || desktopWidth <= 0 || desktopHeight <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val fitted = ViewportCoordinateMapper.computeFittedViewport(
            viewWidth = availW,
            viewHeight = availH,
            desktopWidth = desktopWidth,
            desktopHeight = desktopHeight,
        )
        setMeasuredDimension(
            fitted.drawnWidth.toInt().coerceAtLeast(1),
            fitted.drawnHeight.toInt().coerceAtLeast(1),
        )
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        onSurfaceReady(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        onSurfaceReady(holder.surface)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        onSurfaceDestroyedCallback()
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
