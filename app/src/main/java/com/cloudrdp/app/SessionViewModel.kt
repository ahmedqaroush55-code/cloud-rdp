package com.cloudrdp.app

import android.app.Application
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.cloudrdp.input.GestureEffect
import com.cloudrdp.input.InteractionMode
import com.cloudrdp.input.RdpMacro
import com.cloudrdp.input.StickyModifierController
import com.cloudrdp.input.StickyModifierKey
import com.cloudrdp.input.StickyModifierState
import com.cloudrdp.input.ViewportCoordinateMapper
import com.cloudrdp.input.XtScancode
import com.cloudrdp.nativeengine.FreeRdpBridge
import com.cloudrdp.nativeengine.NativeEngineInfo
import com.cloudrdp.nativeengine.PendingCertificatePrompt
import com.cloudrdp.nativeengine.RdpConnectionConfig
import com.cloudrdp.nativeengine.RdpSessionClient
import com.cloudrdp.nativeengine.RdpSessionState
import com.cloudrdp.nativeengine.SessionHudStats
import com.cloudrdp.nativeengine.VideoPipelineMode
import com.cloudrdp.security.RdpSecurityPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class ResolutionPreset(val label: String, val width: Int, val height: Int) {
    HD_720P("1280 × 720 (HD • Low Bandwidth)", 1280, 720),
    HD_PLUS_900P("1600 × 900 (HD+)", 1600, 900),
    FHD_1080P("1920 × 1080 (Full HD)", 1920, 1080),
}

class SessionViewModel(application: Application) : AndroidViewModel(application) {

    private val sessionClient = RdpSessionClient()

    private val stickyModifierController = StickyModifierController(
        sendScancode = { code, extended, down ->
            sessionClient.sendScancodeKey(code, extended, down)
        },
        sendUnicode = { text ->
            sessionClient.sendUnicodeText(text)
        },
    )

    val sessionState: StateFlow<RdpSessionState> = sessionClient.state
    val videoPipelineMode: StateFlow<VideoPipelineMode> = sessionClient.videoPipelineMode
    val clipboardSyncEnabled: StateFlow<Boolean> = sessionClient.clipboardSyncEnabled
    val remoteClipboardText: SharedFlow<String> = sessionClient.remoteClipboardText
    val softwareFrameSignal: SharedFlow<Unit> = sessionClient.softwareFrameSignal
    val hudStats: StateFlow<SessionHudStats> = sessionClient.hudStats
    val pendingCertificate: StateFlow<PendingCertificatePrompt?> = sessionClient.pendingCertificate

    private val _engineInfo = MutableStateFlow<NativeEngineInfo?>(null)
    val engineInfo: StateFlow<NativeEngineInfo?> = _engineInfo.asStateFlow()

    private val _interactionMode = MutableStateFlow(InteractionMode.TRACKPAD)
    val interactionMode: StateFlow<InteractionMode> = _interactionMode.asStateFlow()

    private val _modifierStates = MutableStateFlow(stickyModifierController.snapshot())
    val modifierStates: StateFlow<Map<StickyModifierKey, StickyModifierState>> =
        _modifierStates.asStateFlow()

    private val _magnifierEnabled = MutableStateFlow(false)
    val magnifierEnabled: StateFlow<Boolean> = _magnifierEnabled.asStateFlow()

    private val _showLatencyHud = MutableStateFlow(true)
    val showLatencyHud: StateFlow<Boolean> = _showLatencyHud.asStateFlow()

    private val filesDirPath: String = application.filesDir.absolutePath

    init {
        viewModelScope.launch {
            runCatching { FreeRdpBridge.queryNativeEngineInfo() }
                .onSuccess { _engineInfo.value = it }
        }
    }

    fun startConnection(
        host: String,
        portText: String,
        username: String,
        passwordText: String,
        domain: String,
        preset: ResolutionPreset,
        requireNla: Boolean,
        allowLegacyTls: Boolean,
    ): String? {
        val trimmedHost = host.trim()
        if (trimmedHost.isEmpty()) {
            return "Server host or IP is required."
        }
        val port = portText.trim().toIntOrNull()
        if (port == null || port !in 1..65535) {
            return "Port must be between 1 and 65535."
        }
        val policy = runCatching {
            RdpSecurityPolicy(
                requireNla = requireNla,
                allowLegacyTls = allowLegacyTls,
            )
        }.getOrElse { err ->
            return err.message ?: "Invalid security configuration."
        }

        val config = RdpConnectionConfig(
            host = trimmedHost,
            port = port,
            username = username.trim(),
            password = passwordText.toCharArray(),
            domain = domain.trim(),
            desktopWidth = ViewportCoordinateMapper.alignEvenDesktopSize(preset.width),
            desktopHeight = ViewportCoordinateMapper.alignEvenDesktopSize(preset.height),
            requireNla = policy.requireNla,
            allowLegacyTls = policy.allowLegacyTls,
            filesDirPath = filesDirPath,
        )
        _modifierStates.value = stickyModifierController.releaseAllActiveModifiers()
        sessionClient.connect(config)
        return null
    }

    fun disconnectSession() {
        _modifierStates.value = stickyModifierController.releaseAllActiveModifiers()
        sessionClient.disconnect()
    }

    fun onCodecSurfaceReady(surface: Surface) {
        sessionClient.attachCodecSurface(surface)
    }

    fun onCodecSurfaceReleased() {
        sessionClient.detachCodecSurface()
    }

    fun uploadSoftwareFrameOnGlThread(texId: Int): Boolean =
        sessionClient.uploadSoftwareFrameOnGlThread(texId)

    fun onViewportSizeChanged(widthPx: Int, heightPx: Int) {
        sessionClient.onViewportResized(widthPx, heightPx)
    }

    fun toggleInteractionMode() {
        _interactionMode.value = when (_interactionMode.value) {
            InteractionMode.TRACKPAD -> InteractionMode.DIRECT_TOUCH
            InteractionMode.DIRECT_TOUCH -> InteractionMode.TRACKPAD
        }
    }

    fun toggleMagnifier() {
        _magnifierEnabled.value = !_magnifierEnabled.value
    }

    fun toggleLatencyHud() {
        _showLatencyHud.value = !_showLatencyHud.value
    }

    fun toggleClipboardSync() {
        sessionClient.setClipboardSyncEnabled(!clipboardSyncEnabled.value)
    }

    fun onLocalClipboardChanged(utf8Text: String) {
        sessionClient.pushLocalClipboardText(utf8Text)
    }

    fun onModifierTapped(modifier: StickyModifierKey) {
        _modifierStates.value = stickyModifierController.onModifierTapped(modifier)
    }

    fun onEssentialKeyTapped(scancode: XtScancode) {
        _modifierStates.value = stickyModifierController.dispatchToolbarKey(scancode)
    }

    fun onTriggerMacro(macro: RdpMacro) {
        _modifierStates.value = stickyModifierController.dispatchMacro(macro)
    }

    fun onGestureEffect(effect: GestureEffect) {
        when (effect) {
            is GestureEffect.MovePointer -> sessionClient.sendPointerMove(effect.x, effect.y)
            is GestureEffect.LeftButton -> sessionClient.sendLeftButton(effect.down, effect.x, effect.y)
            is GestureEffect.RightButton -> sessionClient.sendRightButton(effect.down, effect.x, effect.y)
            is GestureEffect.WheelScroll -> sessionClient.sendWheelScroll(
                horizontal = effect.horizontal,
                deltaUnits = effect.deltaUnits,
                x = effect.x,
                y = effect.y,
            )
            is GestureEffect.ViewportChanged,
            is GestureEffect.ToggleSoftKeyboard,
            is GestureEffect.MagnifierLoupe -> Unit
        }
    }

    fun onScancodeKey(code: Int, extended: Boolean, down: Boolean) {
        sessionClient.sendScancodeKey(code, extended, down)
        if (!down) {
            // Auto-release any ARMED sticky modifier after physical/IME key release
            val isModCode = (code == 0x1D || code == 0x38 || code == 0x5B || code == 0x2A || code == 0x36)
            if (!isModCode && _modifierStates.value.values.any { it == StickyModifierState.ARMED }) {
                _modifierStates.value = stickyModifierController.releaseAllActiveModifiers()
            }
        }
    }

    fun onCommitUnicodeText(text: CharSequence) {
        _modifierStates.value = stickyModifierController.dispatchCommittedText(text)
    }

    override fun onCleared() {
        stickyModifierController.releaseAllActiveModifiers()
        sessionClient.close()
        super.onCleared()
    }
}
