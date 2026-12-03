package com.cloudrdp.input

/**
 * Pointer interaction mode toggled from the floating session toolbar.
 */
enum class InteractionMode {
    /** Relative laptop-like touchpad movement with velocity-based acceleration. */
    TRACKPAD,

    /** Direct absolute touch mapping through the inverse GPU viewport matrix. */
    DIRECT_TOUCH,
}

/**
 * 3-state sticky modifier cycle (`OFF` -> 1 tap `ARMED` -> 2 taps `LOCKED` -> `OFF`)
 * for `Ctrl`, `Alt`, `Win`, and `Shift` toolbar keys.
 */
enum class StickyModifierState {
    OFF,
    ARMED,
    LOCKED;

    fun onTap(): StickyModifierState = when (this) {
        OFF -> ARMED
        ARMED -> LOCKED
        LOCKED -> OFF
    }

    fun onNonModifierKeyDispatched(): StickyModifierState = when (this) {
        OFF -> OFF
        ARMED -> OFF
        LOCKED -> LOCKED
    }

    val isActive: Boolean
        get() = this != OFF
}
