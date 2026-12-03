package com.cloudrdp.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureStateMachineTest {

    @Test
    fun `MouseAccelerator preserves sub-pixel micro-movements and caps flicks at 3_5x`() {
        val accel = MouseAccelerator()
        // Slow 0.4px over 10ms (velocity = 0.04 px/ms <= 0.25 -> 1.0x gain)
        val s1 = accel.step(0.4f, 0f, dtMs = 10L)
        assertEquals(0, s1.dx)
        assertEquals(1.0f, s1.appliedGain, 1e-4f)

        val s2 = accel.step(0.4f, 0f, dtMs = 10L)
        assertEquals(0, s2.dx)

        val s3 = accel.step(0.4f, 0f, dtMs = 10L)
        assertEquals(1, s3.dx)

        // Fast flick: 80px in 10ms (velocity = 8.0 px/ms -> capped at 3.5x)
        accel.resetRemainders()
        val fast = accel.step(80f, 0f, dtMs = 10L)
        assertEquals(3.5f, fast.appliedGain, 1e-4f)
        assertEquals(280, fast.dx)
    }

    @Test
    fun `ViewportTransform clamps scale 1x to 4x and round-trips coordinates accurately`() {
        val fitted = ViewportCoordinateMapper.computeFittedViewport(1920, 1080, 1920, 1080)
        val zoomed = ViewportTransform.IDENTITY.pinchAndPan(
            scaleFactor = 2.5f,
            focusScreenX = 480f,
            focusScreenY = 270f,
            panDxPx = 0f,
            panDyPx = 0f,
            fitted = fitted,
        )
        assertEquals(2.5f, zoomed.scale, 1e-4f)

        val overZoomed = zoomed.pinchAndPan(10f, 960f, 540f, 0f, 0f, fitted)
        assertEquals(4.0f, overZoomed.scale, 1e-4f)
        assertTrue(overZoomed.txNdc in -3.0f..3.0f)
        assertTrue(overZoomed.tyNdc in -3.0f..3.0f)

        // Round-trip: RDP point -> Screen -> Inverse Matrix -> RDP point
        val targetRdpX = 420
        val targetRdpY = 310
        val (scrX, scrY) = zoomed.mapRdpToScreen(targetRdpX, targetRdpY, 1920, 1080, 1920, 1080)
        val roundTripped = zoomed.mapScreenToRdp(scrX, scrY, 1920, 1080, 1920, 1080)
        assertEquals(targetRdpX, roundTripped.x)
        assertEquals(targetRdpY, roundTripped.y)
    }

    @Test
    fun `1-finger tap emits Left Click and double-tap hold drag holds LMB across moves`() {
        val sm = GestureStateMachine()
        sm.updateGeometry(1280, 720, 1280, 720)

        // First 1-finger tap at t=0..50ms
        assertTrue(sm.onTouchEvent(TouchAction.DOWN, listOf(TouchPointer(0, 500f, 400f)), 0L).isEmpty())
        val tap1 = sm.onTouchEvent(TouchAction.UP, listOf(TouchPointer(0, 500f, 400f)), 50L)
        assertEquals(
            listOf(
                GestureEffect.LeftButton(true, 640, 360),
                GestureEffect.LeftButton(false, 640, 360),
            ),
            tap1,
        )

        // Second tap + hold within 300ms -> immediately enters DRAG_AND_DROP with LMB down
        val down2 = sm.onTouchEvent(TouchAction.DOWN, listOf(TouchPointer(0, 505f, 402f)), 180L)
        assertEquals(GestureStateMachine.State.DRAG_AND_DROP, sm.currentState)
        assertEquals(listOf(GestureEffect.LeftButton(true, 640, 360)), down2)

        // Dragging moves pointer while LMB stays held down (no premature LMB up!)
        val dragMove = sm.onTouchEvent(TouchAction.MOVE, listOf(TouchPointer(0, 555f, 422f)), 220L)
        assertTrue(dragMove.single() is GestureEffect.MovePointer)
        assertFalse(dragMove.any { it is GestureEffect.LeftButton })

        // Lifting finger releases LMB
        val dragUp = sm.onTouchEvent(TouchAction.UP, listOf(TouchPointer(0, 555f, 422f)), 260L)
        assertEquals(1, dragUp.size)
        assertEquals(false, (dragUp.single() as GestureEffect.LeftButton).down)
    }

    @Test
    fun `2-finger tap emits Right Click without trailing 1-finger Left Click`() {
        val sm = GestureStateMachine()
        sm.updateGeometry(1280, 720, 1280, 720)

        sm.onTouchEvent(TouchAction.DOWN, listOf(TouchPointer(0, 400f, 400f)), 100L)
        sm.onTouchEvent(
            TouchAction.POINTER_DOWN,
            listOf(TouchPointer(0, 400f, 400f), TouchPointer(1, 520f, 400f)),
            120L,
        )
        val ptrUp = sm.onTouchEvent(
            TouchAction.POINTER_UP,
            listOf(TouchPointer(0, 400f, 400f), TouchPointer(1, 520f, 400f)),
            190L,
        )
        assertEquals(
            listOf(
                GestureEffect.RightButton(true, 640, 360),
                GestureEffect.RightButton(false, 640, 360),
            ),
            ptrUp,
        )

        val finalUp = sm.onTouchEvent(TouchAction.UP, listOf(TouchPointer(0, 400f, 400f)), 210L)
        assertTrue(finalUp.isEmpty())
    }

    @Test
    fun `2-finger parallel drag scrolls wheel and 3-finger tap toggles soft keyboard`() {
        val sm = GestureStateMachine()
        sm.updateGeometry(1280, 720, 1280, 720)

        // 2-finger vertical drag
        sm.onTouchEvent(TouchAction.DOWN, listOf(TouchPointer(0, 400f, 300f)), 0L)
        sm.onTouchEvent(
            TouchAction.POINTER_DOWN,
            listOf(TouchPointer(0, 400f, 300f), TouchPointer(1, 500f, 300f)),
            10L,
        )
        val scrollEffects = sm.onTouchEvent(
            TouchAction.MOVE,
            listOf(TouchPointer(0, 400f, 370f), TouchPointer(1, 500f, 370f)),
            40L,
        )
        assertTrue(scrollEffects.any { it is GestureEffect.WheelScroll && !it.horizontal })
        sm.onTouchEvent(TouchAction.UP, listOf(TouchPointer(0, 400f, 370f)), 60L)

        // 3-finger tap -> ToggleSoftKeyboard
        sm.onTouchEvent(TouchAction.DOWN, listOf(TouchPointer(0, 300f, 300f)), 500L)
        sm.onTouchEvent(
            TouchAction.POINTER_DOWN,
            listOf(TouchPointer(0, 300f, 300f), TouchPointer(1, 400f, 300f)),
            515L,
        )
        sm.onTouchEvent(
            TouchAction.POINTER_DOWN,
            listOf(
                TouchPointer(0, 300f, 300f),
                TouchPointer(1, 400f, 300f),
                TouchPointer(2, 500f, 300f),
            ),
            530L,
        )
        val threeUp = sm.onTouchEvent(
            TouchAction.POINTER_UP,
            listOf(
                TouchPointer(0, 300f, 300f),
                TouchPointer(1, 400f, 300f),
                TouchPointer(2, 500f, 300f),
            ),
            610L,
        )
        assertEquals(listOf(GestureEffect.ToggleSoftKeyboard), threeUp)
    }

    @Test
    fun `2-finger pinch updates GPU zoom and Direct Touch maps through inverse zoom matrix`() {
        val sm = GestureStateMachine()
        sm.updateGeometry(1920, 1080, 1920, 1080)
        sm.interactionMode = InteractionMode.DIRECT_TOUCH

        // Pinch outward from span 200px to 400px around screen center (960, 540) -> 2.0x zoom
        sm.onTouchEvent(TouchAction.DOWN, listOf(TouchPointer(0, 860f, 540f)), 0L)
        sm.onTouchEvent(
            TouchAction.POINTER_DOWN,
            listOf(TouchPointer(0, 860f, 540f), TouchPointer(1, 1060f, 540f)),
            10L,
        )
        val pinch = sm.onTouchEvent(
            TouchAction.MOVE,
            listOf(TouchPointer(0, 760f, 540f), TouchPointer(1, 1160f, 540f)),
            40L,
        )
        assertTrue(pinch.any { it is GestureEffect.ViewportChanged })
        assertEquals(2.0f, sm.viewportTransform.scale, 0.05f)
        sm.onTouchEvent(TouchAction.POINTER_UP, listOf(TouchPointer(0, 760f, 540f)), 50L)
        sm.onTouchEvent(TouchAction.UP, listOf(TouchPointer(0, 760f, 540f)), 60L)

        // At 2.0x center zoom, tapping left edge (x=0) maps to 25% of 1920 (= ~480), NOT 0!
        val directDown = sm.onTouchEvent(TouchAction.DOWN, listOf(TouchPointer(0, 0f, 540f)), 500L)
        val move = directDown.filterIsInstance<GestureEffect.MovePointer>().single()
        assertEquals(480, move.x, 5)
    }

    @Test
    fun `optional long-press activates magnifier loupe and clicks on release`() {
        val sm = GestureStateMachine()
        sm.magnifierEnabled = true
        sm.updateGeometry(1280, 720, 1280, 720)

        sm.onTouchEvent(TouchAction.DOWN, listOf(TouchPointer(0, 600f, 400f)), 100L)
        val loupeShow = sm.onLongPressTimeout(100L + sm.longPressTimeoutMs)
        assertEquals(1, loupeShow.size)
        assertTrue((loupeShow.single() as GestureEffect.MagnifierLoupe).visible)

        val release = sm.onTouchEvent(TouchAction.UP, listOf(TouchPointer(0, 600f, 400f)), 700L)
        assertFalse((release.first() as GestureEffect.MagnifierLoupe).visible)
        assertTrue(release.any { it is GestureEffect.LeftButton && it.down })
    }

    @Test
    fun `StickyModifierController intercepts IME text as raw XT scancode when Ctrl is ARMED`() {
        val sent = mutableListOf<Triple<Int, Boolean, Boolean>>()
        val unicodeSent = mutableListOf<String>()
        val ctrl = StickyModifierController(
            sendScancode = { code, ext, down -> sent += Triple(code, ext, down) },
            sendUnicode = { text -> unicodeSent += text.toString() },
        )

        // 1 tap -> ARMED (presses Left Ctrl 0x1D down)
        val st1 = ctrl.onModifierTapped(StickyModifierKey.CTRL)
        assertEquals(StickyModifierState.ARMED, st1[StickyModifierKey.CTRL])

        // Soft keyboard commits "c" -> translated to raw XT 0x2E down/up, then Ctrl 0x1D auto-released!
        val st2 = ctrl.dispatchCommittedText("c")
        assertEquals(StickyModifierState.OFF, st2[StickyModifierKey.CTRL])
        assertTrue(unicodeSent.isEmpty())
        assertEquals(
            listOf(
                Triple(0x1D, false, true),  // Ctrl down
                Triple(0x2E, false, true),  // 'C' scancode down
                Triple(0x2E, false, false), // 'C' scancode up
                Triple(0x1D, false, false), // Ctrl auto-released
            ),
            sent,
        )
    }

    private fun assertEquals(expected: Int, actual: Int, tolerance: Int) {
        assertTrue(
            "Expected $expected ± $tolerance but got $actual",
            kotlin.math.abs(expected - actual) <= tolerance,
        )
    }
}
