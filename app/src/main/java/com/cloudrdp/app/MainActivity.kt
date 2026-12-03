package com.cloudrdp.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cloudrdp.app.ui.ActiveSessionScreen
import com.cloudrdp.app.ui.ConnectionScreen
import com.cloudrdp.app.ui.theme.CloudRdpTheme
import com.cloudrdp.nativeengine.RdpSessionState

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CloudRdpTheme {
                CloudRdpAppRoot()
            }
        }
    }
}

@Composable
fun CloudRdpAppRoot(vm: SessionViewModel = viewModel()) {
    val sessionState by vm.sessionState.collectAsStateWithLifecycle()
    val videoPipelineMode by vm.videoPipelineMode.collectAsStateWithLifecycle()
    val clipboardSyncEnabled by vm.clipboardSyncEnabled.collectAsStateWithLifecycle()
    val pendingCertificate by vm.pendingCertificate.collectAsStateWithLifecycle()
    val engineInfo by vm.engineInfo.collectAsStateWithLifecycle()

    val isSessionActive =
        sessionState is RdpSessionState.Connecting || sessionState is RdpSessionState.Connected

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
            clipboardSyncEnabled = clipboardSyncEnabled,
            remoteClipboardText = vm.remoteClipboardText,
            softwareFrameSignal = vm.softwareFrameSignal,
            pendingCertificate = pendingCertificate,
            onCodecSurfaceReady = vm::onCodecSurfaceReady,
            onCodecSurfaceReleased = vm::onCodecSurfaceReleased,
            uploadSoftwareTextureOnGlThread = vm::uploadSoftwareFrameOnGlThread,
            onViewportSizeChanged = vm::onViewportSizeChanged,
            onToggleClipboardSync = vm::toggleClipboardSync,
            onLocalClipboardChanged = vm::onLocalClipboardChanged,
            onSingleTapClick = vm::onSingleTapClick,
            onPointerMove = vm::onPointerMove,
            onScancodeKey = vm::onScancodeKey,
            onTapScancode = vm::onTapScancode,
            onCommitUnicodeText = vm::onCommitUnicodeText,
            onDisconnect = vm::disconnectSession,
        )
    } else {
        ConnectionScreen(
            sessionState = sessionState,
            engineInfo = engineInfo,
            onConnect = vm::startConnection,
        )
    }
}
