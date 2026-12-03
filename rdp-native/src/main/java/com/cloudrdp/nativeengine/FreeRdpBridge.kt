package com.cloudrdp.nativeengine

import android.os.Looper
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Immutable snapshot of the native FreeRDP 3.x engine runtime configuration.
 */
data class NativeEngineInfo(
    val freeRdpVersion: String,
    val buildConfigSummary: String,
    val supportsGfxH264: Boolean,
    val supportsMediaCodec: Boolean,
    val supportsOpenH264: Boolean,
)

/**
 * Thread-safe Kotlin bridge to `librdp-native.so` (`libfreerdp3`, `libfreerdp-client3`, `libwinpr3`).
 *
 * Strict Guardrail #2: Network I/O, JNI calls, and library loading are strictly forbidden
 * on the Android Main Thread and always dispatched onto [Dispatchers.IO].
 */
object FreeRdpBridge {

    private val loadMutex = Mutex()

    @Volatile
    private var isLibraryLoaded = false

    internal fun assertWorkerThread(isMainThreadCheck: () -> Boolean = ::isAndroidMainThread) {
        check(!isMainThreadCheck()) {
            "Strict Guardrail Violation: JNI calls must never execute on the Android Main Thread."
        }
    }

    private fun isAndroidMainThread(): Boolean {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return false
        return Looper.myLooper() === mainLooper
    }

    private suspend fun ensureLoaded(ioDispatcher: CoroutineDispatcher = Dispatchers.IO) {
        if (isLibraryLoaded) return
        withContext(ioDispatcher) {
            assertWorkerThread()
            loadMutex.withLock {
                if (!isLibraryLoaded) {
                    System.loadLibrary("rdp-native")
                    isLibraryLoaded = true
                }
            }
        }
    }

    /**
     * Queries `freerdp_get_version_string()` off the main thread.
     */
    suspend fun getFreeRdpVersion(ioDispatcher: CoroutineDispatcher = Dispatchers.IO): String =
        withContext(ioDispatcher) {
            ensureLoaded(ioDispatcher)
            assertWorkerThread()
            nativeGetFreeRdpVersion()
        }

    /**
     * Queries full FreeRDP 3.x + WinPR + OpenSSL + OpenH264 build capabilities off the main thread.
     */
    suspend fun queryNativeEngineInfo(
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): NativeEngineInfo = withContext(ioDispatcher) {
        ensureLoaded(ioDispatcher)
        assertWorkerThread()
        val version = nativeGetFreeRdpVersion()
        val config = nativeGetBuildConfigSummary()
        NativeEngineInfo(
            freeRdpVersion = version,
            buildConfigSummary = config,
            supportsGfxH264 = config.contains("WITH_GFX_H264=ON") || config.contains("WITH_GFX_H264=TRUE"),
            supportsMediaCodec = config.contains("WITH_MEDIACODEC=ON") || config.contains("WITH_MEDIACODEC=TRUE"),
            supportsOpenH264 = config.contains("WITH_OPENH264=ON") || config.contains("WITH_OPENH264=TRUE"),
        )
    }

    private external fun nativeGetFreeRdpVersion(): String
    private external fun nativeGetBuildConfigSummary(): String
}
