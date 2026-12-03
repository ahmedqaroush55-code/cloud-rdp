package com.cloudrdp.nativeengine

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DisplayResizeDebounceTest {

    @Test
    fun `debounces rapid resize events by 300ms and aligns to multiples of 2`() = runTest {
        val dispatched = mutableListOf<Pair<Int, Int>>()
        val debouncer = DisplayResizeDebouncer(
            scope = backgroundScope,
            debounceMs = 300L,
            onDispatchResize = { w, h -> dispatched.add(w to h) },
        )

        debouncer.onViewportChanged(1081, 2105)
        advanceTimeBy(150L)
        // Rotation / soft keyboard animation still settling
        debouncer.onViewportChanged(1081, 1453)
        advanceTimeBy(299L)
        assertEquals(0, dispatched.size)

        advanceTimeBy(2L)
        assertEquals(1, dispatched.size)
        assertEquals(1080 to 1452, dispatched.single())
    }

    @Test
    fun `skips duplicate resize if aligned dimensions match previous layout`() = runTest {
        var count = 0
        val debouncer = DisplayResizeDebouncer(
            scope = backgroundScope,
            debounceMs = 300L,
            onDispatchResize = { _, _ -> count++ },
        )

        debouncer.onViewportChanged(1280, 720)
        advanceTimeBy(305L)
        assertEquals(1, count)

        // 1281 -> aligns to 1280, 721 -> aligns to 720 (unchanged)
        debouncer.onViewportChanged(1281, 721)
        advanceTimeBy(305L)
        assertEquals(1, count)
    }
}
