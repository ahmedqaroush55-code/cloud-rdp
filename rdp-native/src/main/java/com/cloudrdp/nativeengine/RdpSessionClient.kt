package com.cloudrdp.nativeengine

import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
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
 * Debounces dynamic display resize (`DISP`) requests by [debounceMs] (300ms default)
 * and enforces FreeRDP/Windows even-pixel alignment (`width % 2 == 0`, `height % 2 == 0`).
 */
class DisplayResizeDebouncer(
    private val scope: CoroutineScope,
    private val debounceMs: Long = 300L,
    private val onDispatchResize: suspend (alignedWidth: Int, alignedHeight: Int) -> Unit,
) {
    private var pendingJob: Job? = null
    private var lastSentWidth: Int = 0
    private var lastSentHeight: Int = 0

    fun onViewportChanged(rawWidth: Int, rawHeight: Int) {
        if (rawWidth <= 0 || rawHeight <= 0) return
        val alignedW = rawWidth.coerceIn(320, 4096) and 1.inv()
        val alignedH = rawHeight.coerceIn(240, 4096) and 1.inv()

        pendingJob?.cancel()
        pendingJob = scope.launch {
            delay(debounceMs)
            if (alignedW != lastSentWidth || alignedH != lastSentHeight) {
                lastSentWidth = alignedW
                lastSentHeight = alignedH
                onDispatchResize(alignedW, alignedH)
            }
        }
    }

    fun reset(initialWidth: Int = 0, initialHeight: Int = 0) {
        pendingJob?.cancel()
        pendingJob = null
        lastSentWidth = initialWidth
        lastSentHeight = initialHeight
    }
}

/**
 * High-level coroutine-driven RDP session controller.
 *
 * Serializes all JNI mutations and input dispatches through a dedicated FIFO worker lane on
 * [Dispatchers.IO] so zero JNI work ever runs on the Android Main Thread.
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

    private val _videoPipelineMode = MutableStateFlow(VideoPipelineMode.SOFTWARE_FALLBACK)
    val videoPipelineMode: StateFlow<VideoPipelineMode> = _videoPipelineMode.asStateFlow()

    private val _clipboardSyncEnabled = MutableStateFlow(true)
    val clipboardSyncEnabled: StateFlow<Boolean> = _clipboardSyncEnabled.asStateFlow()

    private val _remoteClipboardText = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val remoteClipboardText: SharedFlow<String> = _remoteClipboardText.asSharedFlow()

    private val _softwareFrameSignal = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val softwareFrameSignal: SharedFlow<Unit> = _softwareFrameSignal.asSharedFlow()

    private val _hudStats = MutableStateFlow(SessionHudStats())
    val hudStats: StateFlow<SessionHudStats> = _hudStats.asStateFlow()

    private val _pendingCertificate = MutableStateFlow<PendingCertificatePrompt?>(null)
    val pendingCertificate: StateFlow<PendingCertificatePrompt?> = _pendingCertificate.asStateFlow()

    private val _transportDropSignal = MutableSharedFlow<Pair<String, Int>>(
        replay = 0,
        extraBufferCapacity = 2,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val transportDropSignal: SharedFlow<Pair<String, Int>> = _transportDropSignal.asSharedFlow()

    @Volatile
    private var activeHandle: Long = 0L

    @Volatile
    private var activeSessionGeneration: Long = 0L

    @Volatile
    private var suppressDropEvents: Boolean = false

    @Volatile
    private var latestCodecSurface: Surface? = null

    @Volatile
    private var latestRawSurface: Surface? = null

    @Volatile
    private var lastRemoteClipEchoGuard: String? = null

    private val resizeDebouncer = DisplayResizeDebouncer(
        scope = scope,
        debounceMs = 300L,
        onDispatchResize = { alignedW, alignedH ->
            commandChannel.trySend {
                val handle = activeHandle
                if (handle != 0L) {
                    FreeRdpBridge.requestDisplayResize(handle, alignedW, alignedH, ioLane)
                }
            }
        },
    )

    init {
        scope.launch {
            for (cmd in commandChannel) {
                runCatching { cmd() }.onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    android.util.Log.e("RdpSessionClient", "Session command failed", err)
                    if (!suppressDropEvents) {
                        _transportDropSignal.tryEmit(
                            "Internal session error: ${err.message ?: err::class.java.simpleName}" to -501,
                        )
                    }
                }
            }
        }
        scope.launch(baseDispatcher) {
            var prevFrames = 0
            var prevHandle = 0L
            while (true) {
                delay(1_000L)
                val handle = activeHandle
                if (handle != 0L && _state.value is RdpSessionState.Connected) {
                    val totalFrames = FreeRdpBridge.getRenderedFrames(handle, baseDispatcher)
                    val dropped = FreeRdpBridge.getDroppedFrames(handle, baseDispatcher)
                    val rtt = FreeRdpBridge.getSessionRttMs(handle, baseDispatcher)
                    val fps = if (handle == prevHandle) {
                        (totalFrames - prevFrames).coerceAtLeast(0)
                    } else {
                        totalFrames.coerceAtLeast(0)
                    }
                    prevFrames = totalFrames
                    prevHandle = handle
                    _hudStats.value = SessionHudStats(
                        fps = fps,
                        rttMs = rtt,
                        droppedFrames = dropped,
                    )
                } else {
                    prevFrames = 0
                    prevHandle = 0L
                    if (_hudStats.value != SessionHudStats()) {
                        _hudStats.value = SessionHudStats()
                    }
                }
            }
        }
    }

    fun connect(
        config: RdpConnectionConfig,
        viaSshTunnel: Boolean = false,
        preserveReconnectingUi: Boolean = false,
        evaluateCertificate: (suspend (RdpCertificateInfo) -> CertificateGateDecision)? = null,
        onFirstUseApproved: (suspend (RdpCertificateInfo) -> Unit)? = null,
    ) {
        suppressDropEvents = false
        val generation = ++activeSessionGeneration
        if (!preserveReconnectingUi) {
            _state.value = RdpSessionState.Connecting(
                host = config.logicalTargetHost,
                port = config.logicalTargetPort,
                viaSshTunnel = viaSshTunnel,
            )
        }
        _videoPipelineMode.value = VideoPipelineMode.SOFTWARE_FALLBACK
        resizeDebouncer.reset(config.desktopWidth, config.desktopHeight)

        commandChannel.trySend {
            val previous = activeHandle
            if (previous != 0L) {
                activeHandle = 0L
                FreeRdpBridge.destroySession(previous, ioLane)
            }

            val listener = object : NativeRdpSessionListener {
                override fun onConnecting() {
                    if (generation != activeSessionGeneration) return
                    if (_state.value !is RdpSessionState.Reconnecting) {
                        _state.value = RdpSessionState.Connecting(
                            host = config.logicalTargetHost,
                            port = config.logicalTargetPort,
                            viaSshTunnel = viaSshTunnel,
                        )
                    }
                }

                override fun onConnected(width: Int, height: Int) {
                    if (generation != activeSessionGeneration) return
                    _state.value = RdpSessionState.Connected(width, height)
                }

                override fun onDisconnected(reason: String, errorCode: Int) {
                    if (generation != activeSessionGeneration) return
                    _pendingCertificate.value?.reject()
                    _pendingCertificate.value = null
                    if (!suppressDropEvents) {
                        _state.value = RdpSessionState.Disconnected(reason, errorCode)
                    }
                }

                override fun onError(message: String, errorCode: Int) {
                    if (generation != activeSessionGeneration) return
                    _pendingCertificate.value?.reject()
                    _pendingCertificate.value = null
                    if (!suppressDropEvents) {
                        _transportDropSignal.tryEmit(message to errorCode)
                    }
                }

                override fun onVideoModeChanged(hardwareH264: Boolean) {
                    if (generation != activeSessionGeneration) return
                    _videoPipelineMode.value = if (hardwareH264) {
                        VideoPipelineMode.HARDWARE_H264_OES
                    } else {
                        VideoPipelineMode.SOFTWARE_FALLBACK
                    }
                }

                override fun onSoftwareFrameAvailable() {
                    if (generation != activeSessionGeneration) return
                    _softwareFrameSignal.tryEmit(Unit)
                }

                override fun onRemoteClipboardText(utf8Text: String) {
                    if (generation != activeSessionGeneration) return
                    if (_clipboardSyncEnabled.value && utf8Text.isNotEmpty()) {
                        lastRemoteClipEchoGuard = utf8Text
                        _remoteClipboardText.tryEmit(utf8Text)
                    }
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
                    val certInfo = RdpCertificateInfo(
                        host = config.logicalTargetHost,
                        port = config.logicalTargetPort,
                        commonName = commonName,
                        subject = subject,
                        issuer = issuer,
                        sha256Fingerprint = fingerprint,
                        isChanged = isChanged,
                        oldFingerprint = oldFingerprint,
                    )

                    return runCatching { verifyCertificateBlocking(certInfo) }
                        .onFailure {
                            android.util.Log.e("RdpSessionClient", "Certificate verification failed", it)
                        }
                        .getOrDefault(0)
                }

                private fun verifyCertificateBlocking(certInfo: RdpCertificateInfo): Int {
                    if (evaluateCertificate != null) {
                        val gate = runBlocking { evaluateCertificate(certInfo) }
                        when (gate) {
                            is CertificateGateDecision.TrustedSilently -> return 1
                            is CertificateGateDecision.AbortMitmDetected -> {
                                suppressDropEvents = true
                                return 0
                            }
                            is CertificateGateDecision.PromptUserFirstUse -> Unit
                        }
                    }

                    val deferred = CompletableDeferred<Boolean>()
                    val prompt = PendingCertificatePrompt(
                        certificate = certInfo,
                        decision = deferred,
                    )
                    _pendingCertificate.value = prompt
                    val approved = runBlocking {
                        val ok = withTimeoutOrNull(60_000L) { deferred.await() } ?: false
                        if (ok && onFirstUseApproved != null) {
                            onFirstUseApproved(certInfo)
                        }
                        ok
                    }
                    if (_pendingCertificate.value === prompt) {
                        _pendingCertificate.value = null
                    }
                    return if (approved) 1 else 0
                }
            }

            val newHandle = FreeRdpBridge.startSession(listener, config, ioLane)
            if (newHandle == 0L) {
                if (!suppressDropEvents) {
                    _transportDropSignal.tryEmit("Failed to initialize FreeRDP session" to -1)
                }
                return@trySend
            }
            activeHandle = newHandle
            FreeRdpBridge.setClipboardSyncEnabled(newHandle, _clipboardSyncEnabled.value, ioLane)

            val codecSurface = latestCodecSurface
            if (codecSurface != null && codecSurface.isValid) {
                FreeRdpBridge.attachCodecSurface(newHandle, codecSurface, ioLane)
            }

            val rawSurface = latestRawSurface
            if (rawSurface != null && rawSurface.isValid) {
                FreeRdpBridge.attachSurface(newHandle, rawSurface, ioLane)
            }
        }
    }

    fun markReconnecting(attempt: Int, maxAttempts: Int, delayMs: Long) {
        suppressDropEvents = true
        activeSessionGeneration++
        _pendingCertificate.value?.reject()
        _pendingCertificate.value = null
        _state.value = RdpSessionState.Reconnecting(attempt, maxAttempts, delayMs)
        commandChannel.trySend {
            val handle = activeHandle
            if (handle != 0L) {
                activeHandle = 0L
                FreeRdpBridge.requestDisconnect(handle, ioLane)
                FreeRdpBridge.destroySession(handle, ioLane)
            }
        }
    }

    fun failTerminal(message: String, errorCode: Int) {
        suppressDropEvents = true
        activeSessionGeneration++
        _pendingCertificate.value?.reject()
        _pendingCertificate.value = null
        _state.value = RdpSessionState.Error(message, errorCode)
        commandChannel.trySend {
            val handle = activeHandle
            if (handle != 0L) {
                activeHandle = 0L
                FreeRdpBridge.requestDisconnect(handle, ioLane)
                FreeRdpBridge.destroySession(handle, ioLane)
            }
        }
    }

    fun disconnect() {
        suppressDropEvents = true
        activeSessionGeneration++
        _pendingCertificate.value?.reject()
        _pendingCertificate.value = null
        resizeDebouncer.reset()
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

    fun attachCodecSurface(surface: Surface) {
        latestCodecSurface = surface
        commandChannel.trySend {
            val handle = activeHandle
            if (handle != 0L && surface.isValid) {
                FreeRdpBridge.attachCodecSurface(handle, surface, ioLane)
            }
        }
    }

    /**
     * Detaches the codec surface on the serialized IO lane and only then releases
     * [surfaceToRelease], so `Surface.release()` can never race `ANativeWindow_fromSurface`.
     */
    fun detachCodecSurface(surfaceToRelease: Surface? = null, afterRelease: (() -> Unit)? = null) {
        if (surfaceToRelease == null || latestCodecSurface === surfaceToRelease) {
            latestCodecSurface = null
        }
        val sent = commandChannel.trySend {
            try {
                val handle = activeHandle
                if (handle != 0L) {
                    FreeRdpBridge.detachCodecSurface(handle, ioLane)
                }
            } finally {
                runCatching { surfaceToRelease?.release() }
                runCatching { afterRelease?.invoke() }
            }
        }
        if (sent.isFailure) {
            runCatching { surfaceToRelease?.release() }
            runCatching { afterRelease?.invoke() }
        }
    }

    fun attachSurface(surface: Surface) {
        latestRawSurface = surface
        commandChannel.trySend {
            val handle = activeHandle
            if (handle != 0L && surface.isValid) {
                FreeRdpBridge.attachSurface(handle, surface, ioLane)
            }
        }
    }

    fun detachSurface() {
        latestRawSurface = null
        commandChannel.trySend {
            val handle = activeHandle
            if (handle != 0L) {
                FreeRdpBridge.detachSurface(handle, ioLane)
            }
        }
    }

    fun uploadSoftwareFrameOnGlThread(glTextureId: Int): Boolean {
        val handle = activeHandle
        if (handle == 0L) return false
        return FreeRdpBridge.uploadSoftwareFrameOnGlThread(handle, glTextureId)
    }

    fun onViewportResized(widthPx: Int, heightPx: Int) {
        if (_state.value is RdpSessionState.Connected) {
            resizeDebouncer.onViewportChanged(widthPx, heightPx)
        }
    }

    fun setClipboardSyncEnabled(enabled: Boolean) {
        _clipboardSyncEnabled.value = enabled
        commandChannel.trySend {
            val handle = activeHandle
            if (handle != 0L) {
                FreeRdpBridge.setClipboardSyncEnabled(handle, enabled, ioLane)
            }
        }
    }

    fun pushLocalClipboardText(utf8Text: String) {
        if (!_clipboardSyncEnabled.value || utf8Text.isEmpty()) return
        if (utf8Text == lastRemoteClipEchoGuard) return
        commandChannel.trySend {
            val handle = activeHandle
            if (handle != 0L) {
                FreeRdpBridge.pushClipboardUtf8(handle, utf8Text, ioLane)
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

    fun sendLeftButton(down: Boolean, x: Int, y: Int) {
        commandChannel.trySend {
            val handle = activeHandle
            if (handle == 0L) return@trySend
            val flags = if (down) {
                RdpPointerFlags.BUTTON1_LEFT or RdpPointerFlags.DOWN
            } else {
                RdpPointerFlags.BUTTON1_LEFT
            }
            FreeRdpBridge.sendMouseEvent(handle, flags, x, y, ioLane)
        }
    }

    fun sendRightButton(down: Boolean, x: Int, y: Int) {
        commandChannel.trySend {
            val handle = activeHandle
            if (handle == 0L) return@trySend
            val flags = if (down) {
                RdpPointerFlags.BUTTON2_RIGHT or RdpPointerFlags.DOWN
            } else {
                RdpPointerFlags.BUTTON2_RIGHT
            }
            FreeRdpBridge.sendMouseEvent(handle, flags, x, y, ioLane)
        }
    }

    fun sendWheelScroll(horizontal: Boolean, deltaUnits: Int, x: Int, y: Int) {
        if (deltaUnits == 0) return
        commandChannel.trySend {
            val handle = activeHandle
            if (handle == 0L) return@trySend
            val flags = RdpPointerFlags.encodeWheelFlags(horizontal, deltaUnits)
            FreeRdpBridge.sendMouseEvent(handle, flags, x, y, ioLane)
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
