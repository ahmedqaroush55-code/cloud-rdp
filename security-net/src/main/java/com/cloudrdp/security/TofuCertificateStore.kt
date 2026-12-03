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
import java.util.Locale

data class PinnedHostCertificate(
    val hostKey: String,
    val sha256Fingerprint: String,
    val commonName: String,
    val firstSeenEpochMs: Long,
)

sealed interface TofuEvaluation {
    /** Presented SHA-256 certificate fingerprint matches the pinned host fingerprint. */
    data class TrustedMatch(val pin: PinnedHostCertificate) : TofuEvaluation

    /** Host has never been seen before; ask user to verify & pin on first use. */
    data class FirstUseUnknown(
        val hostKey: String,
        val normalizedFingerprint: String,
    ) : TofuEvaluation

    /**
     * SECURITY CRITICAL: Presented certificate differs from the stored SHA-256 pin!
     * Connection MUST be aborted immediately and an explicit MITM warning displayed.
     */
    data class MitmMismatch(
        val hostKey: String,
        val pinnedFingerprint: String,
        val presentedFingerprint: String,
        val firstSeenEpochMs: Long,
    ) : TofuEvaluation
}

/**
 * Trust-On-First-Use (TOFU) TLS SHA-256 fingerprint store protected by AES-GCM integrity authentication.
 */
class TofuCertificateStore(
    private val storeFile: File,
    private val crypto: AesGcmCryptoEngine,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()

    suspend fun evaluate(
        logicalHost: String,
        logicalPort: Int,
        presentedFingerprint: String,
    ): TofuEvaluation = withContext(ioDispatcher) {
        val key = normalizeHostKey(logicalHost, logicalPort)
        val normFp = normalizeFingerprint(presentedFingerprint)
        mutex.withLock {
            val pins = readPinsLocked()
            val existing = pins[key]
            when {
                existing == null -> TofuEvaluation.FirstUseUnknown(key, normFp)
                existing.sha256Fingerprint == normFp -> TofuEvaluation.TrustedMatch(existing)
                else -> TofuEvaluation.MitmMismatch(
                    hostKey = key,
                    pinnedFingerprint = existing.sha256Fingerprint,
                    presentedFingerprint = normFp,
                    firstSeenEpochMs = existing.firstSeenEpochMs,
                )
            }
        }
    }

    suspend fun pinCertificate(
        logicalHost: String,
        logicalPort: Int,
        commonName: String,
        fingerprint: String,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): PinnedHostCertificate = withContext(ioDispatcher) {
        val key = normalizeHostKey(logicalHost, logicalPort)
        val normFp = normalizeFingerprint(fingerprint)
        val record = PinnedHostCertificate(
            hostKey = key,
            sha256Fingerprint = normFp,
            commonName = commonName,
            firstSeenEpochMs = nowEpochMs,
        )
        mutex.withLock {
            val pins = readPinsLocked().toMutableMap()
            pins[key] = record
            writePinsLocked(pins)
        }
        record
    }

    suspend fun clearPin(logicalHost: String, logicalPort: Int) = withContext(ioDispatcher) {
        val key = normalizeHostKey(logicalHost, logicalPort)
        mutex.withLock {
            val pins = readPinsLocked().toMutableMap()
            if (pins.remove(key) != null) {
                writePinsLocked(pins)
            }
        }
    }

    private fun readPinsLocked(): Map<String, PinnedHostCertificate> {
        if (!storeFile.exists() || storeFile.length() == 0L) {
            return emptyMap()
        }
        val plaintext = crypto.decrypt(storeFile.readBytes(), TOFU_AAD)
        DataInputStream(ByteArrayInputStream(plaintext)).use { input ->
            val version = input.readInt()
            check(version == FORMAT_VERSION_1) { "Unsupported TOFU store version: $version" }
            val count = input.readInt().coerceIn(0, 50_000)
            val map = LinkedHashMap<String, PinnedHostCertificate>(count)
            repeat(count) {
                val hostKey = input.readUTF()
                val fp = input.readUTF()
                val cn = input.readUTF()
                val seen = input.readLong()
                map[hostKey] = PinnedHostCertificate(hostKey, fp, cn, seen)
            }
            return map
        }
    }

    private fun writePinsLocked(pins: Map<String, PinnedHostCertificate>) {
        storeFile.parentFile?.mkdirs()
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { out ->
            out.writeInt(FORMAT_VERSION_1)
            out.writeInt(pins.size)
            for (pin in pins.values) {
                out.writeUTF(pin.hostKey)
                out.writeUTF(pin.sha256Fingerprint)
                out.writeUTF(pin.commonName)
                out.writeLong(pin.firstSeenEpochMs)
            }
        }
        val encrypted = crypto.encrypt(baos.toByteArray(), TOFU_AAD)
        val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
        tmp.writeBytes(encrypted)
        if (!tmp.renameTo(storeFile)) {
            storeFile.writeBytes(encrypted)
            tmp.delete()
        }
    }

    companion object {
        private const val FORMAT_VERSION_1 = 1
        private val TOFU_AAD = "cloudrdp.tofu.pins.v1".toByteArray(Charsets.UTF_8)

        fun normalizeHostKey(host: String, port: Int): String =
            "${host.trim().lowercase(Locale.US)}:$port"

        fun normalizeFingerprint(fingerprint: String): String =
            fingerprint.trim().uppercase(Locale.US)
    }
}
