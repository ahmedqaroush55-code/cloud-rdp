package com.cloudrdp.app.session

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import com.cloudrdp.input.GestureEffect
import com.cloudrdp.input.GestureStateMachine
import com.cloudrdp.input.InteractionMode
import com.cloudrdp.input.RdpScancodes
import com.cloudrdp.input.TouchAction
import com.cloudrdp.input.TouchPointer
import com.cloudrdp.input.ViewportTransform
import com.cloudrdp.nativeengine.VideoPipelineMode

data class OverlayPointerUiState(
    val screenX: Float = 0f,
    val screenY: Float = 0f,
    val rdpX: Int = 640,
    val rdpY: Int = 360,
    val zoomScale: Float = 1.0f,
    val loupeVisible: Boolean = false,
    val loupeFingerX: Float = 0f,
    val loupeFingerY: Float = 0f,
)

/**
 * OpenGL ES 2.0 [GLSurfaceView] integrating [RdpGlRenderer], [GestureStateMachine]
 * (Trackpad acceleration, Direct Touch inverse matrix, GPU pinch-to-zoom, double-tap drag,
 * 2-finger wheel scroll, 3-finger keyboard toggle, optional magnifier loupe),
 * dynamic `DISP` resize detection, and raw no-suggestions [InputConnection].
 */
@SuppressLint("ViewConstructor")
class RdpGlSurfaceView(
    context: Context,
    onCodecSurfaceReady: (Surface) -> Unit,
    onCodecSurfaceReleased: (Surface, () -> Unit) -> Unit,
    videoModeProvider: () -> VideoPipelineMode,
    uploadSoftwareTexture: (texId: Int) -> Boolean,
    private val onViewportSizeChanged: (widthPx: Int, heightPx: Int) -> Unit,
    private val onGestureEffect: (GestureEffect) -> Unit,
    private val onOverlayStateChanged: (OverlayPointerUiState) -> Unit,
    private val onScancodeKey: (code: Int, extended: Boolean, down: Boolean) -> Unit,
    private val onCommitUnicodeText: (CharSequence) -> Unit,
) : GLSurfaceView(context) {

    @Volatile
    var desktopWidth: Int = 1280

    @Volatile
    var desktopHeight: Int = 720

    val glRenderer: RdpGlRenderer
    private val gestureMachine: GestureStateMachine
    private var softKeyboardVisible: Boolean = false
    private var loupeState = OverlayPointerUiState()

    private val longPressRunnable = Runnable {
        val effects = gestureMachine.onLongPressTimeout(SystemClock.uptimeMillis())
        dispatchEffects(effects)
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setEGLContextClientVersion(2)
        preserveEGLContextOnPause = true

        val vc = ViewConfiguration.get(context)
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        gestureMachine = GestureStateMachine(
            touchSlopPx = vc.scaledTouchSlop.toFloat(),
            doubleTapSlopPx = vc.scaledDoubleTapSlop.toFloat(),
            pinchSlopPx = 22f * density,
            pixelsPerWheelStep = 24f * density,
            densityScale = density,
        )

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

    fun syncGestureSettings(
        mode: InteractionMode,
        magnifierEnabled: Boolean,
        deskW: Int,
        deskH: Int,
    ) {
        gestureMachine.interactionMode = mode
        gestureMachine.magnifierEnabled = magnifierEnabled
        if (deskW != desktopWidth || deskH != desktopHeight) {
            desktopWidth = deskW
            desktopHeight = deskH
            gestureMachine.updateGeometry(width, height, deskW, deskH)
            publishPointerOverlay()
            requestRender()
        } else {
            gestureMachine.updateGeometry(width, height, deskW, deskH)
        }
    }

    fun resetViewportZoom() {
        val effect = gestureMachine.resetViewportZoom()
        dispatchEffects(listOf(effect))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        gestureMachine.updateGeometry(w, h, desktopWidth, desktopHeight)
        publishPointerOverlay()
        if (w > 0 && h > 0 && (w != oldw || h != oldh)) {
            onViewportSizeChanged(w, h)
            requestRender()
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPressRunnable)
        // GLSurfaceView.onDetachedFromWindow() stops and joins the GLThread. Only after that is it
        // safe to release the SurfaceTexture/Surface that onDrawFrame() may still be touching.
        super.onDetachedFromWindow()
        glRenderer.releaseResources()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val touchAction = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> TouchAction.DOWN
            MotionEvent.ACTION_POINTER_DOWN -> TouchAction.POINTER_DOWN
            MotionEvent.ACTION_MOVE -> TouchAction.MOVE
            MotionEvent.ACTION_POINTER_UP -> TouchAction.POINTER_UP
            MotionEvent.ACTION_UP -> TouchAction.UP
            MotionEvent.ACTION_CANCEL -> TouchAction.CANCEL
            else -> return super.onTouchEvent(event)
        }

        if (touchAction == TouchAction.DOWN) {
            requestFocus()
            if (gestureMachine.magnifierEnabled) {
                removeCallbacks(longPressRunnable)
                postDelayed(longPressRunnable, gestureMachine.longPressTimeoutMs + 10L)
            }
        } else if (touchAction != TouchAction.MOVE ||
            gestureMachine.currentState != GestureStateMachine.State.ONE_FINGER_TAP_CANDIDATE
        ) {
            removeCallbacks(longPressRunnable)
        }

        val pointers = ArrayList<TouchPointer>(event.pointerCount)
        for (i in 0 until event.pointerCount) {
            pointers.add(
                TouchPointer(
                    id = event.getPointerId(i),
                    x = event.getX(i),
                    y = event.getY(i),
                ),
            )
        }

        val effects = gestureMachine.onTouchEvent(
            action = touchAction,
            pointers = pointers,
            eventTimeMs = event.eventTime,
        )
        dispatchEffects(effects)
        return true
    }

    private fun dispatchEffects(effects: List<GestureEffect>) {
        var pointerMovedOrZoomed = false
        for (effect in effects) {
            when (effect) {
                is GestureEffect.ViewportChanged -> {
                    val t: ViewportTransform = effect.transform
                    glRenderer.setViewportTransform(t.scale, t.txNdc, t.tyNdc)
                    pointerMovedOrZoomed = true
                    onGestureEffect(effect)
                }

                is GestureEffect.ToggleSoftKeyboard -> {
                    toggleSoftKeyboard()
                    onGestureEffect(effect)
                }

                is GestureEffect.MagnifierLoupe -> {
                    loupeState = loupeState.copy(
                        loupeVisible = effect.visible,
                        loupeFingerX = effect.fingerScreenX,
                        loupeFingerY = effect.fingerScreenY,
                        rdpX = effect.rdpX,
                        rdpY = effect.rdpY,
                    )
                    pointerMovedOrZoomed = true
                    onGestureEffect(effect)
                }

                is GestureEffect.MovePointer -> {
                    pointerMovedOrZoomed = true
                    onGestureEffect(effect)
                }

                else -> onGestureEffect(effect)
            }
        }
        if (pointerMovedOrZoomed) {
            publishPointerOverlay()
        }
    }

    private fun publishPointerOverlay() {
        val transform = gestureMachine.viewportTransform
        val (scrX, scrY) = transform.mapRdpToScreen(
            rdpX = gestureMachine.cursorX,
            rdpY = gestureMachine.cursorY,
            viewWidth = width.coerceAtLeast(1),
            viewHeight = height.coerceAtLeast(1),
            desktopWidth = desktopWidth,
            desktopHeight = desktopHeight,
        )
        loupeState = loupeState.copy(
            screenX = scrX,
            screenY = scrY,
            rdpX = gestureMachine.cursorX,
            rdpY = gestureMachine.cursorY,
            zoomScale = transform.scale,
        )
        onOverlayStateChanged(loupeState)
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

    fun toggleSoftKeyboard() {
        if (softKeyboardVisible) {
            hideSoftKeyboard()
        } else {
            showSoftKeyboard()
        }
    }

    fun showSoftKeyboard() {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        softKeyboardVisible = true
    }

    fun hideSoftKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
        softKeyboardVisible = false
    }
}
