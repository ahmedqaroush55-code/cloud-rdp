package com.cloudrdp.input

/**
 * Raw IBM PC XT (Set 1) scancode descriptor as expected by `freerdp_input_send_keyboard_event`.
 */
data class XtScancode(
    val code: Int,
    val extended: Boolean = false,
)

/**
 * Pure Kotlin mapper from Android `KeyEvent.KEYCODE_*` constants to raw XT/PS2 RDP scancodes.
 * Avoids Android framework imports so unit tests run directly on the JVM.
 */
object RdpScancodes {
    // Essential XT Set 1 scancodes
    val ESC = XtScancode(0x01)
    val BACKSPACE = XtScancode(0x0E)
    val TAB = XtScancode(0x0F)
    val ENTER = XtScancode(0x1C)
    val LEFT_CTRL = XtScancode(0x1D)
    val RIGHT_CTRL = XtScancode(0x1D, extended = true)
    val LEFT_SHIFT = XtScancode(0x2A)
    val RIGHT_SHIFT = XtScancode(0x36)
    val LEFT_ALT = XtScancode(0x38)
    val RIGHT_ALT = XtScancode(0x38, extended = true)
    val SPACE = XtScancode(0x39)
    val LEFT_WIN = XtScancode(0x5B, extended = true)
    val RIGHT_WIN = XtScancode(0x5C, extended = true)

    val UP = XtScancode(0x48, extended = true)
    val DOWN = XtScancode(0x50, extended = true)
    val LEFT = XtScancode(0x4B, extended = true)
    val RIGHT = XtScancode(0x4D, extended = true)
    val HOME = XtScancode(0x47, extended = true)
    val END = XtScancode(0x4F, extended = true)
    val PAGE_UP = XtScancode(0x49, extended = true)
    val PAGE_DOWN = XtScancode(0x51, extended = true)
    val INSERT = XtScancode(0x52, extended = true)
    val DELETE = XtScancode(0x53, extended = true)

    // Key letters used in common shortcuts (Ctrl+C, Ctrl+V, etc.)
    val KEY_C = XtScancode(0x2E)
    val KEY_V = XtScancode(0x2F)
    val KEY_X = XtScancode(0x2D)
    val KEY_Z = XtScancode(0x2C)
    val KEY_A = XtScancode(0x1E)

    /**
     * Maps Android `KeyEvent.KEYCODE_*` integer values to [XtScancode] where a direct
     * non-character / navigation / modifier scancode should be dispatched.
     */
    fun fromAndroidKeyCode(androidKeyCode: Int): XtScancode? = when (androidKeyCode) {
        111 -> ESC        // KEYCODE_ESCAPE
        67 -> BACKSPACE   // KEYCODE_DEL
        112 -> DELETE     // KEYCODE_FORWARD_DEL
        61 -> TAB         // KEYCODE_TAB
        66, 160 -> ENTER  // KEYCODE_ENTER, KEYCODE_NUMPAD_ENTER
        62 -> SPACE       // KEYCODE_SPACE
        19 -> UP          // KEYCODE_DPAD_UP
        20 -> DOWN        // KEYCODE_DPAD_DOWN
        21 -> LEFT        // KEYCODE_DPAD_LEFT
        22 -> RIGHT       // KEYCODE_DPAD_RIGHT
        122 -> HOME       // KEYCODE_MOVE_HOME
        123 -> END        // KEYCODE_MOVE_END
        92 -> PAGE_UP     // KEYCODE_PAGE_UP
        93 -> PAGE_DOWN   // KEYCODE_PAGE_DOWN
        124 -> INSERT     // KEYCODE_INSERT
        113 -> LEFT_CTRL  // KEYCODE_CTRL_LEFT
        114 -> RIGHT_CTRL // KEYCODE_CTRL_RIGHT
        59 -> LEFT_SHIFT  // KEYCODE_SHIFT_LEFT
        60 -> RIGHT_SHIFT // KEYCODE_SHIFT_RIGHT
        57 -> LEFT_ALT    // KEYCODE_ALT_LEFT
        58 -> RIGHT_ALT   // KEYCODE_ALT_RIGHT
        117 -> LEFT_WIN   // KEYCODE_META_LEFT
        118 -> RIGHT_WIN  // KEYCODE_META_RIGHT
        131 -> XtScancode(0x3B) // KEYCODE_F1
        132 -> XtScancode(0x3C) // KEYCODE_F2
        133 -> XtScancode(0x3D) // KEYCODE_F3
        134 -> XtScancode(0x3E) // KEYCODE_F4
        135 -> XtScancode(0x3F) // KEYCODE_F5
        136 -> XtScancode(0x40) // KEYCODE_F6
        137 -> XtScancode(0x41) // KEYCODE_F7
        138 -> XtScancode(0x42) // KEYCODE_F8
        139 -> XtScancode(0x43) // KEYCODE_F9
        140 -> XtScancode(0x44) // KEYCODE_F10
        141 -> XtScancode(0x57) // KEYCODE_F11
        142 -> XtScancode(0x58) // KEYCODE_F12
        else -> null
    }
}
