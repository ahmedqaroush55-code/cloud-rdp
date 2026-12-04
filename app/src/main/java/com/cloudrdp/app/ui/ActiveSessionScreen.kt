package com.cloudrdp.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.Surface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.cloudrdp.app.CrashDiagnostics
import com.cloudrdp.app.session.OverlayPointerUiState
import com.cloudrdp.app.session.RdpGlSurfaceView
import com.cloudrdp.input.GestureEffect
import com.cloudrdp.input.InteractionMode
import com.cloudrdp.input.RdpMacro
import com.cloudrdp.input.StickyModifierKey
import com.cloudrdp.input.StickyModifierState
import com.cloudrdp.input.XtScancode
import com.cloudrdp.nativeengine.PendingCertificatePrompt
import com.cloudrdp.nativeengine.RdpSessionState
import com.cloudrdp.nativeengine.SessionHudStats
import com.cloudrdp.nativeengine.VideoPipelineMode
import kotlinx.coroutines.flow.SharedFlow
import kotlin.math.roundToInt

@Composable
fun ActiveSessionScreen(
    sessionState: RdpSessionState,
    videoPipelineMode: VideoPipelineMode,
    hudStats: SessionHudStats,
    interactionMode: InteractionMode,
    modifierStates: Map<StickyModifierKey, StickyModifierState>,
    clipboardSyncEnabled: Boolean,
    magnifierEnabled: Boolean,
    showLatencyHud: Boolean,
    remoteClipboardText: SharedFlow<String>,
    softwareFrameSignal: SharedFlow<Unit>,
    pendingCertificate: PendingCertificatePrompt?,
    onCodecSurfaceReady: (Surface) -> Unit,
    onCodecSurfaceReleased: (Surface, () -> Unit) -> Unit,
    uploadSoftwareTextureOnGlThread: (Int) -> Boolean,
    onViewportSizeChanged: (Int, Int) -> Unit,
    onGestureEffect: (GestureEffect) -> Unit,
    onModifierTap: (StickyModifierKey) -> Unit,
    onEssentialKeyTap: (XtScancode) -> Unit,
    onToggleInteractionMode: () -> Unit,
    onToggleClipboardSync: () -> Unit,
    onToggleMagnifier: () -> Unit,
    onToggleLatencyHud: () -> Unit,
    onTriggerMacro: (RdpMacro) -> Unit,
    onLocalClipboardChanged: (String) -> Unit,
    onScancodeKey: (code: Int, extended: Boolean, down: Boolean) -> Unit,
    onCommitUnicodeText: (CharSequence) -> Unit,
    onFatalGlError: (String) -> Unit,
    onDisconnect: () -> Unit,
) {
    val context = LocalContext.current
    var glViewRef by remember { mutableStateOf<RdpGlSurfaceView?>(null) }
    var overlayPointer by remember { mutableStateOf(OverlayPointerUiState()) }

    val latestClipEnabled by rememberUpdatedState(clipboardSyncEnabled)

    LaunchedEffect(sessionState::class.java.simpleName) {
        CrashDiagnostics.breadcrumb(
            context,
            "ui:ActiveSessionScreen_mount state=${sessionState::class.java.simpleName}",
        )
    }

    BackHandler {
        glViewRef?.hideSoftKeyboard()
        onDisconnect()
    }

    LaunchedEffect(softwareFrameSignal) {
        softwareFrameSignal.collect {
            glViewRef?.requestRender()
        }
    }

    LaunchedEffect(videoPipelineMode) {
        glViewRef?.requestRender()
    }

    // Server -> Android UTF-8 clipboard sync
    LaunchedEffect(remoteClipboardText) {
        val clipboardManager = runCatching {
            context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        }.getOrNull()
        remoteClipboardText.collect { text ->
            if (latestClipEnabled && text.isNotEmpty()) {
                runCatching {
                    clipboardManager?.setPrimaryClip(ClipData.newPlainText("CloudRDP", text))
                }
            }
        }
    }

    // Android -> Server UTF-8 clipboard sync
    DisposableEffect(context, clipboardSyncEnabled) {
        val clipboardManager = runCatching {
            context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        }.getOrNull()
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            if (!latestClipEnabled) return@OnPrimaryClipChangedListener
            val text = runCatching {
                clipboardManager
                    ?.primaryClip
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)
                    ?.coerceToText(context)
                    ?.toString()
            }.getOrNull()
            if (!text.isNullOrEmpty()) {
                onLocalClipboardChanged(text)
            }
        }
        runCatching { clipboardManager?.addPrimaryClipChangedListener(listener) }
        onDispose {
            runCatching { clipboardManager?.removePrimaryClipChangedListener(listener) }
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
                    uploadSoftwareTexture = uploadSoftwareTextureOnGlThread,
                    onViewportSizeChanged = onViewportSizeChanged,
                    onGestureEffect = onGestureEffect,
                    onOverlayStateChanged = { overlayPointer = it },
                    onScancodeKey = onScancodeKey,
                    onCommitUnicodeText = onCommitUnicodeText,
                    onFatalGlError = onFatalGlError,
                ).also { view ->
                    view.syncGestureSettings(
                        interactionMode,
                        magnifierEnabled,
                        videoPipelineMode,
                        desktopW,
                        desktopH,
                    )
                    glViewRef = view
                }
            },
            update = { view ->
                view.syncGestureSettings(
                    interactionMode,
                    magnifierEnabled,
                    videoPipelineMode,
                    desktopW,
                    desktopH,
                )
                glViewRef = view
            },
        )

        // Local 60fps Trackpad Virtual Pointer Overlay (zero touch interception)
        if (sessionState is RdpSessionState.Connected &&
            interactionMode == InteractionMode.TRACKPAD
        ) {
            TrackpadCursorCanvas(
                cursorX = overlayPointer.screenX,
                cursorY = overlayPointer.screenY,
            )
        }

        // Optional Circular Magnifier Loupe offset above fingertip
        if (overlayPointer.loupeVisible) {
            MagnifierLoupeOverlay(state = overlayPointer)
        }

        // Optional Latency HUD Micro-Badge (RTT ms + FPS + Codec + Zoom)
        if (showLatencyHud) {
            LatencyHudBadge(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(10.dp),
                hudStats = hudStats,
                videoMode = videoPipelineMode,
                zoomScale = overlayPointer.zoomScale,
            )
        }

        // Collapsible Draggable Floating Scancode Toolbar
        FloatingRdpToolbar(
            modifierStates = modifierStates,
            interactionMode = interactionMode,
            clipboardSyncEnabled = clipboardSyncEnabled,
            magnifierEnabled = magnifierEnabled,
            showLatencyHud = showLatencyHud,
            isZoomed = overlayPointer.zoomScale > 1.01f,
            onModifierTap = onModifierTap,
            onEssentialKeyTap = onEssentialKeyTap,
            onToggleInteractionMode = onToggleInteractionMode,
            onToggleKeyboard = { glViewRef?.toggleSoftKeyboard() },
            onToggleClipboardSync = onToggleClipboardSync,
            onToggleMagnifier = onToggleMagnifier,
            onToggleLatencyHud = onToggleLatencyHud,
            onResetZoom = { glViewRef?.resetViewportZoom() },
            onTriggerMacro = onTriggerMacro,
            onDisconnect = {
                glViewRef?.hideSoftKeyboard()
                onDisconnect()
            },
        )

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
                    val routeTag = if (sessionState.viaSshTunnel) " via SSH Tunnel" else ""
                    Text(
                        text = "Negotiating NLA/TLS + RDPEGFX with ${sessionState.host}:${sessionState.port}$routeTag...",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }

        if (sessionState is RdpSessionState.Reconnecting) {
            ComposeSurface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 24.dp),
                shape = RoundedCornerShape(20.dp),
                color = Color(0xE61E293B),
                border = BorderStroke(1.dp, Color(0xFFFBBF24)),
            ) {
                Text(
                    text = "Network switched • Silent reconnect (${sessionState.attempt}/${sessionState.maxAttempts}) in ${sessionState.delayMs / 1000}s...",
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelMedium,
                    color = Color(0xFFFBBF24),
                )
            }
        }
    }

    if (pendingCertificate != null) {
        val cert = pendingCertificate.certificate
        AlertDialog(
            onDismissRequest = { pendingCertificate.reject() },
            title = {
                Text(
                    text = "Trust On First Use (TOFU)",
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "First connection to this host. Verify the SHA-256 fingerprint to pin it against future MITM attacks:",
                        style = MaterialTheme.typography.bodySmall,
                    )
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
                Button(onClick = { pendingCertificate.accept() }) {
                    Text("Pin & Connect")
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

@Composable
private fun TrackpadCursorCanvas(cursorX: Float, cursorY: Float) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val x = cursorX.coerceIn(0f, size.width)
        val y = cursorY.coerceIn(0f, size.height)
        val arrow = Path().apply {
            moveTo(x, y)
            lineTo(x, y + 26f)
            lineTo(x + 7.5f, y + 19.5f)
            lineTo(x + 13f, y + 30f)
            lineTo(x + 17.5f, y + 27.5f)
            lineTo(x + 12f, y + 17.5f)
            lineTo(x + 20f, y + 17.5f)
            close()
        }
        drawPath(path = arrow, color = Color.White)
        drawPath(path = arrow, color = Color(0xFF0F172A), style = Stroke(width = 2.2f))
    }
}

@Composable
private fun MagnifierLoupeOverlay(state: OverlayPointerUiState) {
    val density = LocalDensity.current
    val loupeDiameterDp = 104.dp
    val loupeRadiusPx = with(density) { (loupeDiameterDp / 2).toPx() }
    val verticalOffsetPx = with(density) { 96.dp.toPx() }

    val centerX = state.loupeFingerX
    val centerY = (state.loupeFingerY - verticalOffsetPx).coerceAtLeast(loupeRadiusPx + 8f)

    ComposeSurface(
        modifier = Modifier
            .offset {
                IntOffset(
                    (centerX - loupeRadiusPx).roundToInt(),
                    (centerY - loupeRadiusPx).roundToInt(),
                )
            }
            .size(loupeDiameterDp),
        shape = CircleShape,
        color = Color(0xE60B1220),
        border = BorderStroke(2.dp, Color(0xFF38BDF8)),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val mid = Offset(size.width / 2f, size.height / 2f)
                drawLine(
                    color = Color(0x6638BDF8),
                    start = Offset(mid.x, 12f),
                    end = Offset(mid.x, size.height - 12f),
                    strokeWidth = 1.5f,
                )
                drawLine(
                    color = Color(0x6638BDF8),
                    start = Offset(12f, mid.y),
                    end = Offset(size.width - 12f, mid.y),
                    strokeWidth = 1.5f,
                )
                drawCircle(color = Color(0xFF22D3EE), radius = 4f, center = mid)
            }
            Text(
                text = "${state.rdpX},${state.rdpY}",
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 10.dp),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFFE2E8F0),
            )
        }
    }
}

@Composable
private fun LatencyHudBadge(
    modifier: Modifier,
    hudStats: SessionHudStats,
    videoMode: VideoPipelineMode,
    zoomScale: Float,
) {
    val rttColor = when {
        hudStats.rttMs <= 0 -> Color(0xFF94A3B8)
        hudStats.rttMs < 65 -> Color(0xFF4ADE80)
        hudStats.rttMs < 140 -> Color(0xFFFBBF24)
        else -> Color(0xFFF87171)
    }
    val codecTag = if (videoMode == VideoPipelineMode.HARDWARE_H264_OES) "H264" else "RFX"
    val rttLabel = if (hudStats.rttMs > 0) "${hudStats.rttMs}ms" else "--ms"
    val zoomLabel = if (zoomScale > 1.01f) " • ${"%.1f".format(zoomScale)}x" else ""

    ComposeSurface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = Color(0xB30B1220),
        border = BorderStroke(1.dp, Color(0x3394A3B8)),
    ) {
        Text(
            text = "$rttLabel • ${hudStats.fps}fps • $codecTag$zoomLabel",
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall,
            color = rttColor,
        )
    }
}
