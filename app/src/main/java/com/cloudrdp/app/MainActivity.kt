package com.cloudrdp.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cloudrdp.app.ui.theme.CloudRdpTheme
import com.cloudrdp.input.InteractionMode
import com.cloudrdp.nativeengine.FreeRdpBridge
import com.cloudrdp.nativeengine.NativeEngineInfo
import com.cloudrdp.security.RdpSecurityPolicy

sealed interface EngineProbeState {
    data object Loading : EngineProbeState
    data class Ready(val info: NativeEngineInfo) : EngineProbeState
    data class Failed(val message: String) : EngineProbeState
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CloudRdpTheme {
                FoundationDiagnosticsScreen()
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FoundationDiagnosticsScreen() {
    var probeState by remember { mutableStateOf<EngineProbeState>(EngineProbeState.Loading) }
    val defaultSecurity = remember { RdpSecurityPolicy() }
    val defaultMode = remember { InteractionMode.TRACKPAD }

    LaunchedEffect(Unit) {
        probeState = runCatching {
            FreeRdpBridge.queryNativeEngineInfo()
        }.fold(
            onSuccess = { EngineProbeState.Ready(it) },
            onFailure = { EngineProbeState.Failed(it.message ?: it::class.java.simpleName) }
        )
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "Cloud RDP Client",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = "Phase 1 Foundation • Native FreeRDP 3.x Engine (arm64-v8a)",
                style = MaterialTheme.typography.bodyMedium,
            )

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Native JNI Verification (Dispatchers.IO)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )

                    when (val state = probeState) {
                        is EngineProbeState.Loading -> {
                            CircularProgressIndicator()
                            Text("Loading librdp-native.so off main thread...")
                        }

                        is EngineProbeState.Ready -> {
                            Text(
                                text = "freerdp_get_version_string(): ${state.info.freeRdpVersion}",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                AssistChip(
                                    onClick = {},
                                    label = { Text("GFX H.264: ${if (state.info.supportsGfxH264) "ON" else "OFF"}") },
                                )
                                AssistChip(
                                    onClick = {},
                                    label = { Text("AMediaCodec: ${if (state.info.supportsMediaCodec) "ON" else "OFF"}") },
                                )
                                AssistChip(
                                    onClick = {},
                                    label = { Text("OpenH264: ${if (state.info.supportsOpenH264) "ON" else "OFF"}") },
                                )
                                AssistChip(
                                    onClick = {},
                                    label = { Text("NLA Required: ${defaultSecurity.requireNla}") },
                                )
                                AssistChip(
                                    onClick = {},
                                    label = { Text("Mode: ${defaultMode.name}") },
                                )
                            }
                            Text(
                                text = state.info.buildConfigSummary,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }

                        is EngineProbeState.Failed -> {
                            Text(
                                text = "JNI Error: ${state.message}",
                                color = MaterialTheme.colorScheme.error,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
            }
        }
    }
}
