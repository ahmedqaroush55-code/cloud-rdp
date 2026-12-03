#include "rdp_session.h"

#include <android/log.h>
#include <pthread.h>
#include <stdlib.h>

#include <algorithm>
#include <cstring>

extern "C" {
#include <freerdp/channels/channels.h>
#include <freerdp/client/channels.h>
#include <freerdp/codec/color.h>
#include <freerdp/error.h>
#include <freerdp/gdi/gdi.h>
#include <freerdp/input.h>
#include <freerdp/settings.h>
#include <openssl/crypto.h>
}

namespace cloudrdp {

namespace {

constexpr const char* kTag = "CloudRdpSession";

struct CloudRdpClientContext {
    rdpClientContext common;
    RdpSession* session;
};

RdpSession* GetSession(rdpContext* context) noexcept {
    if (context == nullptr) {
        return nullptr;
    }
    return reinterpret_cast<CloudRdpClientContext*>(context)->session;
}

RdpSession* GetSession(freerdp* instance) noexcept {
    if (instance == nullptr) {
        return nullptr;
    }
    return GetSession(instance->context);
}

uint32_t AlignEvenDimension(uint32_t value, uint32_t min_val, uint32_t max_val) noexcept {
    const uint32_t clamped = std::clamp(value, min_val, max_val);
    return (clamped & ~1U);
}

extern "C" BOOL CallbackClientNew(freerdp* instance, rdpContext* context) {
    if (instance == nullptr || context == nullptr) {
        return FALSE;
    }
    instance->PreConnect = [](freerdp* inst) -> BOOL {
        auto* s = GetSession(inst);
        return (s != nullptr && s->OnPreConnect(inst)) ? TRUE : FALSE;
    };
    instance->PostConnect = [](freerdp* inst) -> BOOL {
        auto* s = GetSession(inst);
        return (s != nullptr && s->OnPostConnect(inst)) ? TRUE : FALSE;
    };
    instance->PostDisconnect = [](freerdp* inst) {
        auto* s = GetSession(inst);
        if (s != nullptr) {
            s->OnPostDisconnect(inst);
        }
    };
    instance->VerifyCertificateEx = [](freerdp* inst,
                                       const char* host,
                                       UINT16 port,
                                       const char* common_name,
                                       const char* subject,
                                       const char* issuer,
                                       const char* fingerprint,
                                       DWORD /*flags*/) -> DWORD {
        auto* s = GetSession(inst);
        if (s == nullptr) {
            return 0;
        }
        return s->OnVerifyCertificate(
            host, port, common_name, subject, issuer, fingerprint, false, nullptr);
    };
    instance->VerifyChangedCertificateEx = [](freerdp* inst,
                                              const char* host,
                                              UINT16 port,
                                              const char* common_name,
                                              const char* subject,
                                              const char* issuer,
                                              const char* new_fingerprint,
                                              const char* /*old_subject*/,
                                              const char* /*old_issuer*/,
                                              const char* old_fingerprint,
                                              DWORD /*flags*/) -> DWORD {
        auto* s = GetSession(inst);
        if (s == nullptr) {
            return 0;
        }
        return s->OnVerifyCertificate(
            host, port, common_name, subject, issuer, new_fingerprint, true, old_fingerprint);
    };
    return TRUE;
}

extern "C" void CallbackClientFree(freerdp* /*instance*/, rdpContext* /*context*/) {}

extern "C" BOOL CallbackBeginPaint(rdpContext* context) {
    auto* s = GetSession(context);
    return (s != nullptr && s->OnBeginPaint(context)) ? TRUE : FALSE;
}

extern "C" BOOL CallbackEndPaint(rdpContext* context) {
    auto* s = GetSession(context);
    return (s != nullptr && s->OnEndPaint(context)) ? TRUE : FALSE;
}

extern "C" BOOL CallbackDesktopResize(rdpContext* context) {
    auto* s = GetSession(context);
    return (s != nullptr && s->OnDesktopResize(context)) ? TRUE : FALSE;
}

class ScopedThreadJniEnv {
public:
    explicit ScopedThreadJniEnv(JavaVM* vm) : vm_(vm) {
        if (vm_ == nullptr) {
            return;
        }
        const jint status = vm_->GetEnv(reinterpret_cast<void**>(&env_), JNI_VERSION_1_6);
        if (status == JNI_EDETACHED) {
            JavaVMAttachArgs args{JNI_VERSION_1_6, const_cast<char*>("FreeRdpWorker"), nullptr};
            if (vm_->AttachCurrentThread(&env_, &args) == JNI_OK) {
                attached_here_ = true;
            }
        }
    }

    ~ScopedThreadJniEnv() {
        if (attached_here_ && vm_ != nullptr) {
            vm_->DetachCurrentThread();
        }
    }

    JNIEnv* env() const noexcept { return env_; }

private:
    JavaVM* vm_ = nullptr;
    JNIEnv* env_ = nullptr;
    bool attached_here_ = false;
};

void ClearPendingException(JNIEnv* env) {
    if (env != nullptr && env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
}

}  // namespace

RdpSessionConfig::~RdpSessionConfig() {
    if (!password.empty()) {
        OPENSSL_cleanse(password.data(), password.size());
    }
}

RdpSession::RdpSession(JavaVM* vm, JNIEnv* env, jobject listener, RdpSessionConfig config)
    : vm_(vm), config_(std::move(config)) {
    config_.desktop_width = AlignEvenDimension(config_.desktop_width, 320U, 4096U);
    config_.desktop_height = AlignEvenDimension(config_.desktop_height, 240U, 4096U);

    if (env != nullptr && listener != nullptr) {
        listener_global_ = env->NewGlobalRef(listener);
        jclass cls = env->GetObjectClass(listener);
        if (cls != nullptr) {
            mid_on_connecting_ = env->GetMethodID(cls, "onConnecting", "()V");
            mid_on_connected_ = env->GetMethodID(cls, "onConnected", "(II)V");
            mid_on_disconnected_ =
                env->GetMethodID(cls, "onDisconnected", "(Ljava/lang/String;I)V");
            mid_on_error_ = env->GetMethodID(cls, "onError", "(Ljava/lang/String;I)V");
            mid_on_verify_cert_ = env->GetMethodID(
                cls,
                "onVerifyCertificate",
                "(Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;ZLjava/lang/String;)I");
            env->DeleteLocalRef(cls);
        }
        ClearPendingException(env);
    }

    if (!config_.files_dir.empty()) {
        setenv("HOME", config_.files_dir.c_str(), 1);
    }

    wake_event_ = CreateEvent(nullptr, TRUE, FALSE, nullptr);
}

RdpSession::~RdpSession() {
    Shutdown();

    if (wake_event_ != nullptr) {
        CloseHandle(wake_event_);
        wake_event_ = nullptr;
    }

    if (listener_global_ != nullptr && vm_ != nullptr) {
        ScopedThreadJniEnv scoped_env(vm_);
        if (scoped_env.env() != nullptr) {
            scoped_env.env()->DeleteGlobalRef(listener_global_);
        }
        listener_global_ = nullptr;
    }
}

bool RdpSession::Start() {
    bool expected = false;
    if (!started_.compare_exchange_strong(expected, true)) {
        return false;
    }

    RDP_CLIENT_ENTRY_POINTS entry_points{};
    entry_points.Version = RDP_CLIENT_INTERFACE_VERSION;
    entry_points.Size = sizeof(RDP_CLIENT_ENTRY_POINTS_V1);
    entry_points.ContextSize = sizeof(CloudRdpClientContext);
    entry_points.ClientNew = CallbackClientNew;
    entry_points.ClientFree = CallbackClientFree;

    rdp_context_ = freerdp_client_context_new(&entry_points);
    if (rdp_context_ == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "freerdp_client_context_new failed");
        return false;
    }

    reinterpret_cast<CloudRdpClientContext*>(rdp_context_)->session = this;

    worker_thread_ = std::thread(&RdpSession::WorkerThreadMain, this);
    return true;
}

void RdpSession::RequestDisconnect() {
    stop_requested_.store(true, std::memory_order_release);
    if (rdp_context_ != nullptr) {
        freerdp_abort_connect_context(rdp_context_);
    }
    if (wake_event_ != nullptr) {
        SetEvent(wake_event_);
    }
}

void RdpSession::Shutdown() {
    RequestDisconnect();
    if (worker_thread_.joinable()) {
        worker_thread_.join();
    }
    DetachSurface();
    if (rdp_context_ != nullptr) {
        freerdp_client_context_free(rdp_context_);
        rdp_context_ = nullptr;
    }
}

void RdpSession::AttachSurface(ANativeWindow* window) {
    std::lock_guard<std::mutex> lock(surface_mutex_);
    if (native_window_ == window) {
        return;
    }
    if (native_window_ != nullptr) {
        ANativeWindow_release(native_window_);
    }
    native_window_ = window;
    force_full_redraw_ = true;

    if (native_window_ != nullptr) {
        uint32_t width = config_.desktop_width;
        uint32_t height = config_.desktop_height;
        if (rdp_context_ != nullptr && rdp_context_->gdi != nullptr) {
            width = static_cast<uint32_t>(rdp_context_->gdi->width);
            height = static_cast<uint32_t>(rdp_context_->gdi->height);
        }
        ANativeWindow_setBuffersGeometry(
            native_window_,
            static_cast<int32_t>(width),
            static_cast<int32_t>(height),
            WINDOW_FORMAT_RGBA_8888);
    }

    if (wake_event_ != nullptr) {
        SetEvent(wake_event_);
    }
}

void RdpSession::DetachSurface() {
    std::lock_guard<std::mutex> lock(surface_mutex_);
    if (native_window_ != nullptr) {
        ANativeWindow_release(native_window_);
        native_window_ = nullptr;
    }
}

void RdpSession::EnqueueMouseEvent(uint16_t flags, uint16_t x, uint16_t y) {
    if (stop_requested_.load(std::memory_order_acquire)) {
        return;
    }
    {
        std::lock_guard<std::mutex> lock(input_mutex_);
        // Coalesce consecutive pure mouse move events to prevent cellular queue buildup
        if (flags == PTR_FLAGS_MOVE && !input_queue_.empty()) {
            auto& tail = input_queue_.back();
            if (tail.type == InputType::MOUSE && tail.flags == PTR_FLAGS_MOVE) {
                tail.param1 = x;
                tail.param2 = y;
                return;
            }
        }
        input_queue_.push_back(QueuedInputEvent{InputType::MOUSE, flags, x, y});
    }
    if (wake_event_ != nullptr) {
        SetEvent(wake_event_);
    }
}

void RdpSession::EnqueueKeyboardScancode(uint16_t flags, uint8_t scancode) {
    if (stop_requested_.load(std::memory_order_acquire)) {
        return;
    }
    {
        std::lock_guard<std::mutex> lock(input_mutex_);
        input_queue_.push_back(QueuedInputEvent{InputType::SCANCODE, flags, scancode, 0});
    }
    if (wake_event_ != nullptr) {
        SetEvent(wake_event_);
    }
}

void RdpSession::EnqueueUnicodeKey(uint16_t flags, uint16_t utf16_code) {
    if (stop_requested_.load(std::memory_order_acquire)) {
        return;
    }
    {
        std::lock_guard<std::mutex> lock(input_mutex_);
        input_queue_.push_back(QueuedInputEvent{InputType::UNICODE_CHAR, flags, utf16_code, 0});
    }
    if (wake_event_ != nullptr) {
        SetEvent(wake_event_);
    }
}

bool RdpSession::OnPreConnect(freerdp* instance) {
    rdpSettings* settings = instance->context->settings;
    if (settings == nullptr) {
        return false;
    }

    if (!freerdp_settings_set_string(settings, FreeRDP_ServerHostname, config_.host.c_str())) {
        return false;
    }
    if (!freerdp_settings_set_uint32(settings, FreeRDP_ServerPort, config_.port)) {
        return false;
    }
    if (!config_.username.empty() &&
        !freerdp_settings_set_string(settings, FreeRDP_Username, config_.username.c_str())) {
        return false;
    }
    if (!config_.password.empty() &&
        !freerdp_settings_set_string(settings, FreeRDP_Password, config_.password.c_str())) {
        return false;
    }
    if (!config_.domain.empty() &&
        !freerdp_settings_set_string(settings, FreeRDP_Domain, config_.domain.c_str())) {
        return false;
    }

    // Wipe plaintext copy from our config struct once copied into FreeRDP's internal settings
    if (!config_.password.empty()) {
        OPENSSL_cleanse(config_.password.data(), config_.password.size());
        config_.password.clear();
    }

    freerdp_settings_set_uint32(settings, FreeRDP_DesktopWidth, config_.desktop_width);
    freerdp_settings_set_uint32(settings, FreeRDP_DesktopHeight, config_.desktop_height);
    freerdp_settings_set_uint32(settings, FreeRDP_ColorDepth, 32);

    // Strict NLA / TLS security policy (never allow classic RC4 RDP security)
    freerdp_settings_set_bool(settings, FreeRDP_NlaSecurity, config_.require_nla ? TRUE : FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_TlsSecurity, config_.allow_legacy_tls ? TRUE : FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_RdpSecurity, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_ExtSecurity, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_IgnoreCertificate, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_AutoAcceptCertificate, FALSE);

    // Phase 2 Software / RemoteFX / NSCodec pipeline onto ANativeWindow
    freerdp_settings_set_bool(settings, FreeRDP_SoftwareGdi, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_RemoteFxCodec, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_NSCodec, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_FastPathOutput, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_FastPathInput, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_FrameMarkerCommandEnabled, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_SurfaceFrameMarkerEnabled, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_BitmapCacheEnabled, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_CompressionEnabled, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_UnicodeInput, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_SupportGraphicsPipeline, FALSE);

    PubSub_SubscribeChannelConnected(
        instance->context->pubSub, freerdp_client_OnChannelConnectedEventHandler);
    PubSub_SubscribeChannelDisconnected(
        instance->context->pubSub, freerdp_client_OnChannelDisconnectedEventHandler);

    return true;
}

bool RdpSession::OnPostConnect(freerdp* instance) {
    // PIXEL_FORMAT_RGBX32 matches Android's little-endian WINDOW_FORMAT_RGBA_8888 byte layout
    if (!gdi_init(instance, PIXEL_FORMAT_RGBX32)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "gdi_init(PIXEL_FORMAT_RGBX32) failed");
        return false;
    }

    rdpUpdate* update = instance->context->update;
    if (update == nullptr) {
        return false;
    }

    update->BeginPaint = CallbackBeginPaint;
    update->EndPaint = CallbackEndPaint;
    update->DesktopResize = CallbackDesktopResize;

    const uint32_t width =
        freerdp_settings_get_uint32(instance->context->settings, FreeRDP_DesktopWidth);
    const uint32_t height =
        freerdp_settings_get_uint32(instance->context->settings, FreeRDP_DesktopHeight);

    {
        std::lock_guard<std::mutex> lock(surface_mutex_);
        if (native_window_ != nullptr) {
            ANativeWindow_setBuffersGeometry(
                native_window_,
                static_cast<int32_t>(width),
                static_cast<int32_t>(height),
                WINDOW_FORMAT_RGBA_8888);
            force_full_redraw_ = true;
        }
    }

    ScopedThreadJniEnv scoped_env(vm_);
    NotifyConnected(scoped_env.env(), static_cast<int32_t>(width), static_cast<int32_t>(height));
    return true;
}

void RdpSession::OnPostDisconnect(freerdp* instance) {
    if (instance != nullptr) {
        if (instance->context != nullptr && instance->context->pubSub != nullptr) {
            PubSub_UnsubscribeChannelConnected(
                instance->context->pubSub, freerdp_client_OnChannelConnectedEventHandler);
            PubSub_UnsubscribeChannelDisconnected(
                instance->context->pubSub, freerdp_client_OnChannelDisconnectedEventHandler);
        }
        gdi_free(instance);
    }
}

bool RdpSession::OnBeginPaint(rdpContext* /*context*/) {
    return true;
}

bool RdpSession::OnEndPaint(rdpContext* context) {
    if (context == nullptr || context->gdi == nullptr || context->gdi->primary == nullptr ||
        context->gdi->primary->hdc == nullptr || context->gdi->primary->hdc->hwnd == nullptr) {
        return false;
    }

    rdpGdi* gdi = context->gdi;
    HGDI_WND hwnd = gdi->primary->hdc->hwnd;

    if (hwnd->ninvalid < 1 || hwnd->cinvalid == nullptr) {
        return true;
    }

    int32_t x1 = hwnd->cinvalid[0].x;
    int32_t y1 = hwnd->cinvalid[0].y;
    int32_t x2 = hwnd->cinvalid[0].x + hwnd->cinvalid[0].w;
    int32_t y2 = hwnd->cinvalid[0].y + hwnd->cinvalid[0].h;

    for (int32_t i = 1; i < hwnd->ninvalid; ++i) {
        x1 = std::min(x1, hwnd->cinvalid[i].x);
        y1 = std::min(y1, hwnd->cinvalid[i].y);
        x2 = std::max(x2, hwnd->cinvalid[i].x + hwnd->cinvalid[i].w);
        y2 = std::max(y2, hwnd->cinvalid[i].y + hwnd->cinvalid[i].h);
    }

    hwnd->invalid->null = TRUE;
    hwnd->ninvalid = 0;

    BlitDirtyRegionToWindow(gdi, x1, y1, x2 - x1, y2 - y1);
    return true;
}

void RdpSession::BlitDirtyRegionToWindow(
    rdpGdi* gdi,
    int32_t x,
    int32_t y,
    int32_t w,
    int32_t h) {
    if (gdi == nullptr || gdi->primary_buffer == nullptr || w <= 0 || h <= 0) {
        return;
    }

    std::lock_guard<std::mutex> lock(surface_mutex_);
    if (native_window_ == nullptr) {
        return;
    }

    ARect dirty{};
    if (force_full_redraw_) {
        dirty = ARect{0, 0, gdi->width, gdi->height};
    } else {
        dirty = ARect{x, y, x + w, y + h};
    }

    ANativeWindow_Buffer out_buffer{};
    if (ANativeWindow_lock(native_window_, &out_buffer, &dirty) != 0) {
        return;
    }

    const int32_t max_w = std::min(gdi->width, out_buffer.width);
    const int32_t max_h = std::min(gdi->height, out_buffer.height);

    const int32_t left = std::clamp(dirty.left, 0, max_w);
    const int32_t top = std::clamp(dirty.top, 0, max_h);
    const int32_t right = std::clamp(dirty.right, left, max_w);
    const int32_t bottom = std::clamp(dirty.bottom, top, max_h);
    const int32_t copy_w = right - left;
    const int32_t copy_h = bottom - top;

    if (copy_w > 0 && copy_h > 0 && out_buffer.bits != nullptr) {
        freerdp_image_copy(
            static_cast<BYTE*>(out_buffer.bits),
            PIXEL_FORMAT_RGBX32,
            static_cast<size_t>(out_buffer.stride) * 4ULL,
            static_cast<uint32_t>(left),
            static_cast<uint32_t>(top),
            static_cast<uint32_t>(copy_w),
            static_cast<uint32_t>(copy_h),
            gdi->primary_buffer,
            gdi->dstFormat,
            gdi->stride,
            static_cast<uint32_t>(left),
            static_cast<uint32_t>(top),
            &gdi->palette,
            FREERDP_FLIP_NONE);
    }

    ANativeWindow_unlockAndPost(native_window_);
    force_full_redraw_ = false;
    rendered_frames_.fetch_add(1, std::memory_order_relaxed);
}

bool RdpSession::OnDesktopResize(rdpContext* context) {
    if (context == nullptr || context->settings == nullptr || context->gdi == nullptr) {
        return false;
    }
    const uint32_t width = freerdp_settings_get_uint32(context->settings, FreeRDP_DesktopWidth);
    const uint32_t height = freerdp_settings_get_uint32(context->settings, FreeRDP_DesktopHeight);

    if (!gdi_resize(context->gdi, width, height)) {
        return false;
    }

    {
        std::lock_guard<std::mutex> lock(surface_mutex_);
        if (native_window_ != nullptr) {
            ANativeWindow_setBuffersGeometry(
                native_window_,
                static_cast<int32_t>(width),
                static_cast<int32_t>(height),
                WINDOW_FORMAT_RGBA_8888);
            force_full_redraw_ = true;
        }
    }

    ScopedThreadJniEnv scoped_env(vm_);
    NotifyConnected(scoped_env.env(), static_cast<int32_t>(width), static_cast<int32_t>(height));
    return true;
}

DWORD RdpSession::OnVerifyCertificate(
    const char* host,
    uint16_t port,
    const char* common_name,
    const char* subject,
    const char* issuer,
    const char* fingerprint,
    bool is_changed,
    const char* old_fingerprint) {
    ScopedThreadJniEnv scoped_env(vm_);
    JNIEnv* env = scoped_env.env();
    if (env == nullptr || listener_global_ == nullptr || mid_on_verify_cert_ == nullptr) {
        return 0;
    }

    jstring j_host = env->NewStringUTF(host ? host : "");
    jstring j_cn = env->NewStringUTF(common_name ? common_name : "");
    jstring j_subj = env->NewStringUTF(subject ? subject : "");
    jstring j_issuer = env->NewStringUTF(issuer ? issuer : "");
    jstring j_fp = env->NewStringUTF(fingerprint ? fingerprint : "");
    jstring j_old_fp = old_fingerprint ? env->NewStringUTF(old_fingerprint) : nullptr;

    const jint decision = env->CallIntMethod(
        listener_global_,
        mid_on_verify_cert_,
        j_host,
        static_cast<jint>(port),
        j_cn,
        j_subj,
        j_issuer,
        j_fp,
        is_changed ? JNI_TRUE : JNI_FALSE,
        j_old_fp);

    ClearPendingException(env);

    env->DeleteLocalRef(j_host);
    env->DeleteLocalRef(j_cn);
    env->DeleteLocalRef(j_subj);
    env->DeleteLocalRef(j_issuer);
    env->DeleteLocalRef(j_fp);
    if (j_old_fp != nullptr) {
        env->DeleteLocalRef(j_old_fp);
    }

    // Return 2 (accept for session) so our Kotlin TOFU/Keystore layer retains full control
    return decision > 0 ? 2U : 0U;
}

bool RdpSession::DrainInputQueue(rdpContext* context) {
    if (context == nullptr || context->input == nullptr) {
        return true;
    }

    std::deque<QueuedInputEvent> local_batch;
    {
        std::lock_guard<std::mutex> lock(input_mutex_);
        local_batch.swap(input_queue_);
    }

    for (const auto& ev : local_batch) {
        BOOL ok = TRUE;
        switch (ev.type) {
            case InputType::MOUSE:
                ok = freerdp_input_send_mouse_event(context->input, ev.flags, ev.param1, ev.param2);
                break;
            case InputType::SCANCODE:
                ok = freerdp_input_send_keyboard_event(
                    context->input, ev.flags, static_cast<UINT8>(ev.param1 & 0xFFU));
                break;
            case InputType::UNICODE_CHAR:
                ok = freerdp_input_send_unicode_keyboard_event(
                    context->input, ev.flags, ev.param1);
                break;
        }
        if (!ok) {
            return false;
        }
    }
    return true;
}

bool RdpSession::RunEventLoop(freerdp* instance) {
    rdpContext* context = instance->context;
    HANDLE handles[MAXIMUM_WAIT_OBJECTS]{};

    while (!stop_requested_.load(std::memory_order_acquire) &&
           !freerdp_shall_disconnect_context(context)) {
        // Repaint full frame if a surface was newly attached while session was already live
        if (context->gdi != nullptr) {
            bool needs_repaint = false;
            {
                std::lock_guard<std::mutex> lock(surface_mutex_);
                needs_repaint = (native_window_ != nullptr && force_full_redraw_);
            }
            if (needs_repaint) {
                BlitDirtyRegionToWindow(
                    context->gdi, 0, 0, context->gdi->width, context->gdi->height);
            }
        }

        DWORD count = 0;
        if (wake_event_ != nullptr) {
            handles[count++] = wake_event_;
        }

        const DWORD rdp_handles =
            freerdp_get_event_handles(context, &handles[count], MAXIMUM_WAIT_OBJECTS - count);
        if (rdp_handles == 0) {
            __android_log_print(ANDROID_LOG_ERROR, kTag, "freerdp_get_event_handles returned 0");
            return false;
        }
        count += rdp_handles;

        const DWORD wait_rc = WaitForMultipleObjects(count, handles, FALSE, 250);
        if (wait_rc == WAIT_FAILED) {
            __android_log_print(ANDROID_LOG_ERROR, kTag, "WaitForMultipleObjects failed");
            return false;
        }

        if (stop_requested_.load(std::memory_order_acquire)) {
            break;
        }

        if (wake_event_ != nullptr && WaitForSingleObject(wake_event_, 0) == WAIT_OBJECT_0) {
            ResetEvent(wake_event_);
        }

        if (!DrainInputQueue(context)) {
            __android_log_print(ANDROID_LOG_WARN, kTag, "Failed dispatching queued input PDU");
            return false;
        }

        if (!freerdp_check_event_handles(context)) {
            if (freerdp_get_last_error(context) == FREERDP_ERROR_SUCCESS) {
                break;
            }
            return false;
        }
    }
    return true;
}

void RdpSession::WorkerThreadMain() {
    pthread_setname_np(pthread_self(), "FreeRdpWorker");
    ScopedThreadJniEnv scoped_env(vm_);
    JNIEnv* env = scoped_env.env();

    NotifyConnecting(env);

    if (rdp_context_ == nullptr || rdp_context_->instance == nullptr) {
        NotifyError(env, "Native FreeRDP context unavailable", -1);
        return;
    }

    freerdp* instance = rdp_context_->instance;

    if (freerdp_client_start(rdp_context_) != CHANNEL_RC_OK) {
        NotifyError(env, "freerdp_client_start failed", -2);
        return;
    }

    if (!freerdp_connect(instance)) {
        const UINT32 err = freerdp_get_last_error(rdp_context_);
        const char* err_str = freerdp_get_last_error_string(err);
        freerdp_client_stop(rdp_context_);

        if (stop_requested_.load(std::memory_order_acquire) ||
            err == FREERDP_ERROR_CONNECT_CANCELLED) {
            NotifyDisconnected(env, "Connection cancelled", static_cast<int32_t>(err));
        } else {
            NotifyError(
                env,
                err_str != nullptr ? err_str : "RDP connection failed",
                static_cast<int32_t>(err));
        }
        return;
    }

    const bool loop_clean = RunEventLoop(instance);
    const UINT32 last_err = freerdp_get_last_error(rdp_context_);
    const char* last_err_name = freerdp_get_last_error_string(last_err);

    freerdp_disconnect(instance);
    freerdp_client_stop(rdp_context_);

    if (stop_requested_.load(std::memory_order_acquire) || loop_clean ||
        last_err == FREERDP_ERROR_SUCCESS) {
        NotifyDisconnected(env, "Session closed", static_cast<int32_t>(last_err));
    } else {
        NotifyError(
            env,
            last_err_name != nullptr ? last_err_name : "Session dropped unexpectedly",
            static_cast<int32_t>(last_err));
    }
}

void RdpSession::NotifyConnecting(JNIEnv* env) {
    if (env == nullptr || listener_global_ == nullptr || mid_on_connecting_ == nullptr) {
        return;
    }
    env->CallVoidMethod(listener_global_, mid_on_connecting_);
    ClearPendingException(env);
}

void RdpSession::NotifyConnected(JNIEnv* env, int32_t width, int32_t height) {
    if (env == nullptr || listener_global_ == nullptr || mid_on_connected_ == nullptr) {
        return;
    }
    env->CallVoidMethod(listener_global_, mid_on_connected_, width, height);
    ClearPendingException(env);
}

void RdpSession::NotifyDisconnected(JNIEnv* env, const std::string& reason, int32_t error_code) {
    if (env == nullptr || listener_global_ == nullptr || mid_on_disconnected_ == nullptr) {
        return;
    }
    jstring j_reason = env->NewStringUTF(reason.c_str());
    env->CallVoidMethod(listener_global_, mid_on_disconnected_, j_reason, error_code);
    ClearPendingException(env);
    env->DeleteLocalRef(j_reason);
}

void RdpSession::NotifyError(JNIEnv* env, const std::string& message, int32_t error_code) {
    if (env == nullptr || listener_global_ == nullptr || mid_on_error_ == nullptr) {
        return;
    }
    jstring j_msg = env->NewStringUTF(message.c_str());
    env->CallVoidMethod(listener_global_, mid_on_error_, j_msg, error_code);
    ClearPendingException(env);
    env->DeleteLocalRef(j_msg);
}

}  // namespace cloudrdp
