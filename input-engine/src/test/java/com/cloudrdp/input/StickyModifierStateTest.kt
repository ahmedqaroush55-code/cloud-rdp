package com.cloudrdp.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StickyModifierStateTest {

    @Test
    fun `tap cycles OFF to ARMED to LOCKED to OFF`() {
        var state = StickyModifierState.OFF
        assertFalse(state.isActive)

        state = state.onTap()
        assertEquals(StickyModifierState.ARMED, state)
        assertTrue(state.isActive)

        state = state.onTap()
        assertEquals(StickyModifierState.LOCKED, state)
        assertTrue(state.isActive)

        state = state.onTap()
        assertEquals(StickyModifierState.OFF, state)
        assertFalse(state.isActive)
    }

    @Test
    fun `ARMED auto-releases after key press while LOCKED stays active`() {
        assertEquals(StickyModifierState.OFF, StickyModifierState.ARMED.onNonModifierKeyDispatched())
        assertEquals(StickyModifierState.LOCKED, StickyModifierState.LOCKED.onNonModifierKeyDispatched())
    }
}
