package com.cloudrdp.app

import android.app.Application
import android.util.Log
import android.view.Surface
import androidx.fragment.app.FragmentActivity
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
import com.cloudrdp.nativeengine.CertificateGateDecision
import com.cloudrdp.nativeengine.FreeRdpBridge
import com.cloudrdp.nativeengine.NativeEngineInfo
import com.cloudrdp.nativeengine.PendingCertificatePrompt
import com.cloudrdp.nativeengine.RdpConnectionConfig
import com.cloudrdp.nativeengine.RdpSessionClient
import com.cloudrdp.nativeengine.RdpSessionState
import com.cloudrdp.nativeengine.SessionHudStats
import com.cloudrdp.nativeengine.VideoPipelineMode
import com.cloudrdp.security.AesGcmCryptoEngine
import com.cloudrdp.security.AndroidKeystoreVaultKeyProvider
import com.cloudrdp.security.AutoReconnectTracker
import com.cloudrdp.security.BiometricGate
import com.cloudrdp.security.BiometricOutcome
import com.cloudrdp.security.EncryptedProfileVault
import com.cloudrdp.security.InMemoryVaultKeyProvider
import com.cloudrdp.security.NetworkEvent
import com.cloudrdp.security.NetworkSwitchMonitor
import com.cloudrdp.security.ServerProfile
import com.cloudrdp.security.ServerProfileSummary
import com.cloudrdp.security.SshPortForwardTunnel
import com.cloudrdp.security.TofuCertificateStore
import com.cloudrdp.security.TofuEvaluation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

enum class ResolutionPreset(val label: String, val width: Int, val height: Int) {
    HD_720P("1280 × 720 (HD • Low Bandwidth)", 1280, 720),
    HD_PLUS_900P("1600 × 900 (HD+)", 1600, 900),
    FHD_1080P("1920 × 1080 (Full HD)", 1920, 1080);

    companion object {
        fun fromDimensions(width: Int, height: Int): ResolutionPreset =
            entries.firstOrNull { it.width == width && it.height == height } ?: HD_720P
    }
}

private const val TAG = "SessionViewModel"

data class ConnectionFormDraft(
    val host: String = "",
    val port: String = "3389",
    val username: String = "Administrator",
    val domain: String = "",
    val presetName: String = ResolutionPreset.HD_720P.name,
    val requireNla: Boolean = true,
    val allowLegacyTls: Boolean = false,
)

data class MitmWarningDialogState(
    val host: String,
    val port: Int,
    val commonName: String,
    val pinnedFingerprint: String,
    val presentedFingerprint: String,
)

class SessionViewModel(application: Application) : AndroidViewModel(application) {

    private val sessionClient = RdpSessionClient()

    private val keystoreCrypto = AesGcmCryptoEngine(AndroidKeystoreVaultKeyProvider())
    private val vaultDir = File(application.filesDir, "vault")
    private val profileVault = EncryptedProfileVault(
        vaultFile = File(vaultDir, "profiles.aesgcm"),
        crypto = keystoreCrypto,
    )
    private val tofuStore = TofuCertificateStore(
        storeFile = File(vaultDir, "tofu_pins.aesgcm"),
        crypto = keystoreCrypto,
    )

    // Ephemeral session box encrypted with a per-process random in-memory AES-256-GCM key
    // so silent reconnects across Wi-Fi <-> 5G never hold plaintext passwords in heap Strings.
    private val activeSessionFile = File(application.cacheDir, "active_session.aesgcm")
    private val activeSessionBox = EncryptedProfileVault(
        vaultFile = activeSessionFile,
        crypto = AesGcmCryptoEngine(InMemoryVaultKeyProvider()),
    )

    private val networkMonitor = NetworkSwitchMonitor(application)
    private val reconnectTracker = AutoReconnectTracker()

    @Volatile
    private var activeSshTunnel: SshPortForwardTunnel? = null

    @Volatile
    private var activeEphemeralId: String? = null

    @Volatile
    private var wasConnectedOnce: Boolean = false

    @Volatile
    private var userRequestedDisconnect: Boolean = false

    private var reconnectJob: Job? = null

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

    private val _savedProfiles = MutableStateFlow<List<ServerProfileSummary>>(emptyList())
    val savedProfiles: StateFlow<List<ServerProfileSummary>> = _savedProfiles.asStateFlow()

    private val _mitmWarning = MutableStateFlow<MitmWarningDialogState?>(null)
    val mitmWarning: StateFlow<MitmWarningDialogState?> = _mitmWarning.asStateFlow()

    private val _uiNotice = MutableStateFlow<String?>(null)
    val uiNotice: StateFlow<String?> = _uiNotice.asStateFlow()

    private val _formDraft = MutableStateFlow(ConnectionFormDraft())
    val formDraft: StateFlow<ConnectionFormDraft> = _formDraft.asStateFlow()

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

    /**
     * Process-wide native environment init (HOME + FreeRDP config dirs). Runs once at startup,
     * before any GLSurfaceView exists, so `setenv()` can never race EGL driver `getenv()` calls.
     */
    private val nativeEnvInitJob = viewModelScope.launch {
        runCatching { FreeRdpBridge.initEnvironment(filesDirPath) }
            .onFailure { err ->
                Log.e(TAG, "Native environment init failed", err)
                _uiNotice.value = "Native engine init failed: ${err.message ?: err::class.java.simpleName}"
            }
    }

    init {
        runCatching { networkMonitor.start() }
            .onFailure { Log.e(TAG, "NetworkMonitor start failed", it) }

        viewModelScope.launch {
            nativeEnvInitJob.join()
            runCatching { FreeRdpBridge.queryNativeEngineInfo() }
                .onSuccess { _engineInfo.value = it }
                .onFailure { Log.e(TAG, "queryNativeEngineInfo failed", it) }
        }

        viewModelScope.launch {
            runCatching { profileVault.listSummaries() }
                .onSuccess { _savedProfiles.value = it }
        }

        // Reset backoff tracker as soon as a live session reaches Connected
        viewModelScope.launch {
            sessionClient.state.collect { state ->
                if (state is RdpSessionState.Connected) {
                    wasConnectedOnce = true
                    reconnectTracker.reset()
                    reconnectJob?.cancel()
                    reconnectJob = null
                }
            }
        }

        // Silent exponential-backoff reconnect on unexpected transport drops
        viewModelScope.launch {
            sessionClient.transportDropSignal.collect { (msg, code) ->
                if (wasConnectedOnce && !userRequestedDisconnect && _mitmWarning.value == null) {
                    scheduleNextSilentReconnect(fallbackMessage = msg, fallbackCode = code)
                } else if (!userRequestedDisconnect) {
                    closeSshTunnelAsync()
                    sessionClient.failTerminal(msg, code)
                }
            }
        }

        // Proactive silent reconnect on Wi-Fi <-> 5G network handoff
        viewModelScope.launch {
            networkMonitor.events.collect { event ->
                if (event == NetworkEvent.NETWORK_SWITCHED &&
                    wasConnectedOnce &&
                    !userRequestedDisconnect &&
                    _mitmWarning.value == null &&
                    reconnectJob?.isActive != true
                ) {
                    reconnectTracker.reset()
                    scheduleNextSilentReconnect(
                        fallbackMessage = "Network switched; reconnect failed",
                        fallbackCode = -100,
                    )
                }
            }
        }
    }

    fun clearNotice() {
        _uiNotice.value = null
    }

    fun dismissMitmWarning() {
        _mitmWarning.value = null
    }

    fun clearPinnedCertificateAndDismiss(host: String, port: Int) {
        viewModelScope.launch {
            runCatching { tofuStore.clearPin(host, port) }
            _mitmWarning.value = null
            _uiNotice.value = "Cleared old pin for $host:$port. Reconnect to verify and pin the rotated certificate."
        }
    }

    fun saveProfileToVault(profile: ServerProfile, connectAfterSave: Boolean) {
        viewModelScope.launch {
            runCatching {
                profileVault.upsertProfile(profile)
            }.onSuccess { updated ->
                _savedProfiles.value = updated
                if (connectAfterSave) {
                    beginNewSession(profile)
                } else {
                    _uiNotice.value = "Saved '${profile.toSummary().displayName}' to Android Keystore vault."
                }
            }.onFailure { err ->
                _uiNotice.value = "Vault save failed: ${err.message}"
            }
        }
    }

    fun startEphemeralSession(profile: ServerProfile) {
        viewModelScope.launch {
            beginNewSession(profile)
        }
    }

    fun deleteSavedProfile(profileId: String) {
        viewModelScope.launch {
            runCatching { profileVault.deleteProfile(profileId) }
                .onSuccess { _savedProfiles.value = it }
        }
    }

    fun unlockAndConnectProfile(activity: FragmentActivity, summary: ServerProfileSummary) {
        viewModelScope.launch {
            if (!verifyBiometricIfRequired(activity, summary)) return@launch
            val decrypted = runCatching { profileVault.getDecryptedProfile(summary.id) }.getOrNull()
            if (decrypted == null) {
                _uiNotice.value = "Could not decrypt profile '${summary.displayName}'."
                return@launch
            }
            beginNewSession(decrypted)
        }
    }

    fun unlockProfileForEditing(
        activity: FragmentActivity,
        summary: ServerProfileSummary,
        onUnlocked: (ServerProfile) -> Unit,
    ) {
        viewModelScope.launch {
            if (!verifyBiometricIfRequired(activity, summary)) return@launch
            val decrypted = runCatching { profileVault.getDecryptedProfile(summary.id) }.getOrNull()
            if (decrypted != null) {
                onUnlocked(decrypted)
            } else {
                _uiNotice.value = "Failed to unlock profile '${summary.displayName}'."
            }
        }
    }

    private suspend fun verifyBiometricIfRequired(
        activity: FragmentActivity,
        summary: ServerProfileSummary,
    ): Boolean {
        if (!summary.requireBiometricUnlock) return true
        if (!BiometricGate.isAvailable(activity)) {
            _uiNotice.value = "Biometric / device lock is not configured on this device."
            return false
        }
        return when (val res = BiometricGate.authenticate(activity, summary.displayName)) {
            is BiometricOutcome.Authenticated -> true
            is BiometricOutcome.Cancelled -> false
            is BiometricOutcome.Failed -> {
                _uiNotice.value = "Biometric authentication failed: ${res.reason}"
                false
            }
        }
    }

    fun updateFormDraft(draft: ConnectionFormDraft) {
        _formDraft.value = draft
    }

    fun onFatalRenderError(details: String) {
        Log.e(TAG, "Fatal OpenGL renderer error: $details")
        CrashDiagnostics.breadcrumb(getApplication(), "vm:onFatalRenderError:$details")
        userRequestedDisconnect = true
        wasConnectedOnce = false
        reconnectJob?.cancel()
        reconnectJob = null
        closeSshTunnelAsync()
        sessionClient.failTerminal("Display renderer error: $details", -502)
    }

    private suspend fun beginNewSession(profile: ServerProfile) {
        runCatching { beginNewSessionUnsafe(profile) }
            .onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                Log.e(TAG, "beginNewSession failed", err)
                CrashDiagnostics.breadcrumb(
                    getApplication(),
                    "vm:beginNewSession:FAILED:${err::class.java.simpleName}:${err.message}",
                )
                closeSshTunnelAsync()
                val msg = "Connect failed: ${err.message ?: err::class.java.simpleName}"
                _uiNotice.value = msg
                runCatching { sessionClient.failTerminal(msg, -500) }
            }
    }

    private suspend fun beginNewSessionUnsafe(profile: ServerProfile) {
        val appCtx = getApplication<Application>()
        CrashDiagnostics.ensureInstalled(appCtx)
        CrashDiagnostics.resetBreadcrumbsForNewAttempt(appCtx)
        CrashDiagnostics.breadcrumb(
            appCtx,
            "vm:beginNewSession host=${profile.host}:${profile.port} nla=${profile.policy.requireNla} ssh=${profile.sshTunnel.enabled}",
        )

        nativeEnvInitJob.join()
        CrashDiagnostics.breadcrumb(appCtx, "vm:nativeEnvInitJob:joined")

        reconnectJob?.cancel()
        reconnectJob = null
        reconnectTracker.reset()
        wasConnectedOnce = false
        userRequestedDisconnect = false
        _mitmWarning.value = null
        _uiNotice.value = null

        activeSessionFile.delete()
        CrashDiagnostics.breadcrumb(appCtx, "vm:activeSessionBox:upsert:start")
        activeSessionBox.upsertProfile(profile)
        CrashDiagnostics.breadcrumb(appCtx, "vm:activeSessionBox:upsert:ok")
        activeEphemeralId = profile.id

        _modifierStates.value = stickyModifierController.releaseAllActiveModifiers()
        connectInternal(profile, preserveReconnectingUi = false)
    }

    private fun scheduleNextSilentReconnect(fallbackMessage: String, fallbackCode: Int) {
        reconnectJob?.cancel()
        val delayMs = reconnectTracker.nextBackoffDelayOrNull()
        if (delayMs == null) {
            wasConnectedOnce = false
            closeSshTunnelAsync()
            sessionClient.failTerminal(
                "Auto-reconnect exhausted after ${reconnectTracker.maxAttempts} attempts: $fallbackMessage",
                fallbackCode,
            )
            return
        }

        val attempt = reconnectTracker.currentAttempt
        val maxAttempts = reconnectTracker.maxAttempts
        sessionClient.markReconnecting(attempt, maxAttempts, delayMs)

        reconnectJob = viewModelScope.launch {
            closeSshTunnelInternal()
            delay(delayMs)
            if (userRequestedDisconnect) return@launch
            val id = activeEphemeralId ?: return@launch
            val profile = runCatching { activeSessionBox.getDecryptedProfile(id) }.getOrNull()
            if (profile == null) {
                sessionClient.failTerminal(fallbackMessage, fallbackCode)
                return@launch
            }
            runCatching { connectInternal(profile, preserveReconnectingUi = true) }
                .onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    Log.e(TAG, "Silent reconnect failed", err)
                    sessionClient.failTerminal(
                        "Reconnect failed: ${err.message ?: err::class.java.simpleName}",
                        -500,
                    )
                }
        }
    }

    private suspend fun connectInternal(profile: ServerProfile, preserveReconnectingUi: Boolean) {
        val appCtx = getApplication<Application>()
        closeSshTunnelInternal()

        var targetHost = profile.host.trim()
        var targetPort = profile.port
        val viaSsh = profile.sshTunnel.enabled

        if (viaSsh) {
            if (!preserveReconnectingUi) {
                // Show connecting state immediately while SSH port-forwarding initializes
                _uiNotice.value = null
            }
            CrashDiagnostics.breadcrumb(appCtx, "vm:sshTunnel:open:start")
            val tunnelResult = runCatching {
                SshPortForwardTunnel.open(
                    tunnelConfig = profile.sshTunnel,
                    remoteTargetHost = profile.host,
                    remoteTargetPort = profile.port,
                )
            }
            val tunnel = tunnelResult.getOrElse { err ->
                val msg = "SSH tunnel failed: ${err.message ?: err::class.java.simpleName}"
                CrashDiagnostics.breadcrumb(appCtx, "vm:sshTunnel:open:failed:$msg")
                if (preserveReconnectingUi && wasConnectedOnce && !userRequestedDisconnect) {
                    scheduleNextSilentReconnect(msg, -200)
                } else {
                    sessionClient.failTerminal(msg, -200)
                }
                return
            }
            CrashDiagnostics.breadcrumb(appCtx, "vm:sshTunnel:open:ok")
            activeSshTunnel = tunnel
            targetHost = tunnel.localHost
            targetPort = tunnel.localPort
        }

        val config = RdpConnectionConfig(
            host = targetHost,
            port = targetPort,
            logicalTargetHost = profile.host.trim(),
            logicalTargetPort = profile.port,
            username = profile.username.trim(),
            password = profile.password.toCharArray(),
            domain = profile.domain.trim(),
            desktopWidth = ViewportCoordinateMapper.alignEvenDesktopSize(profile.desktopWidth),
            desktopHeight = ViewportCoordinateMapper.alignEvenDesktopSize(profile.desktopHeight),
            requireNla = profile.policy.requireNla,
            allowLegacyTls = profile.policy.allowLegacyTls,
            filesDirPath = filesDirPath,
        )

        CrashDiagnostics.breadcrumb(appCtx, "vm:sessionClient.connect:call")
        sessionClient.connect(
            config = config,
            viaSshTunnel = viaSsh,
            preserveReconnectingUi = preserveReconnectingUi,
            evaluateCertificate = { cert ->
                if (!profile.policy.enforceTofuPinning) {
                    CertificateGateDecision.PromptUserFirstUse
                } else {
                    when (val eval = tofuStore.evaluate(cert.host, cert.port, cert.sha256Fingerprint)) {
                        is TofuEvaluation.TrustedMatch -> CertificateGateDecision.TrustedSilently
                        is TofuEvaluation.FirstUseUnknown -> CertificateGateDecision.PromptUserFirstUse
                        is TofuEvaluation.MitmMismatch -> {
                            wasConnectedOnce = false
                            reconnectJob?.cancel()
                            _mitmWarning.value = MitmWarningDialogState(
                                host = cert.host,
                                port = cert.port,
                                commonName = cert.commonName,
                                pinnedFingerprint = eval.pinnedFingerprint,
                                presentedFingerprint = eval.presentedFingerprint,
                            )
                            closeSshTunnelAsync()
                            sessionClient.failTerminal(
                                "ABORTED: Server TLS certificate changed unexpectedly (MITM protection)!",
                                -403,
                            )
                            CertificateGateDecision.AbortMitmDetected(
                                pinnedFingerprint = eval.pinnedFingerprint,
                                presentedFingerprint = eval.presentedFingerprint,
                            )
                        }
                    }
                }
            },
            onFirstUseApproved = { cert ->
                if (profile.policy.enforceTofuPinning) {
                    tofuStore.pinCertificate(
                        logicalHost = cert.host,
                        logicalPort = cert.port,
                        commonName = cert.commonName,
                        fingerprint = cert.sha256Fingerprint,
                    )
                }
            },
        )
        CrashDiagnostics.breadcrumb(appCtx, "vm:sessionClient.connect:dispatched")
    }

    fun disconnectSession() {
        userRequestedDisconnect = true
        wasConnectedOnce = false
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectTracker.reset()
        activeEphemeralId = null
        activeSessionFile.delete()
        _modifierStates.value = stickyModifierController.releaseAllActiveModifiers()
        closeSshTunnelAsync()
        sessionClient.disconnect()
    }

    private fun closeSshTunnelAsync() {
        viewModelScope.launch(Dispatchers.IO) {
            closeSshTunnelInternal()
        }
    }

    private fun closeSshTunnelInternal() {
        val old = activeSshTunnel
        activeSshTunnel = null
        old?.close()
    }

    fun onCodecSurfaceReady(surface: Surface) {
        sessionClient.attachCodecSurface(surface)
    }

    fun onCodecSurfaceReleased(surface: Surface, releaseConsumer: () -> Unit) {
        sessionClient.detachCodecSurface(surface, releaseConsumer)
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
        reconnectJob?.cancel()
        networkMonitor.close()
        activeSessionFile.delete()
        closeSshTunnelInternal()
        stickyModifierController.releaseAllActiveModifiers()
        sessionClient.close()
        super.onCleared()
    }
}
