package com.cloudrdp.nativeengine

import android.os.Looper
import android.view.Surface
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
 * Strict Guardrail #2: Network I/O, JNI calls, and frame decoding are strictly forbidden
 * on the Android Main Thread.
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

    internal suspend fun ensureLoaded(ioDispatcher: CoroutineDispatcher = Dispatchers.IO) {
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

    @Volatile
    private var environmentInitialized = false

    /**
     * Initializes process-wide native environment (HOME + FreeRDP config dirs) exactly once.
     * Must be called at app startup, before any GLSurfaceView/GLThread exists, so that
     * `setenv()` never races with EGL driver `getenv()` calls.
     */
    suspend fun initEnvironment(
        filesDir: String,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) {
        if (environmentInitialized) return
        withContext(ioDispatcher) {
            ensureLoaded(ioDispatcher)
            assertWorkerThread()
            loadMutex.withLock {
                if (!environmentInitialized) {
                    nativeInitEnvironment(filesDir)
                    environmentInitialized = true
                }
            }
        }
    }

    suspend fun getFreeRdpVersion(ioDispatcher: CoroutineDispatcher = Dispatchers.IO): String =
        withContext(ioDispatcher) {
            ensureLoaded(ioDispatcher)
            assertWorkerThread()
            nativeGetFreeRdpVersion()
        }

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

    internal suspend fun startSession(
        listener: NativeRdpSessionListener,
        config: RdpConnectionConfig,
        dispatcher: CoroutineDispatcher,
    ): Long = withContext(dispatcher) {
        ensureLoaded(dispatcher)
        assertWorkerThread()
        try {
            nativeStartSession(
                listener = listener,
                host = config.host.trim(),
                port = config.port,
                username = config.username.trim(),
                passwordChars = config.password,
                domain = config.domain.trim(),
                desktopWidth = config.desktopWidth,
                desktopHeight = config.desktopHeight,
                requireNla = config.requireNla,
                allowLegacyTls = config.allowLegacyTls,
                filesDir = config.filesDirPath,
            )
        } finally {
            config.wipeSecrets()
        }
    }

    internal suspend fun requestDisconnect(handle: Long, dispatcher: CoroutineDispatcher) =
        withContext(dispatcher) {
            if (handle == 0L || !isLibraryLoaded) return@withContext
            assertWorkerThread()
            nativeRequestDisconnect(handle)
        }

    internal suspend fun destroySession(handle: Long, dispatcher: CoroutineDispatcher) =
        withContext(dispatcher) {
            if (handle == 0L || !isLibraryLoaded) return@withContext
            assertWorkerThread()
            nativeDestroySession(handle)
        }

    internal suspend fun attachCodecSurface(
        handle: Long,
        codecSurface: Surface?,
        dispatcher: CoroutineDispatcher,
    ) = withContext(dispatcher) {
        if (handle == 0L || !isLibraryLoaded) return@withContext
        assertWorkerThread()
        nativeAttachCodecSurface(handle, codecSurface)
    }

    internal suspend fun detachCodecSurface(handle: Long, dispatcher: CoroutineDispatcher) =
        withContext(dispatcher) {
            if (handle == 0L || !isLibraryLoaded) return@withContext
            assertWorkerThread()
            nativeDetachCodecSurface(handle)
        }

    internal suspend fun attachSurface(
        handle: Long,
        surface: Surface?,
        dispatcher: CoroutineDispatcher,
    ) = withContext(dispatcher) {
        if (handle == 0L || !isLibraryLoaded) return@withContext
        assertWorkerThread()
        nativeAttachSurface(handle, surface)
    }

    internal suspend fun detachSurface(handle: Long, dispatcher: CoroutineDispatcher) =
        withContext(dispatcher) {
            if (handle == 0L || !isLibraryLoaded) return@withContext
            assertWorkerThread()
            nativeDetachSurface(handle)
        }

    /**
     * Called directly from the dedicated OpenGL ES `GLThread` (never the Android Main Thread)
     * to upload dirty software/RFX fallback scanlines into `GL_TEXTURE_2D` without JVM Bitmaps.
     */
    fun uploadSoftwareFrameOnGlThread(handle: Long, glTextureId: Int): Boolean {
        if (handle == 0L || !isLibraryLoaded) return false
        assertWorkerThread()
        return nativeUploadSoftwareFrameToGl(handle, glTextureId)
    }

    internal suspend fun sendMouseEvent(
        handle: Long,
        flags: Int,
        x: Int,
        y: Int,
        dispatcher: CoroutineDispatcher,
    ) = withContext(dispatcher) {
        if (handle == 0L || !isLibraryLoaded) return@withContext
        assertWorkerThread()
        nativeSendMouseEvent(handle, flags, x, y)
    }

    internal suspend fun sendKeyScancode(
        handle: Long,
        flags: Int,
        scancode: Int,
        dispatcher: CoroutineDispatcher,
    ) = withContext(dispatcher) {
        if (handle == 0L || !isLibraryLoaded) return@withContext
        assertWorkerThread()
        nativeSendKeyScancode(handle, flags, scancode)
    }

    internal suspend fun sendUnicodeKey(
        handle: Long,
        flags: Int,
        utf16Code: Int,
        dispatcher: CoroutineDispatcher,
    ) = withContext(dispatcher) {
        if (handle == 0L || !isLibraryLoaded) return@withContext
        assertWorkerThread()
        nativeSendUnicodeKey(handle, flags, utf16Code)
    }

    internal suspend fun requestDisplayResize(
        handle: Long,
        width: Int,
        height: Int,
        dispatcher: CoroutineDispatcher,
    ) = withContext(dispatcher) {
        if (handle == 0L || !isLibraryLoaded) return@withContext
        assertWorkerThread()
        nativeRequestDisplayResize(handle, width, height)
    }

    internal suspend fun pushClipboardUtf8(
        handle: Long,
        utf8Text: String,
        dispatcher: CoroutineDispatcher,
    ) = withContext(dispatcher) {
        if (handle == 0L || !isLibraryLoaded) return@withContext
        assertWorkerThread()
        nativePushClipboardUtf8(handle, utf8Text)
    }

    internal suspend fun setClipboardSyncEnabled(
        handle: Long,
        enabled: Boolean,
        dispatcher: CoroutineDispatcher,
    ) = withContext(dispatcher) {
        if (handle == 0L || !isLibraryLoaded) return@withContext
        assertWorkerThread()
        nativeSetClipboardSyncEnabled(handle, enabled)
    }

    internal suspend fun getRenderedFrames(handle: Long, dispatcher: CoroutineDispatcher): Int =
        withContext(dispatcher) {
            if (handle == 0L || !isLibraryLoaded) return@withContext 0
            assertWorkerThread()
            nativeGetRenderedFrames(handle)
        }

    internal suspend fun getDroppedFrames(handle: Long, dispatcher: CoroutineDispatcher): Int =
        withContext(dispatcher) {
            if (handle == 0L || !isLibraryLoaded) return@withContext 0
            assertWorkerThread()
            nativeGetDroppedFrames(handle)
        }

    internal suspend fun getSessionRttMs(handle: Long, dispatcher: CoroutineDispatcher): Int =
        withContext(dispatcher) {
            if (handle == 0L || !isLibraryLoaded) return@withContext 0
            assertWorkerThread()
            nativeGetSessionRttMs(handle)
        }

    private external fun nativeInitEnvironment(filesDir: String)
    private external fun nativeGetFreeRdpVersion(): String
    private external fun nativeGetBuildConfigSummary(): String

    private external fun nativeStartSession(
        listener: NativeRdpSessionListener,
        host: String,
        port: Int,
        username: String,
        passwordChars: CharArray,
        domain: String,
        desktopWidth: Int,
        desktopHeight: Int,
        requireNla: Boolean,
        allowLegacyTls: Boolean,
        filesDir: String,
    ): Long

    private external fun nativeRequestDisconnect(handle: Long)
    private external fun nativeDestroySession(handle: Long)
    private external fun nativeAttachCodecSurface(handle: Long, codecSurface: Surface?)
    private external fun nativeDetachCodecSurface(handle: Long)
    private external fun nativeAttachSurface(handle: Long, surface: Surface?)
    private external fun nativeDetachSurface(handle: Long)
    private external fun nativeUploadSoftwareFrameToGl(handle: Long, texId: Int): Boolean
    private external fun nativeSendMouseEvent(handle: Long, flags: Int, x: Int, y: Int)
    private external fun nativeSendKeyScancode(handle: Long, flags: Int, scancode: Int)
    private external fun nativeSendUnicodeKey(handle: Long, flags: Int, utf16Code: Int)
    private external fun nativeRequestDisplayResize(handle: Long, width: Int, height: Int)
    private external fun nativePushClipboardUtf8(handle: Long, utf8Text: String)
    private external fun nativeSetClipboardSyncEnabled(handle: Long, enabled: Boolean)
    private external fun nativeGetRenderedFrames(handle: Long): Int
    private external fun nativeGetDroppedFrames(handle: Long): Int
    private external fun nativeGetSessionRttMs(handle: Long): Int
}
