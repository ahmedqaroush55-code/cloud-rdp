package com.cloudrdp.nativeengine

import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

data class PendingCertificatePrompt(
    val certificate: RdpCertificateInfo,
    private val decision: CompletableDeferred<Boolean>,
) {
    fun accept() {
        decision.complete(true)
    }

    fun reject() {
        decision.complete(false)
    }
}

/**
 * High-level coroutine-driven RDP session controller.
 *
 * Serializes all JNI mutations and input dispatches through a dedicated FIFO worker lane on
 * [Dispatchers.IO] so zero JNI work ever runs on the Android Main Thread while preserving
 * strict mouse/keyboard event ordering.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RdpSessionClient(
    baseDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val ioLane: CoroutineDispatcher = baseDispatcher.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + ioLane)
    private val commandChannel = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    private val _state = MutableStateFlow<RdpSessionState>(RdpSessionState.Idle)
    val state: StateFlow<RdpSessionState> = _state.asStateFlow()

    private val _pendingCertificate = MutableStateFlow<PendingCertificatePrompt?>(null)
    val pendingCertificate: StateFlow<PendingCertificatePrompt?> = _pendingCertificate.asStateFlow()

    @Volatile
    private var activeHandle: Long = 0L

    @Volatile
    private var latestSurface: Surface? = null

    init {
        scope.launch {
            for (cmd in commandChannel) {
                runCatching { cmd() }
            }
        }
    }

    fun connect(config: RdpConnectionConfig) {
        _state.value = RdpSessionState.Connecting(config.host, config.port)
        commandChannel.trySend {
            val previous = activeHandle
            if (previous != 0L) {
                activeHandle = 0L
                FreeRdpBridge.destroySession(previous, ioLane)
            }

            val listener = object : NativeRdpSessionListener {
                override fun onConnecting() {
                    _state.value = RdpSessionState.Connecting(config.host, config.port)
                }

                override fun onConnected(width: Int, height: Int) {
                    _state.value = RdpSessionState.Connected(width, height)
                }

                override fun onDisconnected(reason: String, errorCode: Int) {
                    _pendingCertificate.value?.reject()
                    _pendingCertificate.value = null
                    _state.value = RdpSessionState.Disconnected(reason, errorCode)
                }

                override fun onError(message: String, errorCode: Int) {
                    _pendingCertificate.value?.reject()
                    _pendingCertificate.value = null
                    _state.value = RdpSessionState.Error(message, errorCode)
                }

                override fun onVerifyCertificate(
                    host: String,
                    port: Int,
                    commonName: String,
                    subject: String,
                    issuer: String,
                    fingerprint: String,
                    isChanged: Boolean,
                    oldFingerprint: String?,
                ): Int {
                    // Invoked on the dedicated native C++ FreeRdpWorker thread (never Main Thread)
                    val deferred = CompletableDeferred<Boolean>()
                    val prompt = PendingCertificatePrompt(
                        certificate = RdpCertificateInfo(
                            host = host,
                            port = port,
                            commonName = commonName,
                            subject = subject,
                            issuer = issuer,
                            sha256Fingerprint = fingerprint,
                            isChanged = isChanged,
                            oldFingerprint = oldFingerprint,
                        ),
                        decision = deferred,
                    )
                    _pendingCertificate.value = prompt
                    val approved = runBlocking {
                        withTimeoutOrNull(60_000L) { deferred.await() } ?: false
                    }
                    if (_pendingCertificate.value === prompt) {
                        _pendingCertificate.value = null
                    }
                    return if (approved) 1 else 0
                }
            }

            val newHandle = FreeRdpBridge.startSession(listener, config, ioLane)
            if (newHandle == 0L) {
                _state.value = RdpSessionState.Error("Failed to initialize FreeRDP session", -1)
                return@trySend
            }
            activeHandle = newHandle

            val surface = latestSurface
            if (surface != null && surface.isValid) {
                FreeRdpBridge.attachSurface(newHandle, surface, ioLane)
            }
        }
    }

    fun disconnect() {
        _pendingCertificate.value?.reject()
        _pendingCertificate.value = null
        commandChannel.trySend {
            val handle = activeHandle
            if (handle != 0L) {
                activeHandle = 0L
                FreeRdpBridge.requestDisconnect(handle, ioLane)
                FreeRdpBridge.destroySession(handle, ioLane)
            }
            if (_state.value !is RdpSessionState.Idle) {
                _state.value = RdpSessionState.Idle
            }
        }
    }

    fun attachSurface(surface: Surface) {
        latestSurface = surface
        commandChannel.trySend {
            val handle = activeHandle
            if (handle != 0L && surface.isValid) {
                FreeRdpBridge.attachSurface(handle, surface, ioLane)
            }
        }
    }

    fun detachSurface() {
        latestSurface = null
        commandChannel.trySend {
            val handle = activeHandle
            if (handle != 0L) {
                FreeRdpBridge.detachSurface(handle, ioLane)
            }
        }
    }

    fun sendLeftClickTap(x: Int, y: Int) {
        commandChannel.trySend {
            val handle = activeHandle
            if (handle == 0L) return@trySend
            FreeRdpBridge.sendMouseEvent(handle, RdpPointerFlags.MOVE, x, y, ioLane)
            FreeRdpBridge.sendMouseEvent(
                handle,
                RdpPointerFlags.BUTTON1_LEFT or RdpPointerFlags.DOWN,
                x,
                y,
                ioLane,
            )
            FreeRdpBridge.sendMouseEvent(handle, RdpPointerFlags.BUTTON1_LEFT, x, y, ioLane)
        }
    }

    fun sendPointerMove(x: Int, y: Int) {
        commandChannel.trySend {
            val handle = activeHandle
            if (handle == 0L) return@trySend
            FreeRdpBridge.sendMouseEvent(handle, RdpPointerFlags.MOVE, x, y, ioLane)
        }
    }

    fun sendScancodeKey(scancode: Int, extended: Boolean, down: Boolean) {
        commandChannel.trySend {
            val handle = activeHandle
            if (handle == 0L) return@trySend
            var flags = if (down) RdpKeyFlags.DOWN else RdpKeyFlags.RELEASE
            if (extended) {
                flags = flags or RdpKeyFlags.EXTENDED
            }
            FreeRdpBridge.sendKeyScancode(handle, flags, scancode, ioLane)
        }
    }

    fun sendScancodePressAndRelease(scancode: Int, extended: Boolean = false) {
        sendScancodeKey(scancode, extended, down = true)
        sendScancodeKey(scancode, extended, down = false)
    }

    fun sendUnicodeText(text: CharSequence) {
        if (text.isEmpty()) return
        val snapshot = text.toString()
        commandChannel.trySend {
            val handle = activeHandle
            if (handle == 0L) return@trySend
            for (ch in snapshot) {
                val code = ch.code
                FreeRdpBridge.sendUnicodeKey(handle, 0, code, ioLane)
                FreeRdpBridge.sendUnicodeKey(handle, RdpKeyFlags.RELEASE, code, ioLane)
            }
        }
    }

    fun close() {
        disconnect()
        commandChannel.trySend {
            scope.cancel()
        }
    }
}
