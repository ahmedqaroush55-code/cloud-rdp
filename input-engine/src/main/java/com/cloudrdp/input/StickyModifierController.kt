package com.cloudrdp.input

/**
 * Deterministic controller for the 4 sticky modifiers (`Ctrl`, `Alt`, `Win`, `Shift`)
 * and composite scancode macros.
 *
 * State cycle per modifier: `OFF` -> 1 tap `ARMED` -> 2 taps `LOCKED` -> 3 taps `OFF`.
 * When `ARMED`, pressing any non-modifier key automatically releases the modifier after the key press.
 */
class StickyModifierController(
    private val sendScancode: (code: Int, extended: Boolean, down: Boolean) -> Unit,
    private val sendUnicode: (CharSequence) -> Unit,
) {
    private val states = mutableMapOf(
        StickyModifierKey.CTRL to StickyModifierState.OFF,
        StickyModifierKey.ALT to StickyModifierState.OFF,
        StickyModifierKey.WIN to StickyModifierState.OFF,
        StickyModifierKey.SHIFT to StickyModifierState.OFF,
    )

    fun snapshot(): Map<StickyModifierKey, StickyModifierState> = states.toMap()

    val hasActiveChordModifier: Boolean
        get() = states[StickyModifierKey.CTRL]!!.isActive ||
            states[StickyModifierKey.ALT]!!.isActive ||
            states[StickyModifierKey.WIN]!!.isActive

    fun onModifierTapped(modifier: StickyModifierKey): Map<StickyModifierKey, StickyModifierState> {
        val prev = states.getValue(modifier)
        val next = prev.onTap()
        states[modifier] = next

        if (!prev.isActive && next.isActive) {
            sendScancode(modifier.scancode.code, modifier.scancode.extended, true)
        } else if (prev.isActive && !next.isActive) {
            sendScancode(modifier.scancode.code, modifier.scancode.extended, false)
        }
        return snapshot()
    }

    fun dispatchToolbarKey(scancode: XtScancode): Map<StickyModifierKey, StickyModifierState> {
        sendScancode(scancode.code, scancode.extended, true)
        sendScancode(scancode.code, scancode.extended, false)
        releaseArmedModifiers()
        return snapshot()
    }

    /**
     * Dispatches soft-keyboard text:
     * - If `Ctrl`, `Alt`, or `Win` is active (`ARMED` or `LOCKED`), translates characters to raw XT scancodes
     *   so terminal/IDE shortcuts (`Ctrl+C`, `Ctrl+Z`, `Alt+F`, `Win+R`) work cleanly without IME corruption!
     * - Otherwise sends standard Unicode characters and releases any `ARMED` `Shift`.
     */
    fun dispatchCommittedText(text: CharSequence): Map<StickyModifierKey, StickyModifierState> {
        if (text.isEmpty()) return snapshot()
        if (hasActiveChordModifier && text.length == 1) {
            val xt = RdpScancodes.fromAsciiCharForShortcut(text[0])
            if (xt != null) {
                if (text[0].isUpperCase() && !states.getValue(StickyModifierKey.SHIFT).isActive) {
                    sendScancode(RdpScancodes.LEFT_SHIFT.code, false, true)
                    sendScancode(xt.code, xt.extended, true)
                    sendScancode(xt.code, xt.extended, false)
                    sendScancode(RdpScancodes.LEFT_SHIFT.code, false, false)
                } else {
                    sendScancode(xt.code, xt.extended, true)
                    sendScancode(xt.code, xt.extended, false)
                }
                releaseArmedModifiers()
                return snapshot()
            }
        }

        if (states.getValue(StickyModifierKey.SHIFT).isActive && text.length == 1) {
            val xt = RdpScancodes.fromAsciiCharForShortcut(text[0])
            if (xt != null) {
                sendScancode(xt.code, xt.extended, true)
                sendScancode(xt.code, xt.extended, false)
                releaseArmedModifiers()
                return snapshot()
            }
        }

        sendUnicode(text)
        releaseArmedModifiers()
        return snapshot()
    }

    fun dispatchMacro(macro: RdpMacro): Map<StickyModifierKey, StickyModifierState> {
        releaseAllActiveModifiers()
        when (macro) {
            RdpMacro.CTRL_C -> sendChord(listOf(RdpScancodes.LEFT_CTRL), RdpScancodes.KEY_C)
            RdpMacro.CTRL_V -> sendChord(listOf(RdpScancodes.LEFT_CTRL), RdpScancodes.KEY_V)
            RdpMacro.ALT_TAB -> sendChord(listOf(RdpScancodes.LEFT_ALT), RdpScancodes.TAB)
            RdpMacro.CTRL_SHIFT_ESC -> sendChord(
                listOf(RdpScancodes.LEFT_CTRL, RdpScancodes.LEFT_SHIFT),
                RdpScancodes.ESC,
            )
        }
        return snapshot()
    }

    fun releaseAllActiveModifiers(): Map<StickyModifierKey, StickyModifierState> {
        for ((mod, state) in states.entries) {
            if (state.isActive) {
                sendScancode(mod.scancode.code, mod.scancode.extended, false)
                states[mod] = StickyModifierState.OFF
            }
        }
        return snapshot()
    }

    private fun releaseArmedModifiers() {
        for ((mod, state) in states.entries) {
            val next = state.onNonModifierKeyDispatched()
            if (state.isActive && !next.isActive) {
                sendScancode(mod.scancode.code, mod.scancode.extended, false)
            }
            states[mod] = next
        }
    }

    private fun sendChord(modifiers: List<XtScancode>, mainKey: XtScancode) {
        for (mod in modifiers) {
            sendScancode(mod.code, mod.extended, true)
        }
        sendScancode(mainKey.code, mainKey.extended, true)
        sendScancode(mainKey.code, mainKey.extended, false)
        for (mod in modifiers.asReversed()) {
            sendScancode(mod.code, mod.extended, false)
        }
    }
}
