package com.cloudrdp.app.ui

import androidx.compose.ui.text.AnnotatedString

import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import com.cloudrdp.app.ConnectionFormDraft
import com.cloudrdp.app.CrashDiagnostics
import com.cloudrdp.app.ResolutionPreset
import com.cloudrdp.nativeengine.NativeEngineInfo
import com.cloudrdp.nativeengine.RdpSessionState
import com.cloudrdp.security.RdpSecurityPolicy
import com.cloudrdp.security.ServerProfile
import com.cloudrdp.security.ServerProfileSummary
import com.cloudrdp.security.SshAuthMode
import com.cloudrdp.security.SshTunnelConfig
import java.util.UUID

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConnectionScreen(
    sessionState: RdpSessionState,
    savedProfiles: List<ServerProfileSummary>,
    uiNotice: String?,
    engineInfo: NativeEngineInfo?,
    formDraft: ConnectionFormDraft = ConnectionFormDraft(),
    onFormDraftChange: (ConnectionFormDraft) -> Unit = {},
    onClearNotice: () -> Unit,
    onConnectSaved: (ServerProfileSummary) -> Unit,
    onEditSaved: (ServerProfileSummary, (ServerProfile) -> Unit) -> Unit,
    onDeleteSaved: (String) -> Unit,
    onSaveProfile: (profile: ServerProfile, connectAfterSave: Boolean) -> Unit,
    onQuickConnectEphemeral: (ServerProfile) -> Unit,
    crashReport: String? = null,
    onDismissCrashReport: () -> Unit = {},
) {
    val context = LocalContext.current
    var editingProfileId by rememberSaveable { mutableStateOf<String?>(null) }
    var displayName by rememberSaveable { mutableStateOf("") }
    var host by rememberSaveable { mutableStateOf(formDraft.host) }
    var port by rememberSaveable { mutableStateOf(formDraft.port) }
    var username by rememberSaveable { mutableStateOf(formDraft.username) }
    // Strict Guardrail #4: Never persist plaintext secrets in Bundle/SharedPreferences
    var password by remember { mutableStateOf("") }
    var domain by rememberSaveable { mutableStateOf(formDraft.domain) }
    var presetName by rememberSaveable { mutableStateOf(formDraft.presetName) }
    val selectedPreset = ResolutionPreset.entries.firstOrNull { it.name == presetName }
        ?: ResolutionPreset.HD_720P

    var requireNla by rememberSaveable { mutableStateOf(formDraft.requireNla) }
    var allowLegacyTls by rememberSaveable { mutableStateOf(formDraft.allowLegacyTls) }
    var requireBiometric by rememberSaveable { mutableStateOf(false) }

    // Built-in SSH Port-Forwarding Tunnel fields
    var sshEnabled by rememberSaveable { mutableStateOf(false) }
    var sshHost by rememberSaveable { mutableStateOf("") }
    var sshPort by rememberSaveable { mutableStateOf("22") }
    var sshUsername by rememberSaveable { mutableStateOf("ubuntu") }
    var sshAuthModeName by rememberSaveable { mutableStateOf(SshAuthMode.PRIVATE_KEY.name) }
    val sshAuthMode = SshAuthMode.entries.firstOrNull { it.name == sshAuthModeName }
        ?: SshAuthMode.PRIVATE_KEY
    var sshPassword by remember { mutableStateOf("") }
    var sshPrivateKeyPem by remember { mutableStateOf("") }
    var sshKeyPassphrase by remember { mutableStateOf("") }
    var sshHostPin by rememberSaveable { mutableStateOf("") }

    var localValidationError by remember { mutableStateOf<String?>(null) }
    var showEngineDetails by rememberSaveable { mutableStateOf(false) }

    fun syncDraft(
        nextHost: String = host,
        nextPort: String = port,
        nextUsername: String = username,
        nextDomain: String = domain,
        nextPresetName: String = presetName,
        nextRequireNla: Boolean = requireNla,
        nextAllowLegacyTls: Boolean = allowLegacyTls,
    ) {
        onFormDraftChange(
            ConnectionFormDraft(
                host = nextHost,
                port = nextPort,
                username = nextUsername,
                domain = nextDomain,
                presetName = nextPresetName,
                requireNla = nextRequireNla,
                allowLegacyTls = nextAllowLegacyTls,
            ),
        )
    }

    fun populateForm(p: ServerProfile) {
        val nextPreset = ResolutionPreset.fromDimensions(p.desktopWidth, p.desktopHeight).name
        editingProfileId = p.id
        displayName = p.displayName
        host = p.host
        port = p.port.toString()
        username = p.username
        password = p.password
        domain = p.domain
        presetName = nextPreset
        requireNla = p.policy.requireNla
        allowLegacyTls = p.policy.allowLegacyTls
        requireBiometric = p.policy.requireBiometricUnlock
        sshEnabled = p.sshTunnel.enabled
        sshHost = p.sshTunnel.sshHost
        sshPort = p.sshTunnel.sshPort.toString()
        sshUsername = p.sshTunnel.sshUsername
        sshAuthModeName = p.sshTunnel.authMode.name
        sshPassword = p.sshTunnel.sshPassword
        sshPrivateKeyPem = p.sshTunnel.sshPrivateKeyPem
        sshKeyPassphrase = p.sshTunnel.sshKeyPassphrase
        sshHostPin = p.sshTunnel.pinnedHostKeySha256
        localValidationError = null
        syncDraft(
            nextHost = p.host,
            nextPort = p.port.toString(),
            nextUsername = p.username,
            nextDomain = p.domain,
            nextPresetName = nextPreset,
            nextRequireNla = p.policy.requireNla,
            nextAllowLegacyTls = p.policy.allowLegacyTls,
        )
    }

    fun resetForm() {
        editingProfileId = null
        displayName = ""
        host = ""
        port = "3389"
        username = "Administrator"
        password = ""
        domain = ""
        presetName = ResolutionPreset.HD_720P.name
        requireNla = true
        allowLegacyTls = false
        requireBiometric = false
        sshEnabled = false
        sshHost = ""
        sshPort = "22"
        sshAuthModeName = SshAuthMode.PRIVATE_KEY.name
        sshPassword = ""
        sshPrivateKeyPem = ""
        sshKeyPassphrase = ""
        sshHostPin = ""
        localValidationError = null
        onFormDraftChange(ConnectionFormDraft())
    }

    fun buildValidatedProfile(forConnect: Boolean = true): ServerProfile? {
        val trimmedHost = host.trim()
        if (trimmedHost.isEmpty()) {
            localValidationError = "Remote Windows host or IP is required."
            return null
        }
        if (forConnect && requireNla && password.isEmpty()) {
            localValidationError = "CredSSP/NLA requires your Windows password before connecting — " +
                "enter the password, or turn off 'Enforce CredSSP / NLA' if your server has NLA disabled."
            return null
        }
        val parsedPort = port.trim().toIntOrNull()
        if (parsedPort == null || parsedPort !in 1..65535) {
            localValidationError = "RDP port must be between 1 and 65535."
            return null
        }
        val parsedSshPort = sshPort.trim().toIntOrNull() ?: 22
        if (sshEnabled) {
            if (sshHost.isBlank() || sshUsername.isBlank()) {
                localValidationError = "SSH bastion host and username are required when SSH tunneling is enabled."
                return null
            }
            if (parsedSshPort !in 1..65535) {
                localValidationError = "SSH port must be between 1 and 65535."
                return null
            }
            if (sshAuthMode == SshAuthMode.PRIVATE_KEY && sshPrivateKeyPem.isBlank()) {
                localValidationError = "Paste an OpenSSH/PEM private key or switch SSH auth to Password."
                return null
            }
        }

        val policy = runCatching {
            RdpSecurityPolicy(
                requireNla = requireNla,
                allowLegacyTls = allowLegacyTls,
                enforceTofuPinning = true,
                requireBiometricUnlock = requireBiometric,
            )
        }.getOrElse { err ->
            localValidationError = err.message
            return null
        }

        localValidationError = null
        return ServerProfile(
            id = editingProfileId ?: UUID.randomUUID().toString(),
            displayName = displayName.trim().ifEmpty { "${username.trim()}@$trimmedHost" },
            host = trimmedHost,
            port = parsedPort,
            username = username.trim(),
            password = password,
            domain = domain.trim(),
            desktopWidth = selectedPreset.width,
            desktopHeight = selectedPreset.height,
            policy = policy,
            sshTunnel = SshTunnelConfig(
                enabled = sshEnabled,
                sshHost = sshHost.trim(),
                sshPort = parsedSshPort,
                sshUsername = sshUsername.trim(),
                authMode = sshAuthMode,
                sshPassword = if (sshAuthMode == SshAuthMode.PASSWORD) sshPassword else "",
                sshPrivateKeyPem = if (sshAuthMode == SshAuthMode.PRIVATE_KEY) sshPrivateKeyPem.trim() else "",
                sshKeyPassphrase = if (sshAuthMode == SshAuthMode.PRIVATE_KEY) sshKeyPassphrase else "",
                pinnedHostKeySha256 = sshHostPin.trim(),
            ),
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
                text = "Zero-Trust Keystore Vault • TOFU Pinning • SSH Tunnel • Hardware H.264",
                style = MaterialTheme.typography.bodySmall,
            )

            val bannerMessage = localValidationError ?: uiNotice ?: when (sessionState) {
                is RdpSessionState.Error -> "Session error: ${sessionState.message}"
                is RdpSessionState.Disconnected -> "Disconnected: ${sessionState.reason}"
                else -> null
            }

            if (bannerMessage != null) {
                val isError = localValidationError != null || sessionState is RdpSessionState.Error
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = if (isError) Color(0xFF2D1218) else Color(0xFF102A3A),
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = bannerMessage,
                            modifier = Modifier.weight(1f),
                            color = if (isError) Color(0xFFFCA5A5) else Color(0xFF7DD3FC),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        if (uiNotice != null) {
                            TextButton(onClick = onClearNotice) {
                                Text("OK")
                            }
                        }
                    }
                }
            }

            if (crashReport != null) {
                val clipboard = LocalClipboardManager.current
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2D1218)),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "The app closed unexpectedly last time — crash report:",
                            color = Color(0xFFFCA5A5),
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = crashReport.take(3_500),
                            color = Color(0xFFFECACA),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = {
                                runCatching { clipboard.setText(AnnotatedString(crashReport)) }
                            }) {
                                Text("Copy report")
                            }
                            TextButton(onClick = onDismissCrashReport) {
                                Text("Dismiss")
                            }
                        }
                    }
                }
            }

            // 1. Saved Encrypted Keystore Vault Profiles
            if (savedProfiles.isNotEmpty()) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "Encrypted Vault Profiles (AES-256-GCM)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        savedProfiles.forEach { item ->
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF0B1220)),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = item.displayName,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        text = "${item.username}@${item.host}:${item.port} (${item.desktopWidth}×${item.desktopHeight})",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        if (item.requireNla) {
                                            AssistChip(onClick = {}, label = { Text("NLA") })
                                        }
                                        if (item.sshEnabled) {
                                            AssistChip(onClick = {}, label = { Text("SSH Tunnel") })
                                        }
                                        if (item.requireBiometricUnlock) {
                                            AssistChip(onClick = {}, label = { Text("Biometric 🔒") })
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            CrashDiagnostics.breadcrumb(context, "ui:connect_clicked mode=saved")
                                            onConnectSaved(item)
                                        }) {
                                            Text(if (item.requireBiometricUnlock) "Unlock & Connect" else "Connect")
                                        }
                                        OutlinedButton(onClick = {
                                            onEditSaved(item) { decrypted -> populateForm(decrypted) }
                                        }) {
                                            Text("Edit")
                                        }
                                        TextButton(onClick = { onDeleteSaved(item.id) }) {
                                            Text("Delete", color = Color(0xFFF87171))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 2. New / Edit Profile & Ephemeral Quick Connect Form
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (editingProfileId != null) "Edit Server Profile" else "New Cloud Server",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (editingProfileId != null) {
                            TextButton(onClick = ::resetForm) {
                                Text("New")
                            }
                        }
                    }

                    OutlinedTextField(
                        value = displayName,
                        onValueChange = { displayName = it },
                        label = { Text("Profile Label (optional)") },
                        placeholder = { Text("AWS Windows DevBox") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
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
                                syncDraft(nextHost = it)
                            },
                            label = { Text("RDP Host / Private IP") },
                            placeholder = { Text("10.0.1.25") },
                            singleLine = true,
                            modifier = Modifier.weight(0.72f),
                        )
                        OutlinedTextField(
                            value = port,
                            onValueChange = {
                                port = it
                                localValidationError = null
                                syncDraft(nextPort = it)
                            },
                            label = { Text("Port") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(0.28f),
                        )
                    }

                    OutlinedTextField(
                        value = username,
                        onValueChange = {
                            username = it
                            syncDraft(nextUsername = it)
                        },
                        label = { Text("Windows Username") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Windows Password (Keystore AES-GCM)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = domain,
                        onValueChange = {
                            domain = it
                            syncDraft(nextDomain = it)
                        },
                        label = { Text("Domain (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Text("Viewport Resolution", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ResolutionPreset.entries.forEach { preset ->
                            FilterChip(
                                selected = selectedPreset == preset,
                                onClick = {
                                    presetName = preset.name
                                    syncDraft(nextPresetName = preset.name)
                                },
                                label = { Text("${preset.width}×${preset.height}") },
                            )
                        }
                    }

                    // Zero-Trust Security Switches
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Enforce CredSSP / NLA", fontWeight = FontWeight.Medium)
                            Text("Reject insecure pre-auth downgrades", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(
                            checked = requireNla,
                            onCheckedChange = { checked ->
                                val nextTls = if (!checked) true else allowLegacyTls
                                requireNla = checked
                                allowLegacyTls = nextTls
                                localValidationError = null
                                syncDraft(nextRequireNla = checked, nextAllowLegacyTls = nextTls)
                            },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Allow Legacy TLS", fontWeight = FontWeight.Medium)
                            Text("Only if Windows VM disables NLA", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(
                            checked = allowLegacyTls,
                            onCheckedChange = { checked ->
                                val nextNla = if (!checked && !requireNla) true else requireNla
                                allowLegacyTls = checked
                                requireNla = nextNla
                                localValidationError = null
                                syncDraft(nextRequireNla = nextNla, nextAllowLegacyTls = checked)
                            },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Biometric Vault Lock", fontWeight = FontWeight.Medium)
                            Text("Require fingerprint / face before decrypting", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(
                            checked = requireBiometric,
                            onCheckedChange = { requireBiometric = it },
                        )
                    }

                    // Built-in SSH Port-Forwarding Tunnel
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Built-in SSH Tunnel", fontWeight = FontWeight.Medium)
                            Text("Forward 127.0.0.1:<ephemeral> -> remote:3389", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(
                            checked = sshEnabled,
                            onCheckedChange = { sshEnabled = it },
                        )
                    }

                    if (sshEnabled) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedTextField(
                                value = sshHost,
                                onValueChange = { sshHost = it },
                                label = { Text("SSH Bastion Host") },
                                singleLine = true,
                                modifier = Modifier.weight(0.72f),
                            )
                            OutlinedTextField(
                                value = sshPort,
                                onValueChange = { sshPort = it },
                                label = { Text("SSH Port") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(0.28f),
                            )
                        }

                        OutlinedTextField(
                            value = sshUsername,
                            onValueChange = { sshUsername = it },
                            label = { Text("SSH Username") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = sshAuthMode == SshAuthMode.PRIVATE_KEY,
                                onClick = { sshAuthModeName = SshAuthMode.PRIVATE_KEY.name },
                                label = { Text("SSH Private Key") },
                            )
                            FilterChip(
                                selected = sshAuthMode == SshAuthMode.PASSWORD,
                                onClick = { sshAuthModeName = SshAuthMode.PASSWORD.name },
                                label = { Text("SSH Password") },
                            )
                        }

                        if (sshAuthMode == SshAuthMode.PRIVATE_KEY) {
                            OutlinedTextField(
                                value = sshPrivateKeyPem,
                                onValueChange = { sshPrivateKeyPem = it },
                                label = { Text("PEM / OpenSSH Private Key (Keystore Encrypted)") },
                                minLines = 3,
                                maxLines = 6,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = sshKeyPassphrase,
                                onValueChange = { sshKeyPassphrase = it },
                                label = { Text("Key Passphrase (optional)") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            OutlinedTextField(
                                value = sshPassword,
                                onValueChange = { sshPassword = it },
                                label = { Text("SSH Password (Keystore Encrypted)") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        OutlinedTextField(
                            value = sshHostPin,
                            onValueChange = { sshHostPin = it },
                            label = { Text("Pinned SSH Host Fingerprint (optional)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    Button(
                        onClick = {
                            val built = buildValidatedProfile() ?: return@Button
                            CrashDiagnostics.breadcrumb(context, "ui:connect_clicked mode=save_and_connect")
                            onSaveProfile(built, true)
                            editingProfileId = null
                            password = ""
                            sshPassword = ""
                            sshPrivateKeyPem = ""
                            sshKeyPassphrase = ""
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "Save to Vault & Connect",
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                val built = buildValidatedProfile(forConnect = false)
                                    ?: return@OutlinedButton
                                onSaveProfile(built, false)
                                resetForm()
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Save Only")
                        }
                        OutlinedButton(
                            onClick = {
                                val built = buildValidatedProfile() ?: return@OutlinedButton
                                CrashDiagnostics.breadcrumb(context, "ui:connect_clicked mode=quick_connect")
                                onQuickConnectEphemeral(built)
                                password = ""
                                sshPassword = ""
                                sshPrivateKeyPem = ""
                                sshKeyPassphrase = ""
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Quick Connect")
                        }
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
