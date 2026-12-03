package com.cloudrdp.security

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID

enum class SshAuthMode {
    PASSWORD,
    PRIVATE_KEY,
}

data class SshTunnelConfig(
    val enabled: Boolean = false,
    val sshHost: String = "",
    val sshPort: Int = 22,
    val sshUsername: String = "",
    val authMode: SshAuthMode = SshAuthMode.PRIVATE_KEY,
    val sshPassword: String = "",
    val sshPrivateKeyPem: String = "",
    val sshKeyPassphrase: String = "",
    val pinnedHostKeySha256: String = "",
)

data class ServerProfile(
    val id: String = UUID.randomUUID().toString(),
    val displayName: String,
    val host: String,
    val port: Int = 3389,
    val username: String,
    val password: String,
    val domain: String = "",
    val desktopWidth: Int = 1280,
    val desktopHeight: Int = 720,
    val policy: RdpSecurityPolicy = RdpSecurityPolicy(),
    val sshTunnel: SshTunnelConfig = SshTunnelConfig(),
) {
    fun toSummary(): ServerProfileSummary = ServerProfileSummary(
        id = id,
        displayName = displayName.ifBlank { "$username@$host" },
        host = host,
        port = port,
        username = username,
        desktopWidth = desktopWidth,
        desktopHeight = desktopHeight,
        requireNla = policy.requireNla,
        requireBiometricUnlock = policy.requireBiometricUnlock,
        sshEnabled = sshTunnel.enabled,
    )
}

/**
 * Redacted summary safe to hold in UI list memory prior to biometric unlock.
 * Contains zero passwords or SSH private keys.
 */
data class ServerProfileSummary(
    val id: String,
    val displayName: String,
    val host: String,
    val port: Int,
    val username: String,
    val desktopWidth: Int,
    val desktopHeight: Int,
    val requireNla: Boolean,
    val requireBiometricUnlock: Boolean,
    val sshEnabled: Boolean,
)

/**
 * Zero-trust server profile vault storing all server configurations, passwords, and SSH keys
 * inside an `AES/GCM/NoPadding` encrypted binary container (Strict Guardrail #4).
 */
class EncryptedProfileVault(
    private val vaultFile: File,
    private val crypto: AesGcmCryptoEngine,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()

    suspend fun listSummaries(): List<ServerProfileSummary> = withContext(ioDispatcher) {
        mutex.withLock {
            readAllLocked().map { it.toSummary() }
        }
    }

    suspend fun getDecryptedProfile(profileId: String): ServerProfile? = withContext(ioDispatcher) {
        mutex.withLock {
            readAllLocked().firstOrNull { it.id == profileId }
        }
    }

    suspend fun upsertProfile(profile: ServerProfile): List<ServerProfileSummary> =
        withContext(ioDispatcher) {
            mutex.withLock {
                val current = readAllLocked().toMutableList()
                val idx = current.indexOfFirst { it.id == profile.id }
                if (idx >= 0) {
                    current[idx] = profile
                } else {
                    current.add(profile)
                }
                writeAllLocked(current)
                current.map { it.toSummary() }
            }
        }

    suspend fun deleteProfile(profileId: String): List<ServerProfileSummary> =
        withContext(ioDispatcher) {
            mutex.withLock {
                val updated = readAllLocked().filterNot { it.id == profileId }
                writeAllLocked(updated)
                updated.map { it.toSummary() }
            }
        }

    private fun readAllLocked(): List<ServerProfile> {
        if (!vaultFile.exists() || vaultFile.length() == 0L) {
            return emptyList()
        }
        val envelope = vaultFile.readBytes()
        val plaintext = crypto.decrypt(envelope, VAULT_AAD)
        return try {
            decodeProfiles(plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    private fun writeAllLocked(profiles: List<ServerProfile>) {
        vaultFile.parentFile?.mkdirs()
        val serialized = encodeProfiles(profiles)
        val encrypted = try {
            crypto.encrypt(serialized, VAULT_AAD)
        } finally {
            serialized.fill(0)
        }
        val tmpFile = File(vaultFile.parentFile, "${vaultFile.name}.tmp")
        tmpFile.writeBytes(encrypted)
        if (!tmpFile.renameTo(vaultFile)) {
            vaultFile.writeBytes(encrypted)
            tmpFile.delete()
        }
    }

    private fun encodeProfiles(profiles: List<ServerProfile>): ByteArray {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { out ->
            out.writeInt(FORMAT_VERSION_1)
            out.writeInt(profiles.size)
            for (p in profiles) {
                out.writeUTF(p.id)
                out.writeUTF(p.displayName)
                out.writeUTF(p.host)
                out.writeInt(p.port)
                out.writeUTF(p.username)
                writeLongUtf(out, p.password)
                out.writeUTF(p.domain)
                out.writeInt(p.desktopWidth)
                out.writeInt(p.desktopHeight)
                out.writeBoolean(p.policy.requireNla)
                out.writeBoolean(p.policy.allowLegacyTls)
                out.writeBoolean(p.policy.enforceTofuPinning)
                out.writeBoolean(p.policy.requireBiometricUnlock)
                out.writeBoolean(p.sshTunnel.enabled)
                out.writeUTF(p.sshTunnel.sshHost)
                out.writeInt(p.sshTunnel.sshPort)
                out.writeUTF(p.sshTunnel.sshUsername)
                out.writeUTF(p.sshTunnel.authMode.name)
                writeLongUtf(out, p.sshTunnel.sshPassword)
                writeLongUtf(out, p.sshTunnel.sshPrivateKeyPem)
                writeLongUtf(out, p.sshTunnel.sshKeyPassphrase)
                out.writeUTF(p.sshTunnel.pinnedHostKeySha256)
            }
        }
        return baos.toByteArray()
    }

    private fun decodeProfiles(bytes: ByteArray): List<ServerProfile> {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val version = input.readInt()
            check(version == FORMAT_VERSION_1) { "Unsupported profile format version: $version" }
            val count = input.readInt().coerceIn(0, 10_000)
            val result = ArrayList<ServerProfile>(count)
            repeat(count) {
                val id = input.readUTF()
                val displayName = input.readUTF()
                val host = input.readUTF()
                val port = input.readInt()
                val username = input.readUTF()
                val password = readLongUtf(input)
                val domain = input.readUTF()
                val deskW = input.readInt()
                val deskH = input.readInt()
                val reqNla = input.readBoolean()
                val allowTls = input.readBoolean()
                val enforceTofu = input.readBoolean()
                val reqBio = input.readBoolean()
                val sshEnabled = input.readBoolean()
                val sshHost = input.readUTF()
                val sshPort = input.readInt()
                val sshUser = input.readUTF()
                val sshModeName = input.readUTF()
                val sshPass = readLongUtf(input)
                val sshKeyPem = readLongUtf(input)
                val sshKeyPass = readLongUtf(input)
                val sshHostPin = input.readUTF()

                result += ServerProfile(
                    id = id,
                    displayName = displayName,
                    host = host,
                    port = port,
                    username = username,
                    password = password,
                    domain = domain,
                    desktopWidth = deskW,
                    desktopHeight = deskH,
                    policy = RdpSecurityPolicy(
                        requireNla = reqNla,
                        allowLegacyTls = allowTls || !reqNla,
                        enforceTofuPinning = enforceTofu,
                        requireBiometricUnlock = reqBio,
                    ),
                    sshTunnel = SshTunnelConfig(
                        enabled = sshEnabled,
                        sshHost = sshHost,
                        sshPort = sshPort,
                        sshUsername = sshUser,
                        authMode = runCatching { SshAuthMode.valueOf(sshModeName) }
                            .getOrDefault(SshAuthMode.PRIVATE_KEY),
                        sshPassword = sshPass,
                        sshPrivateKeyPem = sshKeyPem,
                        sshKeyPassphrase = sshKeyPass,
                        pinnedHostKeySha256 = sshHostPin,
                    ),
                )
            }
            return result
        }
    }

    private fun writeLongUtf(out: DataOutputStream, text: String) {
        val utf8 = text.toByteArray(Charsets.UTF_8)
        try {
            out.writeInt(utf8.size)
            out.write(utf8)
        } finally {
            utf8.fill(0)
        }
    }

    private fun readLongUtf(input: DataInputStream): String {
        val len = input.readInt()
        check(len in 0..(256 * 1024)) { "Invalid secret field length: $len" }
        val buf = ByteArray(len)
        input.readFully(buf)
        return try {
            String(buf, Charsets.UTF_8)
        } finally {
            buf.fill(0)
        }
    }

    companion object {
        private const val FORMAT_VERSION_1 = 1
        private val VAULT_AAD = "cloudrdp.profiles.vault.v1".toByteArray(Charsets.UTF_8)
    }
}
