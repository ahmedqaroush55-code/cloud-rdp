package com.cloudrdp.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.cloudrdp.app.ResolutionPreset
import com.cloudrdp.nativeengine.NativeEngineInfo
import com.cloudrdp.nativeengine.RdpSessionState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConnectionScreen(
    sessionState: RdpSessionState,
    engineInfo: NativeEngineInfo?,
    onConnect: (
        host: String,
        port: String,
        username: String,
        password: String,
        domain: String,
        preset: ResolutionPreset,
        requireNla: Boolean,
        allowLegacyTls: Boolean,
    ) -> String?,
) {
    var host by rememberSaveable { mutableStateOf("") }
    var port by rememberSaveable { mutableStateOf("3389") }
    var username by rememberSaveable { mutableStateOf("Administrator") }
    // Strict Guardrail #4: Never persist plaintext password across process death
    var password by remember { mutableStateOf("") }
    var domain by rememberSaveable { mutableStateOf("") }
    var selectedPreset by rememberSaveable { mutableStateOf(ResolutionPreset.HD_720P) }
    var requireNla by rememberSaveable { mutableStateOf(true) }
    var allowLegacyTls by rememberSaveable { mutableStateOf(false) }
    var localValidationError by remember { mutableStateOf<String?>(null) }
    var showEngineDetails by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .padding(horizontal = 20.dp, vertical = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = "Cloud RDP Client",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = "Direct NLA/TLS Windows Cloud Session • Zero-Copy Native Engine",
                style = MaterialTheme.typography.bodySmall,
            )

            val bannerMessage = localValidationError ?: when (sessionState) {
                is RdpSessionState.Error -> "Connection failed: ${sessionState.message} (0x${sessionState.errorCode.toUInt().toString(16)})"
                is RdpSessionState.Disconnected -> "Disconnected: ${sessionState.reason}"
                else -> null
            }

            if (bannerMessage != null) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2D1218)),
                ) {
                    Text(
                        text = bannerMessage,
                        modifier = Modifier.padding(12.dp),
                        color = Color(0xFFFCA5A5),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "Windows Cloud Server",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedTextField(
                            value = host,
                            onValueChange = {
                                host = it
                                localValidationError = null
                            },
                            label = { Text("Host / IP") },
                            placeholder = { Text("20.10.20.30") },
                            singleLine = true,
                            modifier = Modifier.weight(0.72f),
                        )
                        OutlinedTextField(
                            value = port,
                            onValueChange = {
                                port = it
                                localValidationError = null
                            },
                            label = { Text("Port") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(0.28f),
                        )
                    }

                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Username") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Password (in-memory only)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = domain,
                        onValueChange = { domain = it },
                        label = { Text("Domain (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Text(
                        text = "Remote Viewport Resolution",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ResolutionPreset.entries.forEach { preset ->
                            FilterChip(
                                selected = selectedPreset == preset,
                                onClick = { selectedPreset = preset },
                                label = { Text("${preset.width}×${preset.height}") },
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Enforce CredSSP / NLA", fontWeight = FontWeight.Medium)
                            Text(
                                "Recommended zero-trust pre-session auth",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(
                            checked = requireNla,
                            onCheckedChange = { checked ->
                                requireNla = checked
                                if (!checked) {
                                    allowLegacyTls = true
                                }
                            },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Allow Legacy TLS Fallback", fontWeight = FontWeight.Medium)
                            Text(
                                "Enable only if remote VM disables NLA",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(
                            checked = allowLegacyTls,
                            onCheckedChange = { checked ->
                                allowLegacyTls = checked
                                if (!checked && !requireNla) {
                                    requireNla = true
                                }
                            },
                        )
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    Button(
                        onClick = {
                            val err = onConnect(
                                host,
                                port,
                                username,
                                password,
                                domain,
                                selectedPreset,
                                requireNla,
                                allowLegacyTls,
                            )
                            localValidationError = err
                            if (err == null) {
                                password = ""
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "Connect to Windows VM",
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    }
                }
            }

            if (engineInfo != null) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "FreeRDP ${engineInfo.freeRdpVersion} • arm64-v8a",
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                            TextButton(onClick = { showEngineDetails = !showEngineDetails }) {
                                Text(if (showEngineDetails) "Hide" else "Build Flags")
                            }
                        }
                        if (showEngineDetails) {
                            Text(
                                text = engineInfo.buildConfigSummary,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
    }
}
