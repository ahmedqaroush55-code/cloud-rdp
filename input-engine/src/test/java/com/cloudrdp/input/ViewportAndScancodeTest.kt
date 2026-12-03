package com.cloudrdp.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewportAndScancodeTest {

    @Test
    fun `mapTouchToDesktop maps letterboxed coordinates and clamps bounds`() {
        // 1920x1080 desktop inside a 1920x1200 view -> 60px top/bottom letterbox bars
        val center = ViewportCoordinateMapper.mapTouchToDesktop(
            touchX = 960f,
            touchY = 600f,
            viewWidth = 1920,
            viewHeight = 1200,
            desktopWidth = 1920,
            desktopHeight = 1080,
        )
        assertEquals(960, center.x)
        assertEquals(540, center.y)

        // Touch in top black bar clamps cleanly to y=0
        val topBar = ViewportCoordinateMapper.mapTouchToDesktop(
            touchX = 0f,
            touchY = 10f,
            viewWidth = 1920,
            viewHeight = 1200,
            desktopWidth = 1920,
            desktopHeight = 1080,
        )
        assertEquals(0, topBar.x)
        assertEquals(0, topBar.y)

        // Touch past bottom-right corner clamps cleanly to (1919, 1079)
        val bottomRight = ViewportCoordinateMapper.mapTouchToDesktop(
            touchX = 2500f,
            touchY = 2500f,
            viewWidth = 1920,
            viewHeight = 1200,
            desktopWidth = 1920,
            desktopHeight = 1080,
        )
        assertEquals(1919, bottomRight.x)
        assertEquals(1079, bottomRight.y)
    }

    @Test
    fun `alignEvenDesktopSize enforces multiples of 2`() {
        assertEquals(1080, ViewportCoordinateMapper.alignEvenDesktopSize(1081))
        assertEquals(1920, ViewportCoordinateMapper.alignEvenDesktopSize(1920))
        assertEquals(320, ViewportCoordinateMapper.alignEvenDesktopSize(100))
    }

    @Test
    fun `RdpScancodes maps navigation and modifier keys with extended flags`() {
        val enter = RdpScancodes.fromAndroidKeyCode(66)
        assertNotNull(enter)
        assertEquals(0x1C, enter!!.code)

        val arrowUp = RdpScancodes.fromAndroidKeyCode(19)
        assertNotNull(arrowUp)
        assertEquals(0x48, arrowUp!!.code)
        assertTrue(arrowUp.extended)

        // Printable letters return null here so Unicode text input handles layout-independent chars
        assertNull(RdpScancodes.fromAndroidKeyCode(29))
    }
}
