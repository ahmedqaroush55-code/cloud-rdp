package com.cloudrdp.input

/**
 * Raw IBM PC XT (Set 1) scancode descriptor as expected by `freerdp_input_send_keyboard_event`.
 */
data class XtScancode(
    val code: Int,
    val extended: Boolean = false,
)

enum class StickyModifierKey(val label: String, val scancode: XtScancode) {
    CTRL("Ctrl", RdpScancodes.LEFT_CTRL),
    ALT("Alt", RdpScancodes.LEFT_ALT),
    WIN("Win", RdpScancodes.LEFT_WIN),
    SHIFT("Shift", RdpScancodes.LEFT_SHIFT),
}

enum class RdpMacro(val label: String) {
    CTRL_C("Ctrl+C"),
    CTRL_V("Ctrl+V"),
    ALT_TAB("Alt+Tab"),
    CTRL_SHIFT_ESC("TaskMgr"),
}

/**
 * Pure Kotlin mapper from Android `KeyEvent.KEYCODE_*` constants and ASCII shortcut characters
 * to raw XT/PS2 RDP scancodes.
 */
object RdpScancodes {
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

    val KEY_A = XtScancode(0x1E)
    val KEY_C = XtScancode(0x2E)
    val KEY_V = XtScancode(0x2F)
    val KEY_X = XtScancode(0x2D)
    val KEY_Z = XtScancode(0x2C)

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

    /**
     * Maps ASCII letters/digits/symbols to raw US-QWERTY XT scancodes so terminal/IDE shortcuts
     * (`Ctrl+C`, `Ctrl+Z`, `Alt+F`, `Win+R`) work reliably when sticky modifiers are active.
     */
    fun fromAsciiCharForShortcut(ch: Char): XtScancode? = when (ch.lowercaseChar()) {
        'a' -> XtScancode(0x1E)
        'b' -> XtScancode(0x30)
        'c' -> XtScancode(0x2E)
        'd' -> XtScancode(0x20)
        'e' -> XtScancode(0x12)
        'f' -> XtScancode(0x21)
        'g' -> XtScancode(0x22)
        'h' -> XtScancode(0x23)
        'i' -> XtScancode(0x17)
        'j' -> XtScancode(0x24)
        'k' -> XtScancode(0x25)
        'l' -> XtScancode(0x26)
        'm' -> XtScancode(0x32)
        'n' -> XtScancode(0x31)
        'o' -> XtScancode(0x18)
        'p' -> XtScancode(0x19)
        'q' -> XtScancode(0x10)
        'r' -> XtScancode(0x13)
        's' -> XtScancode(0x1F)
        't' -> XtScancode(0x14)
        'u' -> XtScancode(0x16)
        'v' -> XtScancode(0x2F)
        'w' -> XtScancode(0x11)
        'x' -> XtScancode(0x2D)
        'y' -> XtScancode(0x15)
        'z' -> XtScancode(0x2C)
        '1' -> XtScancode(0x02)
        '2' -> XtScancode(0x03)
        '3' -> XtScancode(0x04)
        '4' -> XtScancode(0x05)
        '5' -> XtScancode(0x06)
        '6' -> XtScancode(0x07)
        '7' -> XtScancode(0x08)
        '8' -> XtScancode(0x09)
        '9' -> XtScancode(0x0A)
        '0' -> XtScancode(0x0B)
        '-' -> XtScancode(0x0C)
        '=' -> XtScancode(0x0D)
        '[' -> XtScancode(0x1A)
        ']' -> XtScancode(0x1B)
        ';' -> XtScancode(0x27)
        '\'' -> XtScancode(0x28)
        '`' -> XtScancode(0x29)
        '\\' -> XtScancode(0x2B)
        ',' -> XtScancode(0x33)
        '.' -> XtScancode(0x34)
        '/' -> XtScancode(0x35)
        ' ' -> SPACE
        else -> null
    }
}
