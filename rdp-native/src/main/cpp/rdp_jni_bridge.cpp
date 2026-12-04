#include <GLES2/gl2.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include <atomic>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <unordered_map>

#include "rdp_session.h"

extern "C" {
#include <freerdp/client.h>
#include <freerdp/freerdp.h>
#include <openssl/crypto.h>
#include <openssl/ssl.h>
#include <wels/codec_api.h>
#include <winpr/winpr.h>
}

namespace {

constexpr const char* kLogTag = "CloudRdpNative";

std::mutex g_vm_mutex;
JavaVM* g_java_vm = nullptr;

std::mutex g_sessions_mutex;
std::atomic<jlong> g_next_handle{1};
std::unordered_map<jlong, std::shared_ptr<cloudrdp::RdpSession>> g_sessions;

const char* SafeStr(const char* value) noexcept {
    return value != nullptr ? value : "unknown";
}

std::string JStringToStdString(JNIEnv* env, jstring jstr) {
    if (env == nullptr || jstr == nullptr) {
        return {};
    }
    const char* chars = env->GetStringUTFChars(jstr, nullptr);
    if (chars == nullptr) {
        return {};
    }
    std::string result(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return result;
}

std::string JCharArrayToUtf8(JNIEnv* env, jcharArray arr) {
    if (env == nullptr || arr == nullptr) {
        return {};
    }
    const jsize len = env->GetArrayLength(arr);
    if (len <= 0) {
        return {};
    }
    jchar* chars = env->GetCharArrayElements(arr, nullptr);
    if (chars == nullptr) {
        return {};
    }

    std::string utf8;
    utf8.reserve(static_cast<size_t>(len) * 3U);

    for (jsize i = 0; i < len; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800U && cp <= 0xDBFFU && (i + 1) < len) {
            const uint32_t low = chars[i + 1];
            if (low >= 0xDC00U && low <= 0xDFFFU) {
                cp = 0x10000U + (((cp - 0xD800U) << 10U) | (low - 0xDC00U));
                ++i;
            }
        }
        if (cp <= 0x7FU) {
            utf8.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7FFU) {
            utf8.push_back(static_cast<char>(0xC0U | (cp >> 6U)));
            utf8.push_back(static_cast<char>(0x80U | (cp & 0x3FU)));
        } else if (cp <= 0xFFFFU) {
            utf8.push_back(static_cast<char>(0xE0U | (cp >> 12U)));
            utf8.push_back(static_cast<char>(0x80U | ((cp >> 6U) & 0x3FU)));
            utf8.push_back(static_cast<char>(0x80U | (cp & 0x3FU)));
        } else {
            utf8.push_back(static_cast<char>(0xF0U | (cp >> 18U)));
            utf8.push_back(static_cast<char>(0x80U | ((cp >> 12U) & 0x3FU)));
            utf8.push_back(static_cast<char>(0x80U | ((cp >> 6U) & 0x3FU)));
            utf8.push_back(static_cast<char>(0x80U | (cp & 0x3FU)));
        }
    }

    env->ReleaseCharArrayElements(arr, chars, JNI_ABORT);
    return utf8;
}

std::shared_ptr<cloudrdp::RdpSession> LookupSession(jlong handle) {
    std::lock_guard<std::mutex> lock(g_sessions_mutex);
    auto it = g_sessions.find(handle);
    return it != g_sessions.end() ? it->second : nullptr;
}

}  // namespace

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    std::lock_guard<std::mutex> lock(g_vm_mutex);
    g_java_vm = vm;

    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }

    OPENSSL_init_ssl(0, nullptr);
    OpenH264Version h264_ver = WelsGetCodecVersion();
    const bool client_linked = (&freerdp_client_context_new != nullptr);

    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "JNI_OnLoad ready: FreeRDP=%s WinPR=%s OpenSSL=%s OpenH264=%u.%u.%u clientLinked=%d",
        SafeStr(freerdp_get_version_string()),
        SafeStr(winpr_get_version_string()),
        SafeStr(OpenSSL_version(OPENSSL_VERSION)),
        h264_ver.uMajor,
        h264_ver.uMinor,
        h264_ver.uRevision,
        client_linked ? 1 : 0);

    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeGetFreeRdpVersion(
    JNIEnv* env,
    jobject /*thiz*/) {
    return cloudrdp::NewJStringFromUtf8(env, SafeStr(freerdp_get_version_string()));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeGetBuildConfigSummary(
    JNIEnv* env,
    jobject /*thiz*/) {
    OpenH264Version h264_ver = WelsGetCodecVersion();
    std::ostringstream oss;
    oss << "FreeRDP=" << SafeStr(freerdp_get_version_string())
        << " | WinPR=" << SafeStr(winpr_get_version_string())
        << " | OpenSSL=" << SafeStr(OpenSSL_version(OPENSSL_VERSION))
        << " | OpenH264=" << h264_ver.uMajor << "." << h264_ver.uMinor << "." << h264_ver.uRevision
        << "\n"
        << SafeStr(freerdp_get_build_config());
    const std::string summary = oss.str();
    return cloudrdp::NewJStringFromUtf8(env, summary.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeInitEnvironment(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring files_dir) {
    cloudrdp::EnsureHomeInitializedOnce(JStringToStdString(env, files_dir));
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeStartSession(
    JNIEnv* env,
    jobject /*thiz*/,
    jobject listener,
    jstring host,
    jint port,
    jstring username,
    jcharArray password_chars,
    jstring domain,
    jint desktop_width,
    jint desktop_height,
    jboolean require_nla,
    jboolean allow_legacy_tls,
    jstring files_dir) {
    JavaVM* vm = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_vm_mutex);
        vm = g_java_vm;
    }
    if (vm == nullptr) {
        return 0;
    }

    cloudrdp::RdpSessionConfig cfg;
    cfg.host = JStringToStdString(env, host);
    cfg.port = static_cast<uint16_t>(port > 0 && port <= 65535 ? port : 3389);
    cfg.username = JStringToStdString(env, username);
    cfg.password = JCharArrayToUtf8(env, password_chars);
    cfg.domain = JStringToStdString(env, domain);
    cfg.desktop_width = static_cast<uint32_t>(desktop_width > 0 ? desktop_width : 1280);
    cfg.desktop_height = static_cast<uint32_t>(desktop_height > 0 ? desktop_height : 720);
    cfg.require_nla = (require_nla == JNI_TRUE);
    cfg.allow_legacy_tls = (allow_legacy_tls == JNI_TRUE);
    cfg.files_dir = JStringToStdString(env, files_dir);

    auto session = std::make_shared<cloudrdp::RdpSession>(vm, env, listener, std::move(cfg));
    if (!session->Start()) {
        return 0;
    }

    const jlong handle = g_next_handle.fetch_add(1, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lock(g_sessions_mutex);
        g_sessions.emplace(handle, std::move(session));
    }
    return handle;
}

extern "C" JNIEXPORT void JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeRequestDisconnect(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle) {
    if (auto session = LookupSession(handle)) {
        session->RequestDisconnect();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeDestroySession(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle) {
    std::shared_ptr<cloudrdp::RdpSession> removed;
    {
        std::lock_guard<std::mutex> lock(g_sessions_mutex);
        auto it = g_sessions.find(handle);
        if (it != g_sessions.end()) {
            removed = std::move(it->second);
            g_sessions.erase(it);
        }
    }
    if (removed != nullptr) {
        removed->Shutdown();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeAttachCodecSurface(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jobject codec_surface) {
    auto session = LookupSession(handle);
    if (session == nullptr) {
        return;
    }
    if (codec_surface == nullptr) {
        session->DetachCodecSurface();
        return;
    }
    ANativeWindow* window = ANativeWindow_fromSurface(env, codec_surface);
    if (window != nullptr) {
        session->AttachCodecSurface(window);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeDetachCodecSurface(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle) {
    if (auto session = LookupSession(handle)) {
        session->DetachCodecSurface();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeAttachSurface(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jobject surface) {
    auto session = LookupSession(handle);
    if (session == nullptr) {
        return;
    }
    if (surface == nullptr) {
        session->DetachSurface();
        return;
    }
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (window != nullptr) {
        session->AttachSurface(window);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeDetachSurface(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle) {
    if (auto session = LookupSession(handle)) {
        session->DetachSurface();
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeUploadSoftwareFrameToGl(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint tex_id) {
    if (auto session = LookupSession(handle)) {
        int32_t w = 0;
        int32_t h = 0;
        return session->UploadSoftwareFrameToGlTexture(static_cast<GLuint>(tex_id), &w, &h)
                   ? JNI_TRUE
                   : JNI_FALSE;
    }
    return JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeSendMouseEvent(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint flags,
    jint x,
    jint y) {
    if (auto session = LookupSession(handle)) {
        session->EnqueueMouseEvent(
            static_cast<uint16_t>(flags & 0xFFFF),
            static_cast<uint16_t>(x & 0xFFFF),
            static_cast<uint16_t>(y & 0xFFFF));
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeSendKeyScancode(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint flags,
    jint scancode) {
    if (auto session = LookupSession(handle)) {
        session->EnqueueKeyboardScancode(
            static_cast<uint16_t>(flags & 0xFFFF),
            static_cast<uint8_t>(scancode & 0xFF));
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeSendUnicodeKey(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint flags,
    jint utf16_code) {
    if (auto session = LookupSession(handle)) {
        session->EnqueueUnicodeKey(
            static_cast<uint16_t>(flags & 0xFFFF),
            static_cast<uint16_t>(utf16_code & 0xFFFF));
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeRequestDisplayResize(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint width,
    jint height) {
    if (auto session = LookupSession(handle)) {
        session->EnqueueDisplayResize(
            static_cast<uint32_t>(width > 0 ? width : 1280),
            static_cast<uint32_t>(height > 0 ? height : 720));
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativePushClipboardUtf8(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jstring utf8_text) {
    if (auto session = LookupSession(handle)) {
        session->EnqueueClientClipboardText(JStringToStdString(env, utf8_text));
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeSetClipboardSyncEnabled(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jboolean enabled) {
    if (auto session = LookupSession(handle)) {
        session->SetClipboardSyncEnabled(enabled == JNI_TRUE);
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeGetRenderedFrames(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle) {
    if (auto session = LookupSession(handle)) {
        return static_cast<jint>(session->GetRenderedFrames());
    }
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeGetDroppedFrames(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle) {
    if (auto session = LookupSession(handle)) {
        return static_cast<jint>(session->GetDroppedFrames());
    }
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_cloudrdp_nativeengine_FreeRdpBridge_nativeGetSessionRttMs(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle) {
    if (auto session = LookupSession(handle)) {
        return static_cast<jint>(session->GetCurrentRttMs());
    }
    return 0;
}
