package com.cloudrdp.input

import kotlin.math.abs
import kotlin.math.hypot

enum class TouchAction {
    DOWN,
    POINTER_DOWN,
    MOVE,
    POINTER_UP,
    UP,
    CANCEL,
}

data class TouchPointer(
    val id: Int,
    val x: Float,
    val y: Float,
)

sealed interface GestureEffect {
    data class MovePointer(val x: Int, val y: Int) : GestureEffect
    data class LeftButton(val down: Boolean, val x: Int, val y: Int) : GestureEffect
    data class RightButton(val down: Boolean, val x: Int, val y: Int) : GestureEffect

    /**
     * Smooth wheel scroll event (`deltaUnits` in FreeRDP wheel units, e.g. `+/-120` per notch
     * or fine `+/-30..120` steps; positive = up / right, negative = down / left).
     */
    data class WheelScroll(
        val horizontal: Boolean,
        val deltaUnits: Int,
        val x: Int,
        val y: Int,
    ) : GestureEffect

    data class ViewportChanged(val transform: ViewportTransform) : GestureEffect
    data object ToggleSoftKeyboard : GestureEffect

    data class MagnifierLoupe(
        val visible: Boolean,
        val fingerScreenX: Float,
        val fingerScreenY: Float,
        val rdpX: Int,
        val rdpY: Int,
    ) : GestureEffect
}

/**
 * Deterministic pure-Kotlin gesture state machine implementing:
 * - Trackpad Mode (relative velocity-accelerated pointer) & Direct Touch Mode (inverse GPU matrix)
 * - 1-finger tap -> Left Click
 * - 2-finger tap -> Right Click
 * - 1-finger double-tap + hold + drag -> Left Click Hold + Drag & Drop
 * - 2-finger vertical/horizontal drag -> Smooth Mouse Wheel / Horizontal Scroll
 * - 3-finger tap -> Toggle Soft Keyboard
 * - 2-finger pinch -> Local GPU Viewport Zoom & Pan (1.0x .. 4.0x)
 * - Optional Long-press -> Circular Magnifier Loupe above fingertip
 */
class GestureStateMachine(
    private val touchSlopPx: Float = 18f,
    private val doubleTapSlopPx: Float = 48f,
    private val pinchSlopPx: Float = 24f,
    private val tapTimeoutMs: Long = 260L,
    private val doubleTapWindowMs: Long = 300L,
    val longPressTimeoutMs: Long = 450L,
    private val pixelsPerWheelStep: Float = 28f,
    densityScale: Float = 1.0f,
) {
    enum class State {
        IDLE,
        ONE_FINGER_TAP_CANDIDATE,
        ONE_FINGER_MOVE,
        DRAG_AND_DROP,
        MAGNIFIER_ACTIVE,
        TWO_FINGER_CANDIDATE,
        TWO_FINGER_SCROLL,
        TWO_FINGER_PINCH,
        THREE_FINGER_CANDIDATE,
        CONSUMED_UNTIL_ALL_UP,
    }

    var interactionMode: InteractionMode = InteractionMode.TRACKPAD
    var magnifierEnabled: Boolean = false

    var viewWidth: Int = 1280
        private set
    var viewHeight: Int = 720
        private set
    var desktopWidth: Int = 1280
        private set
    var desktopHeight: Int = 720
        private set

    var viewportTransform: ViewportTransform = ViewportTransform.IDENTITY
        private set

    var cursorX: Int = 640
        private set
    var cursorY: Int = 360
        private set

    var currentState: State = State.IDLE
        private set

    private val accelerator = MouseAccelerator(densityScale = densityScale)

    private var gestureStartTimeMs: Long = 0L
    private var lastMoveTimeMs: Long = 0L

    private var primaryPointerId: Int = -1
    private var downScreenX: Float = 0f
    private var downScreenY: Float = 0f
    private var lastScreenX: Float = 0f
    private var lastScreenY: Float = 0f

    // Double-tap + hold + drag tracking
    private var lastSingleTapUpTimeMs: Long = -10_000L
    private var lastSingleTapX: Float = 0f
    private var lastSingleTapY: Float = 0f

    // 2-finger scroll & pinch tracking
    private var initialSpanPx: Float = 0f
    private var lastSpanPx: Float = 0f
    private var initialMidX: Float = 0f
    private var initialMidY: Float = 0f
    private var lastMidX: Float = 0f
    private var lastMidY: Float = 0f
    private var scrollRemX: Float = 0f
    private var scrollRemY: Float = 0f

    // 3-finger tap tracking
    private var threeFingerInitialMidX: Float = 0f
    private var threeFingerInitialMidY: Float = 0f
    private var threeFingerMovedTooFar: Boolean = false

    fun updateGeometry(
        viewWidth: Int,
        viewHeight: Int,
        desktopWidth: Int,
        desktopHeight: Int,
    ) {
        if (viewWidth > 0) this.viewWidth = viewWidth
        if (viewHeight > 0) this.viewHeight = viewHeight
        if (desktopWidth > 0 && desktopHeight > 0) {
            val firstInit = (this.desktopWidth != desktopWidth || this.desktopHeight != desktopHeight)
            this.desktopWidth = desktopWidth
            this.desktopHeight = desktopHeight
            cursorX = cursorX.coerceIn(0, desktopWidth - 1)
            cursorY = cursorY.coerceIn(0, desktopHeight - 1)
            if (firstInit && cursorX == 0 && cursorY == 0) {
                cursorX = desktopWidth / 2
                cursorY = desktopHeight / 2
            }
        }
    }

    fun resetViewportZoom(): GestureEffect.ViewportChanged {
        viewportTransform = ViewportTransform.IDENTITY
        return GestureEffect.ViewportChanged(viewportTransform)
    }

    fun onLongPressTimeout(nowMs: Long): List<GestureEffect> {
        if (!magnifierEnabled) return emptyList()
        if (currentState != State.ONE_FINGER_TAP_CANDIDATE) return emptyList()
        if (nowMs - gestureStartTimeMs < longPressTimeoutMs) return emptyList()

        currentState = State.MAGNIFIER_ACTIVE
        val effects = mutableListOf<GestureEffect>()
        if (interactionMode == InteractionMode.DIRECT_TOUCH) {
            val mapped = mapDirectTouch(lastScreenX, lastScreenY)
            cursorX = mapped.x
            cursorY = mapped.y
            effects += GestureEffect.MovePointer(cursorX, cursorY)
        }
        effects += GestureEffect.MagnifierLoupe(
            visible = true,
            fingerScreenX = lastScreenX,
            fingerScreenY = lastScreenY,
            rdpX = cursorX,
            rdpY = cursorY,
        )
        return effects
    }

    fun onTouchEvent(
        action: TouchAction,
        pointers: List<TouchPointer>,
        eventTimeMs: Long,
    ): List<GestureEffect> {
        if (pointers.isEmpty() && action != TouchAction.CANCEL) {
            return emptyList()
        }
        val effects = mutableListOf<GestureEffect>()

        when (action) {
            TouchAction.DOWN -> handleFirstFingerDown(pointers.first(), eventTimeMs, effects)
            TouchAction.POINTER_DOWN -> handleAdditionalFingerDown(pointers, eventTimeMs, effects)
            TouchAction.MOVE -> handleMove(pointers, eventTimeMs, effects)
            TouchAction.POINTER_UP -> handlePointerUp(pointers, eventTimeMs, effects)
            TouchAction.UP -> handleAllFingersUp(pointers.firstOrNull(), eventTimeMs, effects)
            TouchAction.CANCEL -> handleCancel(effects)
        }

        return effects
    }

    private fun handleFirstFingerDown(
        p: TouchPointer,
        eventTimeMs: Long,
        effects: MutableList<GestureEffect>,
    ) {
        accelerator.resetRemainders()
        primaryPointerId = p.id
        gestureStartTimeMs = eventTimeMs
        lastMoveTimeMs = eventTimeMs
        downScreenX = p.x
        downScreenY = p.y
        lastScreenX = p.x
        lastScreenY = p.y

        val dtSinceTap = eventTimeMs - lastSingleTapUpTimeMs
        val distFromTap = hypot(p.x - lastSingleTapX, p.y - lastSingleTapY)

        if (dtSinceTap in 0L..doubleTapWindowMs && distFromTap <= doubleTapSlopPx) {
            // Double-tap + hold (+ optional drag): lock LMB down immediately!
            lastSingleTapUpTimeMs = -10_000L
            currentState = State.DRAG_AND_DROP
            if (interactionMode == InteractionMode.DIRECT_TOUCH) {
                val mapped = mapDirectTouch(p.x, p.y)
                cursorX = mapped.x
                cursorY = mapped.y
                effects += GestureEffect.MovePointer(cursorX, cursorY)
            }
            effects += GestureEffect.LeftButton(down = true, x = cursorX, y = cursorY)
        } else {
            currentState = State.ONE_FINGER_TAP_CANDIDATE
            if (interactionMode == InteractionMode.DIRECT_TOUCH) {
                val mapped = mapDirectTouch(p.x, p.y)
                cursorX = mapped.x
                cursorY = mapped.y
                effects += GestureEffect.MovePointer(cursorX, cursorY)
            }
        }
    }

    private fun handleAdditionalFingerDown(
        pointers: List<TouchPointer>,
        eventTimeMs: Long,
        effects: MutableList<GestureEffect>,
    ) {
        // Hide magnifier or release active drag if user puts down a second/third finger
        if (currentState == State.MAGNIFIER_ACTIVE) {
            effects += GestureEffect.MagnifierLoupe(false, lastScreenX, lastScreenY, cursorX, cursorY)
        } else if (currentState == State.DRAG_AND_DROP) {
            effects += GestureEffect.LeftButton(down = false, x = cursorX, y = cursorY)
        }

        if (pointers.size == 2 &&
            (currentState == State.ONE_FINGER_TAP_CANDIDATE || currentState == State.ONE_FINGER_MOVE)
        ) {
            currentState = State.TWO_FINGER_CANDIDATE
            gestureStartTimeMs = eventTimeMs
            val p0 = pointers[0]
            val p1 = pointers[1]
            initialSpanPx = hypot(p1.x - p0.x, p1.y - p0.y)
            lastSpanPx = initialSpanPx
            initialMidX = (p0.x + p1.x) * 0.5f
            initialMidY = (p0.y + p1.y) * 0.5f
            lastMidX = initialMidX
            lastMidY = initialMidY
            scrollRemX = 0f
            scrollRemY = 0f
        } else if (pointers.size == 3 &&
            (currentState == State.TWO_FINGER_CANDIDATE || currentState == State.ONE_FINGER_TAP_CANDIDATE)
        ) {
            currentState = State.THREE_FINGER_CANDIDATE
            gestureStartTimeMs = eventTimeMs
            threeFingerInitialMidX = pointers.map { it.x }.average().toFloat()
            threeFingerInitialMidY = pointers.map { it.y }.average().toFloat()
            threeFingerMovedTooFar = false
        } else if (pointers.size > 3) {
            currentState = State.CONSUMED_UNTIL_ALL_UP
        }
    }

    private fun handleMove(
        pointers: List<TouchPointer>,
        eventTimeMs: Long,
        effects: MutableList<GestureEffect>,
    ) {
        when (currentState) {
            State.ONE_FINGER_TAP_CANDIDATE -> {
                val p = pointers.firstOrNull { it.id == primaryPointerId } ?: pointers.first()
                val dist = hypot(p.x - downScreenX, p.y - downScreenY)
                if (dist > touchSlopPx) {
                    currentState = State.ONE_FINGER_MOVE
                    applySingleFingerDelta(p, eventTimeMs, effects)
                }
            }

            State.ONE_FINGER_MOVE,
            State.DRAG_AND_DROP -> {
                val p = pointers.firstOrNull { it.id == primaryPointerId } ?: pointers.first()
                applySingleFingerDelta(p, eventTimeMs, effects)
            }

            State.MAGNIFIER_ACTIVE -> {
                val p = pointers.firstOrNull { it.id == primaryPointerId } ?: pointers.first()
                if (interactionMode == InteractionMode.DIRECT_TOUCH) {
                    val mapped = mapDirectTouch(p.x, p.y)
                    cursorX = mapped.x
                    cursorY = mapped.y
                } else {
                    val dt = (eventTimeMs - lastMoveTimeMs).coerceAtLeast(1L)
                    // Fine 1:1 precision while magnifier loupe is active
                    val step = accelerator.step(
                        dxPx = (p.x - lastScreenX) * 0.5f,
                        dyPx = (p.y - lastScreenY) * 0.5f,
                        dtMs = dt,
                        viewportZoom = viewportTransform.scale,
                    )
                    cursorX = (cursorX + step.dx).coerceIn(0, (desktopWidth - 1).coerceAtLeast(0))
                    cursorY = (cursorY + step.dy).coerceIn(0, (desktopHeight - 1).coerceAtLeast(0))
                }
                lastScreenX = p.x
                lastScreenY = p.y
                lastMoveTimeMs = eventTimeMs
                effects += GestureEffect.MovePointer(cursorX, cursorY)
                effects += GestureEffect.MagnifierLoupe(
                    visible = true,
                    fingerScreenX = p.x,
                    fingerScreenY = p.y,
                    rdpX = cursorX,
                    rdpY = cursorY,
                )
            }

            State.TWO_FINGER_CANDIDATE -> {
                if (pointers.size < 2) return
                val p0 = pointers[0]
                val p1 = pointers[1]
                val span = hypot(p1.x - p0.x, p1.y - p0.y)
                val midX = (p0.x + p1.x) * 0.5f
                val midY = (p0.y + p1.y) * 0.5f
                val spanDelta = abs(span - initialSpanPx)
                val midDelta = hypot(midX - initialMidX, midY - initialMidY)

                if (spanDelta > pinchSlopPx && spanDelta >= midDelta * 0.65f) {
                    currentState = State.TWO_FINGER_PINCH
                    applyPinchStep(span, midX, midY, effects)
                } else if (midDelta > touchSlopPx) {
                    currentState = State.TWO_FINGER_SCROLL
                    applyTwoFingerScrollStep(midX, midY, effects)
                }
            }

            State.TWO_FINGER_PINCH -> {
                if (pointers.size < 2) return
                val p0 = pointers[0]
                val p1 = pointers[1]
                val span = hypot(p1.x - p0.x, p1.y - p0.y)
                val midX = (p0.x + p1.x) * 0.5f
                val midY = (p0.y + p1.y) * 0.5f
                applyPinchStep(span, midX, midY, effects)
            }

            State.TWO_FINGER_SCROLL -> {
                if (pointers.size < 2) return
                val p0 = pointers[0]
                val p1 = pointers[1]
                val midX = (p0.x + p1.x) * 0.5f
                val midY = (p0.y + p1.y) * 0.5f
                applyTwoFingerScrollStep(midX, midY, effects)
            }

            State.THREE_FINGER_CANDIDATE -> {
                if (pointers.size < 3) return
                val avgX = pointers.map { it.x }.average().toFloat()
                val avgY = pointers.map { it.y }.average().toFloat()
                if (hypot(avgX - threeFingerInitialMidX, avgY - threeFingerInitialMidY) > touchSlopPx * 2f) {
                    threeFingerMovedTooFar = true
                }
            }

            State.IDLE,
            State.CONSUMED_UNTIL_ALL_UP -> Unit
        }
    }

    private fun handlePointerUp(
        pointers: List<TouchPointer>,
        eventTimeMs: Long,
        effects: MutableList<GestureEffect>,
    ) {
        when (currentState) {
            State.TWO_FINGER_CANDIDATE -> {
                if (eventTimeMs - gestureStartTimeMs <= tapTimeoutMs) {
                    // Crisp 2-finger tap -> Right Click (RMB down/up)
                    if (interactionMode == InteractionMode.DIRECT_TOUCH) {
                        val mapped = mapDirectTouch(initialMidX, initialMidY)
                        cursorX = mapped.x
                        cursorY = mapped.y
                        effects += GestureEffect.MovePointer(cursorX, cursorY)
                    }
                    effects += GestureEffect.RightButton(down = true, x = cursorX, y = cursorY)
                    effects += GestureEffect.RightButton(down = false, x = cursorX, y = cursorY)
                }
                currentState = State.CONSUMED_UNTIL_ALL_UP
            }

            State.THREE_FINGER_CANDIDATE -> {
                if (!threeFingerMovedTooFar && eventTimeMs - gestureStartTimeMs <= tapTimeoutMs + 60L) {
                    effects += GestureEffect.ToggleSoftKeyboard
                }
                currentState = State.CONSUMED_UNTIL_ALL_UP
            }

            State.TWO_FINGER_PINCH,
            State.TWO_FINGER_SCROLL -> {
                // Prevent trailing 1-finger click when lifting fingers asynchronously
                currentState = State.CONSUMED_UNTIL_ALL_UP
            }

            else -> {
                if (pointers.size <= 1) {
                    currentState = State.CONSUMED_UNTIL_ALL_UP
                }
            }
        }
    }

    private fun handleAllFingersUp(
        lastPointer: TouchPointer?,
        eventTimeMs: Long,
        effects: MutableList<GestureEffect>,
    ) {
        val upX = lastPointer?.x ?: lastScreenX
        val upY = lastPointer?.y ?: lastScreenY

        when (currentState) {
            State.ONE_FINGER_TAP_CANDIDATE -> {
                if (eventTimeMs - gestureStartTimeMs <= tapTimeoutMs * 2L) {
                    if (interactionMode == InteractionMode.DIRECT_TOUCH) {
                        val mapped = mapDirectTouch(upX, upY)
                        cursorX = mapped.x
                        cursorY = mapped.y
                        effects += GestureEffect.MovePointer(cursorX, cursorY)
                    }
                    effects += GestureEffect.LeftButton(down = true, x = cursorX, y = cursorY)
                    effects += GestureEffect.LeftButton(down = false, x = cursorX, y = cursorY)

                    lastSingleTapUpTimeMs = eventTimeMs
                    lastSingleTapX = upX
                    lastSingleTapY = upY
                }
            }

            State.DRAG_AND_DROP -> {
                effects += GestureEffect.LeftButton(down = false, x = cursorX, y = cursorY)
            }

            State.MAGNIFIER_ACTIVE -> {
                effects += GestureEffect.MagnifierLoupe(
                    visible = false,
                    fingerScreenX = upX,
                    fingerScreenY = upY,
                    rdpX = cursorX,
                    rdpY = cursorY,
                )
                effects += GestureEffect.LeftButton(down = true, x = cursorX, y = cursorY)
                effects += GestureEffect.LeftButton(down = false, x = cursorX, y = cursorY)
            }

            else -> Unit
        }

        currentState = State.IDLE
        primaryPointerId = -1
    }

    private fun handleCancel(effects: MutableList<GestureEffect>) {
        if (currentState == State.DRAG_AND_DROP) {
            effects += GestureEffect.LeftButton(down = false, x = cursorX, y = cursorY)
        } else if (currentState == State.MAGNIFIER_ACTIVE) {
            effects += GestureEffect.MagnifierLoupe(false, lastScreenX, lastScreenY, cursorX, cursorY)
        }
        currentState = State.IDLE
        primaryPointerId = -1
    }

    private fun applySingleFingerDelta(
        p: TouchPointer,
        eventTimeMs: Long,
        effects: MutableList<GestureEffect>,
    ) {
        if (interactionMode == InteractionMode.DIRECT_TOUCH) {
            val mapped = mapDirectTouch(p.x, p.y)
            if (mapped.x != cursorX || mapped.y != cursorY) {
                cursorX = mapped.x
                cursorY = mapped.y
                effects += GestureEffect.MovePointer(cursorX, cursorY)
            }
        } else {
            val dt = (eventTimeMs - lastMoveTimeMs).coerceAtLeast(1L)
            val dx = p.x - lastScreenX
            val dy = p.y - lastScreenY
            val step = accelerator.step(dx, dy, dt, viewportZoom = viewportTransform.scale)
            if (step.dx != 0 || step.dy != 0) {
                cursorX = (cursorX + step.dx).coerceIn(0, (desktopWidth - 1).coerceAtLeast(0))
                cursorY = (cursorY + step.dy).coerceIn(0, (desktopHeight - 1).coerceAtLeast(0))
                effects += GestureEffect.MovePointer(cursorX, cursorY)

                // Auto-pan zoomed viewport gently when trackpad cursor approaches screen edge
                if (viewportTransform.isZoomed) {
                    maybeEdgePanForCursor(effects)
                }
            }
        }
        lastScreenX = p.x
        lastScreenY = p.y
        lastMoveTimeMs = eventTimeMs
    }

    private fun maybeEdgePanForCursor(effects: MutableList<GestureEffect>) {
        val (scrX, scrY) = viewportTransform.mapRdpToScreen(
            rdpX = cursorX,
            rdpY = cursorY,
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            desktopWidth = desktopWidth,
            desktopHeight = desktopHeight,
        )
        val fitted = ViewportCoordinateMapper.computeFittedViewport(
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            desktopWidth = desktopWidth,
            desktopHeight = desktopHeight,
        )
        val marginX = fitted.drawnWidth * 0.08f
        val marginY = fitted.drawnHeight * 0.08f
        var panDx = 0f
        var panDy = 0f

        val leftEdge = fitted.offsetX + marginX
        val rightEdge = fitted.offsetX + fitted.drawnWidth - marginX
        val topEdge = fitted.offsetY + marginY
        val bottomEdge = fitted.offsetY + fitted.drawnHeight - marginY

        if (scrX < leftEdge) panDx = leftEdge - scrX
        else if (scrX > rightEdge) panDx = rightEdge - scrX

        if (scrY < topEdge) panDy = topEdge - scrY
        else if (scrY > bottomEdge) panDy = bottomEdge - scrY

        if (panDx != 0f || panDy != 0f) {
            val next = viewportTransform.panByScreenDelta(panDx, panDy, fitted)
            if (next != viewportTransform) {
                viewportTransform = next
                effects += GestureEffect.ViewportChanged(viewportTransform)
            }
        }
    }

    private fun applyPinchStep(
        spanPx: Float,
        midX: Float,
        midY: Float,
        effects: MutableList<GestureEffect>,
    ) {
        val safePrevSpan = lastSpanPx.coerceAtLeast(1f)
        val scaleFactor = (spanPx / safePrevSpan).coerceIn(0.5f, 2.0f)
        val panDx = midX - lastMidX
        val panDy = midY - lastMidY

        val fitted = ViewportCoordinateMapper.computeFittedViewport(
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            desktopWidth = desktopWidth,
            desktopHeight = desktopHeight,
        )
        val updated = viewportTransform.pinchAndPan(
            scaleFactor = scaleFactor,
            focusScreenX = midX,
            focusScreenY = midY,
            panDxPx = panDx,
            panDyPx = panDy,
            fitted = fitted,
        )
        lastSpanPx = spanPx
        lastMidX = midX
        lastMidY = midY

        if (updated != viewportTransform) {
            viewportTransform = updated
            effects += GestureEffect.ViewportChanged(viewportTransform)
        }
    }

    private fun applyTwoFingerScrollStep(
        midX: Float,
        midY: Float,
        effects: MutableList<GestureEffect>,
    ) {
        val dx = midX - lastMidX
        val dy = midY - lastMidY
        lastMidX = midX
        lastMidY = midY

        scrollRemY += dy
        scrollRemX += dx

        val stepPx = pixelsPerWheelStep.coerceAtLeast(8f)

        val vSteps = (scrollRemY / stepPx).toInt()
        if (vSteps != 0) {
            scrollRemY -= vSteps * stepPx
            // Natural touchpad vertical scroll: dragging fingers down scrolls content up (+120)
            effects += GestureEffect.WheelScroll(
                horizontal = false,
                deltaUnits = vSteps * 60,
                x = cursorX,
                y = cursorY,
            )
        }

        val hSteps = (scrollRemX / stepPx).toInt()
        if (hSteps != 0) {
            scrollRemX -= hSteps * stepPx
            effects += GestureEffect.WheelScroll(
                horizontal = true,
                deltaUnits = -hSteps * 60,
                x = cursorX,
                y = cursorY,
            )
        }
    }

    private fun mapDirectTouch(screenX: Float, screenY: Float): RdpPoint =
        viewportTransform.mapScreenToRdp(
            screenX = screenX,
            screenY = screenY,
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            desktopWidth = desktopWidth,
            desktopHeight = desktopHeight,
        )
}
