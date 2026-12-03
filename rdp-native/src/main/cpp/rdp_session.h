#ifndef CLOUD_RDP_NATIVE_SESSION_H
#define CLOUD_RDP_NATIVE_SESSION_H

#include <android/native_window.h>
#include <jni.h>

#include <atomic>
#include <cstdint>
#include <deque>
#include <mutex>
#include <string>
#include <thread>

extern "C" {
#include <freerdp/client.h>
#include <freerdp/freerdp.h>
#include <winpr/synch.h>
}

namespace cloudrdp {

struct RdpSessionConfig {
    std::string host;
    uint16_t port = 3389;
    std::string username;
    std::string password;
    std::string domain;
    uint32_t desktop_width = 1280;
    uint32_t desktop_height = 720;
    bool require_nla = true;
    bool allow_legacy_tls = false;
    std::string files_dir;

    ~RdpSessionConfig();
};

class RdpSession {
public:
    RdpSession(JavaVM* vm, JNIEnv* env, jobject listener, RdpSessionConfig config);
    ~RdpSession();

    RdpSession(const RdpSession&) = delete;
    RdpSession& operator=(const RdpSession&) = delete;

    bool Start();
    void RequestDisconnect();
    void Shutdown();

    void AttachSurface(ANativeWindow* window);
    void DetachSurface();

    void EnqueueMouseEvent(uint16_t flags, uint16_t x, uint16_t y);
    void EnqueueKeyboardScancode(uint16_t flags, uint8_t scancode);
    void EnqueueUnicodeKey(uint16_t flags, uint16_t utf16_code);

    uint32_t GetRenderedFrames() const noexcept {
        return rendered_frames_.load(std::memory_order_relaxed);
    }

    // Internal FreeRDP C callbacks
    bool OnPreConnect(freerdp* instance);
    bool OnPostConnect(freerdp* instance);
    void OnPostDisconnect(freerdp* instance);
    bool OnBeginPaint(rdpContext* context);
    bool OnEndPaint(rdpContext* context);
    bool OnDesktopResize(rdpContext* context);
    DWORD OnVerifyCertificate(
        const char* host,
        uint16_t port,
        const char* common_name,
        const char* subject,
        const char* issuer,
        const char* fingerprint,
        bool is_changed,
        const char* old_fingerprint);

private:
    enum class InputType : uint8_t {
        MOUSE,
        SCANCODE,
        UNICODE_CHAR,
    };

    struct QueuedInputEvent {
        InputType type;
        uint16_t flags;
        uint16_t param1;
        uint16_t param2;
    };

    void WorkerThreadMain();
    bool RunEventLoop(freerdp* instance);
    bool DrainInputQueue(rdpContext* context);
    void BlitDirtyRegionToWindow(rdpGdi* gdi, int32_t x, int32_t y, int32_t w, int32_t h);

    void NotifyConnecting(JNIEnv* env);
    void NotifyConnected(JNIEnv* env, int32_t width, int32_t height);
    void NotifyDisconnected(JNIEnv* env, const std::string& reason, int32_t error_code);
    void NotifyError(JNIEnv* env, const std::string& message, int32_t error_code);

    JavaVM* vm_ = nullptr;
    jobject listener_global_ = nullptr;
    jmethodID mid_on_connecting_ = nullptr;
    jmethodID mid_on_connected_ = nullptr;
    jmethodID mid_on_disconnected_ = nullptr;
    jmethodID mid_on_error_ = nullptr;
    jmethodID mid_on_verify_cert_ = nullptr;

    RdpSessionConfig config_;
    rdpContext* rdp_context_ = nullptr;
    HANDLE wake_event_ = nullptr;

    std::mutex input_mutex_;
    std::deque<QueuedInputEvent> input_queue_;

    std::mutex surface_mutex_;
    ANativeWindow* native_window_ = nullptr;
    bool force_full_redraw_ = true;

    std::atomic<bool> started_{false};
    std::atomic<bool> stop_requested_{false};
    std::atomic<uint32_t> rendered_frames_{0};
    std::thread worker_thread_;
};

}  // namespace cloudrdp

#endif  // CLOUD_RDP_NATIVE_SESSION_H
