package com.cloudrdp.app

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cloudrdp.app.ui.ActiveSessionScreen
import com.cloudrdp.app.ui.ConnectionScreen
import com.cloudrdp.app.ui.theme.CloudRdpTheme
import com.cloudrdp.nativeengine.RdpSessionState

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        CrashDiagnostics.ensureInstalled(applicationContext)
        super.onCreate(savedInstanceState)
        // Re-assert our wrapper in case framework/OEM init replaced the default handler.
        CrashDiagnostics.ensureInstalled(applicationContext)
        enableEdgeToEdge()
        setContent {
            CloudRdpTheme {
                CloudRdpAppRoot(activity = this)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        CrashDiagnostics.ensureInstalled(applicationContext)
    }
}

@Composable
fun CloudRdpAppRoot(
    activity: FragmentActivity,
    vm: SessionViewModel = viewModel(),
) {
    val sessionState by vm.sessionState.collectAsStateWithLifecycle()
    val savedProfiles by vm.savedProfiles.collectAsStateWithLifecycle()
    val uiNotice by vm.uiNotice.collectAsStateWithLifecycle()
    val formDraft by vm.formDraft.collectAsStateWithLifecycle()
    val mitmWarning by vm.mitmWarning.collectAsStateWithLifecycle()
    val videoPipelineMode by vm.videoPipelineMode.collectAsStateWithLifecycle()
    val hudStats by vm.hudStats.collectAsStateWithLifecycle()
    val interactionMode by vm.interactionMode.collectAsStateWithLifecycle()
    val modifierStates by vm.modifierStates.collectAsStateWithLifecycle()
    val clipboardSyncEnabled by vm.clipboardSyncEnabled.collectAsStateWithLifecycle()
    val magnifierEnabled by vm.magnifierEnabled.collectAsStateWithLifecycle()
    val showLatencyHud by vm.showLatencyHud.collectAsStateWithLifecycle()
    val pendingCertificate by vm.pendingCertificate.collectAsStateWithLifecycle()
    val engineInfo by vm.engineInfo.collectAsStateWithLifecycle()

    // Keep session UI & overlays mounted during Connecting, Connected, AND silent Reconnecting!
    val isSessionActive = sessionState is RdpSessionState.Connecting ||
        sessionState is RdpSessionState.Connected ||
        sessionState is RdpSessionState.Reconnecting

    // Surface the previous crash (JVM or native) whenever the connection screen is shown.
    val appContext = activity.applicationContext
    val scope = rememberCoroutineScope()
    var crashReport by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(isSessionActive) {
        if (!isSessionActive) {
            crashReport = withContext(Dispatchers.IO) {
                runCatching { CrashDiagnostics.loadPendingReport(appContext) }.getOrNull()
            }
        }
    }

    val view = LocalView.current
    DisposableEffect(isSessionActive) {
        view.keepScreenOn = isSessionActive
        onDispose {
            view.keepScreenOn = false
        }
    }

    if (isSessionActive) {
        ActiveSessionScreen(
            sessionState = sessionState,
            videoPipelineMode = videoPipelineMode,
            hudStats = hudStats,
            interactionMode = interactionMode,
            modifierStates = modifierStates,
            clipboardSyncEnabled = clipboardSyncEnabled,
            magnifierEnabled = magnifierEnabled,
            showLatencyHud = showLatencyHud,
            remoteClipboardText = vm.remoteClipboardText,
            softwareFrameSignal = vm.softwareFrameSignal,
            pendingCertificate = pendingCertificate,
            onCodecSurfaceReady = vm::onCodecSurfaceReady,
            onCodecSurfaceReleased = vm::onCodecSurfaceReleased,
            uploadSoftwareTextureOnGlThread = vm::uploadSoftwareFrameOnGlThread,
            onViewportSizeChanged = vm::onViewportSizeChanged,
            onGestureEffect = vm::onGestureEffect,
            onModifierTap = vm::onModifierTapped,
            onEssentialKeyTap = vm::onEssentialKeyTapped,
            onToggleInteractionMode = vm::toggleInteractionMode,
            onToggleClipboardSync = vm::toggleClipboardSync,
            onToggleMagnifier = vm::toggleMagnifier,
            onToggleLatencyHud = vm::toggleLatencyHud,
            onTriggerMacro = vm::onTriggerMacro,
            onLocalClipboardChanged = vm::onLocalClipboardChanged,
            onScancodeKey = vm::onScancodeKey,
            onCommitUnicodeText = vm::onCommitUnicodeText,
            onFatalGlError = vm::onFatalRenderError,
            onDisconnect = vm::disconnectSession,
        )
    } else {
        ConnectionScreen(
            sessionState = sessionState,
            savedProfiles = savedProfiles,
            uiNotice = uiNotice,
            engineInfo = engineInfo,
            formDraft = formDraft,
            onFormDraftChange = vm::updateFormDraft,
            onClearNotice = vm::clearNotice,
            onConnectSaved = { summary -> vm.unlockAndConnectProfile(activity, summary) },
            onEditSaved = { summary, onUnlocked ->
                vm.unlockProfileForEditing(activity, summary, onUnlocked)
            },
            onDeleteSaved = vm::deleteSavedProfile,
            onSaveProfile = vm::saveProfileToVault,
            onQuickConnectEphemeral = vm::startEphemeralSession,
            crashReport = crashReport,
            onDismissCrashReport = {
                crashReport = null
                scope.launch(Dispatchers.IO) {
                    runCatching { CrashDiagnostics.markReportSeen(appContext) }
                }
            },
        )
    }

    // Explicit MITM Security Warning Dialog when a pinned server's certificate changes unexpectedly
    val activeMitm = mitmWarning
    if (activeMitm != null) {
        AlertDialog(
            onDismissRequest = vm::dismissMitmWarning,
            title = {
                Text(
                    text = "CRITICAL MITM WARNING: Certificate Changed!",
                    color = Color(0xFFF87171),
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Connection to ${activeMitm.host}:${activeMitm.port} (${activeMitm.commonName}) was IMMEDIATELY ABORTED before sending credentials because the server presented an unexpected TLS certificate!",
                        color = Color(0xFFFCA5A5),
                    )
                    Text(
                        text = "Pinned SHA-256:\n${activeMitm.pinnedFingerprint}",
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF4ADE80),
                    )
                    Text(
                        text = "Presented SHA-256:\n${activeMitm.presentedFingerprint}",
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFFF87171),
                    )
                }
            },
            confirmButton = {
                Button(onClick = vm::dismissMitmWarning) {
                    Text("Keep Blocked (Safe)")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        vm.clearPinnedCertificateAndDismiss(activeMitm.host, activeMitm.port)
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFBBF24)),
                ) {
                    Text("Clear Old Pin (I Rotated Cert)")
                }
            },
        )
    }
}
