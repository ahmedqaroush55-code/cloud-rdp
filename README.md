# Mobile Cloud RDP Client (Android Native)

Lightweight, ultra-low-latency, touch-first Android RDP client tailored for controlling cloud Windows servers directly from a smartphone.

## Modular Architecture

```text
/app                  -> Jetpack Compose UI (Vault Server List, SSH Profile Editor, Session Overlay, Draggable Scancode Toolbar, HUD)
/rdp-native           -> CMake, FreeRDP 3.34.1 NDK integration, JNI bridge, Zero-Copy AMediaCodec H.264 -> OpenGL OES, DISP, CLIPRDR
/input-engine         -> Pure Kotlin Gesture State Machine, Quadratic Mouse Acceleration, GPU Zoom/Pan Matrix, Sticky Raw XT Scancodes
/security-net         -> Android Keystore AES-256-GCM Vault, BiometricPrompt lock, TOFU SHA-256 Cert Pinning, sshj Tunneling, Auto-Reconnect
```

## Key Capabilities & Strict Guardrails
- **Target Platform:** Android Native (`minSdk = 26`, `targetSdk = 35`, `arm64-v8a`, 16KB ELF page alignment).
- **Zero-Copy Hardware Video:** `MS-RDPEGFX` (`AVC420` / `AVC444`) piped straight to NDK `AMediaCodec` (`video/avc`) rendering onto an OpenGL ES `GL_TEXTURE_EXTERNAL_OES` `SurfaceTexture`, with automatic `GL_TEXTURE_2D` fallback for RemoteFX / Software GDI and a 2-frame cellular stale-drop policy.
- **Dynamic Channels:** `DISP` auto-resize (`300ms` debounce, multiple-of-2 alignment) on screen rotation / IME toggle, and bidirectional `CLIPRDR` UTF-8 sync with a 1-tap privacy pause toggle.
- **Precision Input State Machine:** Trackpad (`1:1` sub-pixel remainder accumulators + `3.5x` quadratic flick curve) & Direct Touch (`inverseZoomMatrix`), `1.0x..4.0x` GPU pinch-zoom, double-tap hold drag-and-drop, 2-finger smooth scroll, 3-finger keyboard toggle, optional Magnifier Loupe, and `OFF -> ARMED -> LOCKED` sticky raw XT scancode modifiers.
- **Zero-Trust Security:** `AES/GCM/NoPadding` encrypted vault via `AndroidKeyStore`, optional `BiometricPrompt` gate, `TOFU` SHA-256 certificate pinning with immediate MITM abort, built-in `sshj` port forwarding (`127.0.0.1:<ephemeral> -> remote:3389`), and `ConnectivityManager` silent exponential-backoff reconnect (`1s, 2s, 4s`, max 3 retries).

## Reproducible Local Build

```bash
# 1. Cross-compile OpenSSL 3.5.9 + OpenH264 2.6.0 + FreeRDP 3.34.1 for arm64-v8a (cached)
./scripts/build-freerdp-android.sh

# 2. Run all JVM unit tests and build the debug APK
./gradlew testDebugUnitTest assembleDebug
```

Output APK: `app/build/outputs/apk/debug/app-debug.apk`
