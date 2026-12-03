package com.cloudrdp.nativeengine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RdpSessionModelsTest {

    @Test
    fun `wipeSecrets zeroes out password CharArray in place`() {
        val secret = "SuperSecret#2026".toCharArray()
        val config = RdpConnectionConfig(
            host = "10.0.0.5",
            port = 3389,
            username = "Administrator",
            password = secret,
            filesDirPath = "/tmp",
        )
        config.wipeSecrets()
        assertTrue(secret.all { it == '\u0000' })
    }

    @Test
    fun `PendingCertificatePrompt resolves CompletableDeferred on accept`() = runTest {
        val deferred = CompletableDeferred<Boolean>()
        val prompt = PendingCertificatePrompt(
            certificate = RdpCertificateInfo(
                host = "20.10.20.30",
                port = 3389,
                commonName = "win-cloud-vm",
                subject = "CN=win-cloud-vm",
                issuer = "CN=win-cloud-vm",
                sha256Fingerprint = "AA:BB:CC:DD",
                isChanged = false,
                oldFingerprint = null,
            ),
            decision = deferred,
        )
        prompt.accept()
        assertEquals(true, deferred.await())
    }

    @Test
    fun `encodeWheelFlags encodes positive and 9-bit twos-complement negative steps`() {
        assertEquals(0x0278, RdpPointerFlags.encodeWheelFlags(horizontal = false, deltaUnits = 120))
        assertEquals(0x0388, RdpPointerFlags.encodeWheelFlags(horizontal = false, deltaUnits = -120))
        assertEquals(0x0478, RdpPointerFlags.encodeWheelFlags(horizontal = true, deltaUnits = 120))
        assertEquals(0x0588, RdpPointerFlags.encodeWheelFlags(horizontal = true, deltaUnits = -120))
    }
}
