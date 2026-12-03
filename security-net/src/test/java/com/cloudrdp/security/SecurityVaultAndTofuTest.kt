package com.cloudrdp.security

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.GeneralSecurityException

class SecurityVaultAndTofuTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `EncryptedProfileVault round-trips profiles and stores zero plaintext on disk`() = runTest {
        val vaultFile = tempFolder.newFile("profiles.vault")
        val crypto = AesGcmCryptoEngine(InMemoryVaultKeyProvider())
        val vault = EncryptedProfileVault(vaultFile, crypto)

        val rawPassword = "MyUltraSecretRdpPassword!2026"
        val rawSshKey = "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXktdjEAAAAA\n-----END OPENSSH PRIVATE KEY-----"

        val profile = ServerProfile(
            displayName = "AWS Prod Windows",
            host = "10.24.0.15",
            port = 3389,
            username = "Administrator",
            password = rawPassword,
            domain = "CORP",
            policy = RdpSecurityPolicy(
                requireNla = true,
                allowLegacyTls = false,
                requireBiometricUnlock = true,
            ),
            sshTunnel = SshTunnelConfig(
                enabled = true,
                sshHost = "bastion.example.com",
                sshPort = 22,
                sshUsername = "ubuntu",
                authMode = SshAuthMode.PRIVATE_KEY,
                sshPrivateKeyPem = rawSshKey,
            ),
        )

        val summaries = vault.upsertProfile(profile)
        assertEquals(1, summaries.size)
        assertTrue(summaries.single().sshEnabled)
        assertTrue(summaries.single().requireBiometricUnlock)

        // Verify Strict Guardrail #4: raw file on disk contains NO plaintext password or SSH key!
        val onDiskString = String(vaultFile.readBytes(), Charsets.ISO_8859_1)
        assertFalse(onDiskString.contains(rawPassword))
        assertFalse(onDiskString.contains("BEGIN OPENSSH PRIVATE KEY"))
        assertFalse(onDiskString.contains("10.24.0.15"))

        // Decrypt and verify full fidelity
        val decrypted = vault.getDecryptedProfile(profile.id)
        assertNotNull(decrypted)
        assertEquals(rawPassword, decrypted!!.password)
        assertEquals(rawSshKey, decrypted.sshTunnel.sshPrivateKeyPem)

        // Tampering a single byte in ciphertext triggers GCM authentication failure
        val tampered = vaultFile.readBytes()
        tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0xFF).toByte()
        vaultFile.writeBytes(tampered)
        assertThrows(GeneralSecurityException::class.java) {
            kotlinx.coroutines.runBlocking { vault.listSummaries() }
        }
    }

    @Test
    fun `TofuCertificateStore pins first use, approves match, and detects MITM change`() = runTest {
        val storeFile = tempFolder.newFile("tofu.bin")
        val crypto = AesGcmCryptoEngine(InMemoryVaultKeyProvider())
        val tofu = TofuCertificateStore(storeFile, crypto)

        val fp1 = "AA:11:BB:22:CC:33:DD:44"
        val fpAttacker = "FF:99:EE:88:DD:77:CC:66"

        // 1. First connection -> FirstUseUnknown
        val first = tofu.evaluate("WinCloud.Example.com", 3389, fp1)
        assertTrue(first is TofuEvaluation.FirstUseUnknown)

        // 2. Pin fingerprint -> TrustedMatch on subsequent connections
        tofu.pinCertificate("wincloud.example.com", 3389, "WinCloud", fp1)
        val second = tofu.evaluate("WINCLOUD.EXAMPLE.COM", 3389, "aa:11:bb:22:cc:33:dd:44")
        assertTrue(second is TofuEvaluation.TrustedMatch)

        // 3. Unexpected certificate change -> MitmMismatch!
        val mismatch = tofu.evaluate("wincloud.example.com", 3389, fpAttacker)
        assertTrue(mismatch is TofuEvaluation.MitmMismatch)
        val mitm = mismatch as TofuEvaluation.MitmMismatch
        assertEquals(fp1, mitm.pinnedFingerprint)
        assertEquals(fpAttacker, mitm.presentedFingerprint)
    }

    @Test
    fun `AutoReconnectTracker follows 1s, 2s, 4s exponential backoff with max 3 retries`() {
        val tracker = AutoReconnectTracker()
        assertEquals(1_000L, tracker.nextBackoffDelayOrNull())
        assertEquals(2_000L, tracker.nextBackoffDelayOrNull())
        assertEquals(4_000L, tracker.nextBackoffDelayOrNull())
        assertNull(tracker.nextBackoffDelayOrNull())

        tracker.reset()
        assertEquals(1_000L, tracker.nextBackoffDelayOrNull())
    }
}
