package com.cloudrdp.nativeengine

/**
 * FreeRDP pointer flags (`freerdp/input.h`).
 */
object RdpPointerFlags {
    const val MOVE: Int = 0x0800
    const val DOWN: Int = 0x8000
    const val BUTTON1_LEFT: Int = 0x1000
    const val BUTTON2_RIGHT: Int = 0x2000
    const val BUTTON3_MIDDLE: Int = 0x4000
    const val WHEEL: Int = 0x0200
    const val HWHEEL: Int = 0x0400
    const val WHEEL_NEGATIVE: Int = 0x0100

    /**
     * Encodes a signed RDP wheel rotation step (`-255 .. +255`) using 9-bit two's complement
     * per `MS-RDPBCGR 2.2.8.1.1.3.1.1.3` (`xf_client.c` convention).
     */
    fun encodeWheelFlags(horizontal: Boolean, deltaUnits: Int): Int {
        val axisFlag = if (horizontal) HWHEEL else WHEEL
        val clamped = deltaUnits.coerceIn(-255, 255)
        return if (clamped >= 0) {
            axisFlag or (clamped and 0x00FF)
        } else {
            val mag = (-clamped).coerceIn(1, 255)
            axisFlag or WHEEL_NEGATIVE or ((0x0100 - mag) and 0x00FF)
        }
    }
}

data class SessionHudStats(
    val fps: Int = 0,
    val rttMs: Int = 0,
    val droppedFrames: Int = 0,
)

/**
 * FreeRDP keyboard flags (`freerdp/input.h`).
 */
object RdpKeyFlags {
    const val EXTENDED: Int = 0x0100
    const val DOWN: Int = 0x4000
    const val RELEASE: Int = 0x8000
}

enum class VideoPipelineMode {
    SOFTWARE_FALLBACK,
    HARDWARE_H264_OES,
}

/**
 * Ephemeral in-memory RDP session configuration.
 * Passwords are held in a mutable [CharArray] and wiped immediately after native handoff.
 */
class RdpConnectionConfig(
    val host: String,
    val port: Int = 3389,
    val username: String,
    val password: CharArray,
    val domain: String = "",
    val desktopWidth: Int = 1280,
    val desktopHeight: Int = 720,
    val requireNla: Boolean = true,
    val allowLegacyTls: Boolean = false,
    val filesDirPath: String,
) {
    fun wipeSecrets() {
        password.fill('\u0000')
    }
}

data class RdpCertificateInfo(
    val host: String,
    val port: Int,
    val commonName: String,
    val subject: String,
    val issuer: String,
    val sha256Fingerprint: String,
    val isChanged: Boolean,
    val oldFingerprint: String?,
)

sealed interface RdpSessionState {
    data object Idle : RdpSessionState
    data class Connecting(val host: String, val port: Int) : RdpSessionState
    data class Connected(val desktopWidth: Int, val desktopHeight: Int) : RdpSessionState
    data class Disconnected(val reason: String, val errorCode: Int) : RdpSessionState
    data class Error(val message: String, val errorCode: Int) : RdpSessionState
}

/**
 * Callback contract invoked from the dedicated C++ `FreeRdpWorker` thread.
 */
interface NativeRdpSessionListener {
    fun onConnecting()
    fun onConnected(width: Int, height: Int)
    fun onDisconnected(reason: String, errorCode: Int)
    fun onError(message: String, errorCode: Int)
    fun onVideoModeChanged(hardwareH264: Boolean)
    fun onSoftwareFrameAvailable()
    fun onRemoteClipboardText(utf8Text: String)
    fun onVerifyCertificate(
        host: String,
        port: Int,
        commonName: String,
        subject: String,
        issuer: String,
        fingerprint: String,
        isChanged: Boolean,
        oldFingerprint: String?,
    ): Int
}
