package com.cloudrdp.app

import android.app.Application
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.cloudrdp.input.ViewportCoordinateMapper
import com.cloudrdp.nativeengine.FreeRdpBridge
import com.cloudrdp.nativeengine.NativeEngineInfo
import com.cloudrdp.nativeengine.PendingCertificatePrompt
import com.cloudrdp.nativeengine.RdpConnectionConfig
import com.cloudrdp.nativeengine.RdpSessionClient
import com.cloudrdp.nativeengine.RdpSessionState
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

    val sessionState: StateFlow<RdpSessionState> = sessionClient.state
    val videoPipelineMode: StateFlow<VideoPipelineMode> = sessionClient.videoPipelineMode
    val clipboardSyncEnabled: StateFlow<Boolean> = sessionClient.clipboardSyncEnabled
    val remoteClipboardText: SharedFlow<String> = sessionClient.remoteClipboardText
    val softwareFrameSignal: SharedFlow<Unit> = sessionClient.softwareFrameSignal
    val pendingCertificate: StateFlow<PendingCertificatePrompt?> = sessionClient.pendingCertificate

    private val _engineInfo = MutableStateFlow<NativeEngineInfo?>(null)
    val engineInfo: StateFlow<NativeEngineInfo?> = _engineInfo.asStateFlow()

    private val _autoResizeDisp = MutableStateFlow(true)
    val autoResizeDisp: StateFlow<Boolean> = _autoResizeDisp.asStateFlow()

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
        sessionClient.connect(config)
        return null
    }

    fun disconnectSession() {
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
        if (_autoResizeDisp.value) {
            sessionClient.onViewportResized(widthPx, heightPx)
        }
    }

    fun toggleClipboardSync() {
        sessionClient.setClipboardSyncEnabled(!clipboardSyncEnabled.value)
    }

    fun onLocalClipboardChanged(utf8Text: String) {
        sessionClient.pushLocalClipboardText(utf8Text)
    }

    fun onSingleTapClick(x: Int, y: Int) {
        sessionClient.sendLeftClickTap(x, y)
    }

    fun onPointerMove(x: Int, y: Int) {
        sessionClient.sendPointerMove(x, y)
    }

    fun onScancodeKey(code: Int, extended: Boolean, down: Boolean) {
        sessionClient.sendScancodeKey(code, extended, down)
    }

    fun onTapScancode(code: Int, extended: Boolean = false) {
        sessionClient.sendScancodePressAndRelease(code, extended)
    }

    fun onCommitUnicodeText(text: CharSequence) {
        sessionClient.sendUnicodeText(text)
    }

    override fun onCleared() {
        sessionClient.close()
        super.onCleared()
    }
}
