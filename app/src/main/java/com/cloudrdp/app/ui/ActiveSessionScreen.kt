package com.cloudrdp.app.ui

import android.view.Surface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.cloudrdp.app.session.RdpSurfaceHostView
import com.cloudrdp.input.RdpScancodes
import com.cloudrdp.nativeengine.PendingCertificatePrompt
import com.cloudrdp.nativeengine.RdpSessionState

@Composable
fun ActiveSessionScreen(
    sessionState: RdpSessionState,
    pendingCertificate: PendingCertificatePrompt?,
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onSingleTapClick: (Int, Int) -> Unit,
    onPointerMove: (Int, Int) -> Unit,
    onScancodeKey: (code: Int, extended: Boolean, down: Boolean) -> Unit,
    onTapScancode: (code: Int, extended: Boolean) -> Unit,
    onCommitUnicodeText: (CharSequence) -> Unit,
    onDisconnect: () -> Unit,
) {
    var hostViewRef by remember { mutableStateOf<RdpSurfaceHostView?>(null) }

    BackHandler {
        hostViewRef?.hideSoftKeyboard()
        onDisconnect()
    }

    val desktopW = (sessionState as? RdpSessionState.Connected)?.desktopWidth ?: 1280
    val desktopH = (sessionState as? RdpSessionState.Connected)?.desktopHeight ?: 720

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            factory = { ctx ->
                RdpSurfaceHostView(
                    context = ctx,
                    onSurfaceReady = onSurfaceAvailable,
                    onSurfaceDestroyedCallback = onSurfaceDestroyed,
                    onSingleTapClick = onSingleTapClick,
                    onPointerMove = onPointerMove,
                    onScancodeKey = onScancodeKey,
                    onCommitUnicodeText = onCommitUnicodeText,
                ).also { view ->
                    view.desktopWidth = desktopW
                    view.desktopHeight = desktopH
                    hostViewRef = view
                }
            },
            update = { view ->
                view.desktopWidth = desktopW
                view.desktopHeight = desktopH
                hostViewRef = view
            },
        )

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
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { hostViewRef?.showSoftKeyboard() }) {
                    Text("Kbd", color = MaterialTheme.colorScheme.primary)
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
                    onTapScancode(RdpScancodes.ENTER.code, RdpScancodes.ENTER.extended)
                }) {
                    Text("Enter", color = Color.White)
                }
                TextButton(onClick = {
                    hostViewRef?.hideSoftKeyboard()
                    onDisconnect()
                }) {
                    Text("Disconnect", color = Color(0xFFF87171), fontWeight = FontWeight.SemiBold)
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
                        text = "Negotiating NLA/TLS with ${sessionState.host}:${sessionState.port}...",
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
