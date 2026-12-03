# Mobile Cloud RDP Client (Android Native)

Lightweight, ultra-low-latency, touch-first Android RDP client tailored for controlling cloud Windows servers directly from a smartphone.

## Architecture & Modules

```text
/app                  -> Jetpack Compose UI (Server List, Settings, Session Screen, Floating Toolbar)
/rdp-native           -> CMake, FreeRDP 3.x integration, JNI bridge, AMediaCodec H.264 pipeline
/input-engine         -> Deterministic Gesture State Machine, Mouse Acceleration, Raw XT Scancode mapper
/security-net         -> Android Keystore AES/GCM vault, Biometric lock, TOFU cert pinning, SSH Tunneling
```

## Tech Stack & Guardrails
- **Platform:** Android Native (`minSdk = 26`, `targetSdk = 35`, primary ABI: `arm64-v8a`, 16KB page-aligned ELFs).
- **RDP Core:** FreeRDP 3.x (`libfreerdp3`, `libfreerdp-client3`, `libwinpr3`) + OpenSSL 3.5 + OpenH264 2.6 + NDK `AMediaCodec`.
- **Zero Main-Thread I/O/JNI:** All JNI calls and FreeRDP event loops execute strictly off the Android Main Thread.
- **Zero-Copy Video:** Hardware `AMediaCodec` rendering directly to `ANativeWindow` / OpenGL ES `GL_TEXTURE_EXTERNAL_OES`.
- **Zero-Trust Storage:** Credentials encrypted via Android Keystore (`AES/GCM/NoPadding`).

## Building Locally

1. Cross-compile native dependencies (`OpenSSL`, `OpenH264`, `FreeRDP 3.x`) for `arm64-v8a`:
   ```bash
   ./scripts/build-freerdp-android.sh
   ```
2. Run JVM unit tests and build the debug APK:
   ```bash
   ./gradlew testDebugUnitTest assembleDebug
   ```
   Output APK: `app/build/outputs/apk/debug/app-debug.apk`
