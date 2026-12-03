#include <jni.h>
#include <android/log.h>

#include <mutex>
#include <sstream>
#include <string>

extern "C" {
#include <freerdp/client.h>
#include <freerdp/freerdp.h>
#include <winpr/winpr.h>
#include <openssl/crypto.h>
#include <openssl/ssl.h>
#include <wels/codec_api.h>
}

namespace {

constexpr const char* kLogTag = "CloudRdpNative";

std::mutex g_vm_mutex;
JavaVM* g_java_vm = nullptr;

const char* SafeStr(const char* value) noexcept {
    return value != nullptr ? value : "unknown";
}

}  // namespace

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    std::lock_guard<std::mutex> lock(g_vm_mutex);
    g_java_vm = vm;

    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }

    // Ensure SSL & OpenH264 & FreeRDP-client symbols are bound cleanly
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
    return env->NewStringUTF(SafeStr(freerdp_get_version_string()));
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
    return env->NewStringUTF(summary.c_str());
}
