package com.cloudrdp.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.Surface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface as ComposeSurface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.cloudrdp.app.session.RdpGlSurfaceView
import com.cloudrdp.input.RdpScancodes
import com.cloudrdp.nativeengine.PendingCertificatePrompt
import com.cloudrdp.nativeengine.RdpSessionState
import com.cloudrdp.nativeengine.VideoPipelineMode
import kotlinx.coroutines.flow.SharedFlow

@Composable
fun ActiveSessionScreen(
    sessionState: RdpSessionState,
    videoPipelineMode: VideoPipelineMode,
    clipboardSyncEnabled: Boolean,
    remoteClipboardText: SharedFlow<String>,
    softwareFrameSignal: SharedFlow<Unit>,
    pendingCertificate: PendingCertificatePrompt?,
    onCodecSurfaceReady: (Surface) -> Unit,
    onCodecSurfaceReleased: () -> Unit,
    uploadSoftwareTextureOnGlThread: (Int) -> Boolean,
    onViewportSizeChanged: (Int, Int) -> Unit,
    onToggleClipboardSync: () -> Unit,
    onLocalClipboardChanged: (String) -> Unit,
    onSingleTapClick: (Int, Int) -> Unit,
    onPointerMove: (Int, Int) -> Unit,
    onScancodeKey: (code: Int, extended: Boolean, down: Boolean) -> Unit,
    onTapScancode: (code: Int, extended: Boolean) -> Unit,
    onCommitUnicodeText: (CharSequence) -> Unit,
    onDisconnect: () -> Unit,
) {
    val context = LocalContext.current
    var glViewRef by remember { mutableStateOf<RdpGlSurfaceView?>(null) }
    val latestVideoMode by rememberUpdatedState(videoPipelineMode)
    val latestClipEnabled by rememberUpdatedState(clipboardSyncEnabled)

    BackHandler {
        glViewRef?.hideSoftKeyboard()
        onDisconnect()
    }

    // Request GL render whenever software fallback staging buffer receives dirty scanlines
    LaunchedEffect(softwareFrameSignal) {
        softwareFrameSignal.collect {
            glViewRef?.requestRender()
        }
    }

    // Re-render when switching between software fallback and zero-copy H.264 OES
    LaunchedEffect(videoPipelineMode) {
        glViewRef?.requestRender()
    }

    // Server -> Android UTF-8 clipboard sync
    LaunchedEffect(remoteClipboardText) {
        val clipboardManager =
            context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        remoteClipboardText.collect { text ->
            if (latestClipEnabled && text.isNotEmpty()) {
                clipboardManager?.setPrimaryClip(ClipData.newPlainText("CloudRDP", text))
            }
        }
    }

    // Android -> Server UTF-8 clipboard sync
    DisposableEffect(context, clipboardSyncEnabled) {
        val clipboardManager =
            context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            if (!latestClipEnabled) return@OnPrimaryClipChangedListener
            val text = clipboardManager
                ?.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(context)
                ?.toString()
            if (!text.isNullOrEmpty()) {
                onLocalClipboardChanged(text)
            }
        }
        clipboardManager?.addPrimaryClipChangedListener(listener)
        onDispose {
            clipboardManager?.removePrimaryClipChangedListener(listener)
        }
    }

    val desktopW = (sessionState as? RdpSessionState.Connected)?.desktopWidth ?: 1280
    val desktopH = (sessionState as? RdpSessionState.Connected)?.desktopHeight ?: 720

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .imePadding(),
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                RdpGlSurfaceView(
                    context = ctx,
                    onCodecSurfaceReady = onCodecSurfaceReady,
                    onCodecSurfaceReleased = onCodecSurfaceReleased,
                    videoModeProvider = { latestVideoMode },
                    uploadSoftwareTexture = uploadSoftwareTextureOnGlThread,
                    onViewportSizeChanged = onViewportSizeChanged,
                    onSingleTapClick = onSingleTapClick,
                    onPointerMove = onPointerMove,
                    onScancodeKey = onScancodeKey,
                    onCommitUnicodeText = onCommitUnicodeText,
                ).also { view ->
                    view.desktopWidth = desktopW
                    view.desktopHeight = desktopH
                    glViewRef = view
                }
            },
            update = { view ->
                if (view.desktopWidth != desktopW || view.desktopHeight != desktopH) {
                    view.desktopWidth = desktopW
                    view.desktopHeight = desktopH
                    view.requestRender()
                }
                glViewRef = view
            },
        )

        // Compact codec HUD pill (top-left)
        ComposeSurface(
            modifier = Modifier
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(10.dp),
            shape = RoundedCornerShape(16.dp),
            color = Color(0xB30F172A),
        ) {
            val modeText = if (videoPipelineMode == VideoPipelineMode.HARDWARE_H264_OES) {
                "H.264 OES • ${desktopW}×${desktopH}"
            } else {
                "RFX/SW • ${desktopW}×${desktopH}"
            }
            Text(
                text = modeText,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = if (videoPipelineMode == VideoPipelineMode.HARDWARE_H264_OES) {
                    Color(0xFF4ADE80)
                } else {
                    Color(0xFF94A3B8)
                },
            )
        }

        // Minimalist floating session bar (top-right)
        ComposeSurface(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(10.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xCC0F172A),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { glViewRef?.showSoftKeyboard() }) {
                    Text("Kbd", color = MaterialTheme.colorScheme.primary)
                }
                TextButton(onClick = onToggleClipboardSync) {
                    Text(
                        text = if (clipboardSyncEnabled) "Clip:ON" else "Clip:OFF",
                        color = if (clipboardSyncEnabled) Color(0xFF22D3EE) else Color(0xFF94A3B8),
                    )
                }
                TextButton(onClick = {
                    onTapScancode(RdpScancodes.ESC.code, RdpScancodes.ESC.extended)
                }) {
                    Text("Esc", color = Color.White)
                }
                TextButton(onClick = {
                    onTapScancode(RdpScancodes.TAB.code, RdpScancodes.TAB.extended)
                }) {
                    Text("Tab", color = Color.White)
                }
                TextButton(onClick = {
                    glViewRef?.hideSoftKeyboard()
                    onDisconnect()
                }) {
                    Text("Exit", color = Color(0xFFF87171), fontWeight = FontWeight.SemiBold)
                }
            }
        }

        if (sessionState is RdpSessionState.Connecting) {
            ComposeSurface(
                shape = RoundedCornerShape(16.dp),
                color = Color(0xE6111C30),
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator()
                    Text(
                        text = "Negotiating NLA/TLS + RDPEGFX with ${sessionState.host}:${sessionState.port}...",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }

    if (pendingCertificate != null) {
        val cert = pendingCertificate.certificate
        AlertDialog(
            onDismissRequest = { pendingCertificate.reject() },
            title = {
                Text(
                    text = if (cert.isChanged) {
                        "SECURITY WARNING: Certificate Changed!"
                    } else {
                        "Verify Server TLS Certificate"
                    },
                    color = if (cert.isChanged) Color(0xFFF87171) else MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (cert.isChanged) {
                        Text(
                            text = "The remote server's TLS certificate differs from the previously seen fingerprint. Possible MITM interception!",
                            color = Color(0xFFFCA5A5),
                        )
                    }
                    Text("Host: ${cert.host}:${cert.port}", fontFamily = FontFamily.Monospace)
                    Text("CN: ${cert.commonName}", fontFamily = FontFamily.Monospace)
                    Text("Issuer: ${cert.issuer}", fontFamily = FontFamily.Monospace)
                    Text(
                        text = "SHA-256:\n${cert.sha256Fingerprint}",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { pendingCertificate.accept() },
                    colors = if (cert.isChanged) {
                        ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                ) {
                    Text(if (cert.isChanged) "Trust Anyway" else "Trust & Connect")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingCertificate.reject() }) {
                    Text("Abort Connection")
                }
            },
        )
    }
}
