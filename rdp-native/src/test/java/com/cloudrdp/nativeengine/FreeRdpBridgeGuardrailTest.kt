package com.cloudrdp.nativeengine

import org.junit.Assert.assertThrows
import org.junit.Test

class FreeRdpBridgeGuardrailTest {

    @Test
    fun `assertWorkerThread rejects main thread invocation`() {
        assertThrows(IllegalStateException::class.java) {
            FreeRdpBridge.assertWorkerThread(isMainThreadCheck = { true })
        }
    }

    @Test
    fun `assertWorkerThread permits background worker thread`() {
        FreeRdpBridge.assertWorkerThread(isMainThreadCheck = { false })
    }
}
