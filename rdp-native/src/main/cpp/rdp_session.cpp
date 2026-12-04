#include "rdp_session.h"

#include <android/log.h>
#include <pthread.h>
#include <stdlib.h>
#include <sys/stat.h>

#include <algorithm>
#include <chrono>
#include <cstring>

extern "C" {
#include <freerdp/autodetect.h>
#include <freerdp/channels/channels.h>
#include <freerdp/channels/cliprdr.h>
#include <freerdp/channels/disp.h>
#include <freerdp/channels/rdpgfx.h>
#include <freerdp/client/channels.h>
#include <freerdp/codec/color.h>
#include <freerdp/error.h>
#include <freerdp/gdi/gdi.h>
#include <freerdp/gdi/gfx.h>
#include <freerdp/graphics.h>
#include <freerdp/input.h>
#include <freerdp/settings.h>
#include <openssl/crypto.h>
}

namespace cloudrdp {

namespace {

constexpr const char* kTag = "CloudRdpSession";
std::once_flag g_home_init_once;

struct CloudRdpClientContext {
    rdpClientContext common;
    RdpSession* session;
};

void EnsureDirectoryTree(const std::string& dir_path) {
    if (dir_path.empty()) {
        return;
    }
    std::string accum;
    accum.reserve(dir_path.size());
    for (size_t i = 0; i < dir_path.size(); ++i) {
        const char ch = dir_path[i];
        accum.push_back(ch);
        if (ch == '/' && accum.size() > 1U) {
            mkdir(accum.c_str(), 0700);
        }
    }
    mkdir(accum.c_str(), 0700);
}

/**
 * Converts arbitrary UTF-8 (including 4-byte supplementary code points or malformed server bytes)
 * into a Java String via UTF-16 `env->NewString(...)` so Android ART CheckJNI never aborts on
 * Modified-UTF-8 differences in `NewStringUTF`.
 */
jstring Utf8ToJString(JNIEnv* env, const char* raw) {
    if (env == nullptr) {
        return nullptr;
    }
    if (raw == nullptr || raw[0] == '\0') {
        const jchar empty = 0;
        return env->NewString(&empty, 0);
    }

    const auto* bytes = reinterpret_cast<const uint8_t*>(raw);
    const size_t len = std::strlen(raw);
    std::vector<jchar> utf16;
    utf16.reserve(len);

    size_t i = 0;
    while (i < len) {
        uint32_t cp = 0xFFFDU;
        const uint8_t b0 = bytes[i];
        if (b0 < 0x80U) {
            cp = b0;
            i += 1;
        } else if ((b0 & 0xE0U) == 0xC0U && (i + 1) < len && (bytes[i + 1] & 0xC0U) == 0x80U) {
            cp = ((static_cast<uint32_t>(b0 & 0x1FU) << 6U) |
                  static_cast<uint32_t>(bytes[i + 1] & 0x3FU));
            if (cp < 0x80U) {
                cp = 0xFFFDU;
            }
            i += 2;
        } else if ((b0 & 0xF0U) == 0xE0U && (i + 2) < len &&
                   (bytes[i + 1] & 0xC0U) == 0x80U && (bytes[i + 2] & 0xC0U) == 0x80U) {
            cp = ((static_cast<uint32_t>(b0 & 0x0FU) << 12U) |
                  (static_cast<uint32_t>(bytes[i + 1] & 0x3FU) << 6U) |
                  static_cast<uint32_t>(bytes[i + 2] & 0x3FU));
            if (cp < 0x800U || (cp >= 0xD800U && cp <= 0xDFFFU)) {
                cp = 0xFFFDU;
            }
            i += 3;
        } else if ((b0 & 0xF8U) == 0xF0U && (i + 3) < len &&
                   (bytes[i + 1] & 0xC0U) == 0x80U &&
                   (bytes[i + 2] & 0xC0U) == 0x80U &&
                   (bytes[i + 3] & 0xC0U) == 0x80U) {
            cp = ((static_cast<uint32_t>(b0 & 0x07U) << 18U) |
                  (static_cast<uint32_t>(bytes[i + 1] & 0x3FU) << 12U) |
                  (static_cast<uint32_t>(bytes[i + 2] & 0x3FU) << 6U) |
                  static_cast<uint32_t>(bytes[i + 3] & 0x3FU));
            if (cp < 0x10000U || cp > 0x10FFFFU) {
                cp = 0xFFFDU;
            }
            i += 4;
        } else {
            cp = 0xFFFDU;
            i += 1;
        }

        if (cp <= 0xFFFFU) {
            utf16.push_back(static_cast<jchar>(cp));
        } else {
            const uint32_t sub = cp - 0x10000U;
            utf16.push_back(static_cast<jchar>(0xD800U | ((sub >> 10U) & 0x3FFU)));
            utf16.push_back(static_cast<jchar>(0xDC00U | (sub & 0x3FFU)));
        }
    }

    return env->NewString(utf16.data(), static_cast<jsize>(utf16.size()));
}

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

RdpSession* GetSessionFromGfx(RdpgfxClientContext* gfx) noexcept {
    if (gfx == nullptr || gfx->custom == nullptr) {
        return nullptr;
    }
    auto* gdi = static_cast<rdpGdi*>(gfx->custom);
    return GetSession(gdi->context);
}

uint32_t AlignEvenDimension(uint32_t value, uint32_t min_val, uint32_t max_val) noexcept {
    const uint32_t clamped = std::clamp(value, min_val, max_val);
    return (clamped & ~1U);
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

jmethodID LookupMethodChecked(JNIEnv* env, jclass cls, const char* name, const char* sig) {
    if (env == nullptr || cls == nullptr) {
        return nullptr;
    }
    jmethodID mid = env->GetMethodID(cls, name, sig);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return nullptr;
    }
    return mid;
}

extern "C" BOOL NoopPointerNew(rdpContext* /*context*/, rdpPointer* /*pointer*/) {
    return TRUE;
}

extern "C" void NoopPointerFree(rdpContext* /*context*/, rdpPointer* /*pointer*/) {}

extern "C" BOOL NoopPointerSet(rdpContext* /*context*/, rdpPointer* /*pointer*/) {
    return TRUE;
}

extern "C" BOOL NoopPointerSetNull(rdpContext* /*context*/) {
    return TRUE;
}

extern "C" BOOL NoopPointerSetDefault(rdpContext* /*context*/) {
    return TRUE;
}

extern "C" BOOL NoopPointerSetPosition(rdpContext* /*context*/, UINT32 /*x*/, UINT32 /*y*/) {
    return TRUE;
}

bool RegisterNoopPointer(rdpGraphics* graphics) {
    if (graphics == nullptr) {
        return false;
    }
    rdpPointer pointer{};
    pointer.size = sizeof(rdpPointer);
    pointer.New = NoopPointerNew;
    pointer.Free = NoopPointerFree;
    pointer.Set = NoopPointerSet;
    pointer.SetNull = NoopPointerSetNull;
    pointer.SetDefault = NoopPointerSetDefault;
    pointer.SetPosition = NoopPointerSetPosition;
    graphics_register_pointer(graphics, &pointer);
    return true;
}

extern "C" void CallbackChannelConnected(void* context, const ChannelConnectedEventArgs* e) {
    auto* rdp_ctx = static_cast<rdpContext*>(context);
    auto* session = GetSession(rdp_ctx);
    if (session != nullptr && e != nullptr) {
        session->OnChannelConnected(rdp_ctx, e);
    }
}

extern "C" void CallbackChannelDisconnected(void* context, const ChannelDisconnectedEventArgs* e) {
    auto* rdp_ctx = static_cast<rdpContext*>(context);
    auto* session = GetSession(rdp_ctx);
    if (session != nullptr && e != nullptr) {
        session->OnChannelDisconnected(rdp_ctx, e);
    }
}

extern "C" UINT CallbackGfxOpen(
    RdpgfxClientContext* gfx,
    BOOL* do_caps_advertise,
    BOOL* do_frame_acks) {
    auto* session = GetSessionFromGfx(gfx);
    return session != nullptr
               ? session->OnGfxOpen(gfx, do_caps_advertise, do_frame_acks)
               : CHANNEL_RC_OK;
}

extern "C" UINT CallbackGfxResetGraphics(
    RdpgfxClientContext* gfx,
    const RDPGFX_RESET_GRAPHICS_PDU* pdu) {
    auto* session = GetSessionFromGfx(gfx);
    return session != nullptr ? session->OnGfxResetGraphics(gfx, pdu) : CHANNEL_RC_OK;
}

extern "C" UINT CallbackGfxStartFrame(
    RdpgfxClientContext* gfx,
    const RDPGFX_START_FRAME_PDU* pdu) {
    auto* session = GetSessionFromGfx(gfx);
    return session != nullptr ? session->OnGfxStartFrame(gfx, pdu) : CHANNEL_RC_OK;
}

extern "C" UINT CallbackGfxSurfaceCommand(
    RdpgfxClientContext* gfx,
    const RDPGFX_SURFACE_COMMAND* cmd) {
    auto* session = GetSessionFromGfx(gfx);
    return session != nullptr ? session->OnGfxSurfaceCommand(gfx, cmd) : CHANNEL_RC_OK;
}

extern "C" UINT CallbackGfxEndFrame(
    RdpgfxClientContext* gfx,
    const RDPGFX_END_FRAME_PDU* pdu) {
    auto* session = GetSessionFromGfx(gfx);
    return session != nullptr ? session->OnGfxEndFrame(gfx, pdu) : CHANNEL_RC_OK;
}

extern "C" BOOL CallbackClientNew(freerdp* instance, rdpContext* context) {
    if (instance == nullptr || context == nullptr) {
        return FALSE;
    }

    // Disable default CLI stdio callbacks that read stdin or free settings strings on Android
    instance->AuthenticateEx = nullptr;
    instance->ChooseSmartcard = nullptr;
    instance->PresentGatewayMessage = nullptr;
    instance->LogonErrorInfo = nullptr;
    instance->GetAccessToken = nullptr;
    instance->RetryDialog = nullptr;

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
    instance->PostFinalDisconnect = [](freerdp* inst) {
        auto* s = GetSession(inst);
        if (s != nullptr) {
            s->OnPostFinalDisconnect(inst);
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

}  // namespace

jstring NewJStringFromUtf8(JNIEnv* env, const char* utf8) {
    return Utf8ToJString(env, utf8);
}

void EnsureHomeInitializedOnce(const std::string& files_dir) {
    if (files_dir.empty()) {
        return;
    }
    std::call_once(g_home_init_once, [&files_dir]() {
        const char* existing = getenv("HOME");
        if (existing == nullptr || existing[0] == '\0') {
            setenv("HOME", files_dir.c_str(), 0);
        }
        EnsureDirectoryTree(files_dir + "/.config/freerdp/certs");
        EnsureDirectoryTree(files_dir + "/.config/freerdp/server");
    });
}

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
            mid_on_connecting_ = LookupMethodChecked(env, cls, "onConnecting", "()V");
            mid_on_connected_ = LookupMethodChecked(env, cls, "onConnected", "(II)V");
            mid_on_disconnected_ =
                LookupMethodChecked(env, cls, "onDisconnected", "(Ljava/lang/String;I)V");
            mid_on_error_ = LookupMethodChecked(env, cls, "onError", "(Ljava/lang/String;I)V");
            mid_on_verify_cert_ = LookupMethodChecked(
                env,
                cls,
                "onVerifyCertificate",
                "(Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;ZLjava/lang/String;)I");
            mid_on_video_mode_changed_ =
                LookupMethodChecked(env, cls, "onVideoModeChanged", "(Z)V");
            mid_on_sw_frame_available_ =
                LookupMethodChecked(env, cls, "onSoftwareFrameAvailable", "()V");
            mid_on_remote_clipboard_ =
                LookupMethodChecked(env, cls, "onRemoteClipboardText", "(Ljava/lang/String;)V");
            env->DeleteLocalRef(cls);
        }
        ClearPendingException(env);
    }

    EnsureHomeInitializedOnce(config_.files_dir);

    cliprdr_handler_ = std::make_unique<CliprdrHandler>(
        [this](const std::string& utf8_text) { NotifyRemoteClipboardText(utf8_text); });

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
    if (worker_thread_.joinable() &&
        worker_thread_.get_id() != std::this_thread::get_id()) {
        worker_thread_.join();
    }
    DetachCodecSurface();
    DetachSurface();
    if (rdp_context_ != nullptr) {
        freerdp_client_context_free(rdp_context_);
        rdp_context_ = nullptr;
    }
}

void RdpSession::AttachCodecSurface(ANativeWindow* codec_window) {
    hw_decoder_.SetOutputWindow(codec_window);
    if (wake_event_ != nullptr) {
        SetEvent(wake_event_);
    }
}

void RdpSession::DetachCodecSurface() {
    hw_decoder_.ClearOutputWindow();
}

void RdpSession::AttachSurface(ANativeWindow* window) {
    std::lock_guard<std::mutex> lock(surface_mutex_);
    if (native_window_ == window) {
        if (window != nullptr) {
            ANativeWindow_release(window);
        }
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

bool RdpSession::UploadSoftwareFrameToGlTexture(
    GLuint tex_id,
    int32_t* out_width,
    int32_t* out_height) {
    std::lock_guard<std::mutex> lock(sw_buffer_mutex_);
    if (out_width != nullptr) {
        *out_width = sw_width_;
    }
    if (out_height != nullptr) {
        *out_height = sw_height_;
    }
    if (tex_id == 0 || sw_rgba_buffer_.empty() || sw_width_ <= 0 || sw_height_ <= 0) {
        return false;
    }

    glBindTexture(GL_TEXTURE_2D, tex_id);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);

    if (sw_gl_tex_width_ != sw_width_ || sw_gl_tex_height_ != sw_height_) {
        glTexImage2D(
            GL_TEXTURE_2D,
            0,
            GL_RGBA,
            sw_width_,
            sw_height_,
            0,
            GL_RGBA,
            GL_UNSIGNED_BYTE,
            sw_rgba_buffer_.data());
        sw_gl_tex_width_ = sw_width_;
        sw_gl_tex_height_ = sw_height_;
        sw_frame_dirty_ = false;
        sw_dirty_y1_ = 0;
        sw_dirty_y2_ = 0;
        return true;
    }

    if (sw_frame_dirty_) {
        const int32_t y1 = std::clamp(sw_dirty_y1_, 0, sw_height_);
        const int32_t y2 = std::clamp(sw_dirty_y2_, y1, sw_height_);
        const int32_t rows = y2 - y1;
        if (rows > 0) {
            const size_t byte_offset =
                static_cast<size_t>(y1) * static_cast<size_t>(sw_width_) * 4ULL;
            glTexSubImage2D(
                GL_TEXTURE_2D,
                0,
                0,
                y1,
                sw_width_,
                rows,
                GL_RGBA,
                GL_UNSIGNED_BYTE,
                sw_rgba_buffer_.data() + byte_offset);
        }
        sw_frame_dirty_ = false;
        sw_dirty_y1_ = sw_height_;
        sw_dirty_y2_ = 0;
    }
    return true;
}

void RdpSession::EnqueueMouseEvent(uint16_t flags, uint16_t x, uint16_t y) {
    if (stop_requested_.load(std::memory_order_acquire)) {
        return;
    }
    {
        std::lock_guard<std::mutex> lock(action_mutex_);
        if (flags == PTR_FLAGS_MOVE && !action_queue_.empty()) {
            auto& tail = action_queue_.back();
            if (tail.type == QueuedActionType::MOUSE && tail.flags == PTR_FLAGS_MOVE) {
                tail.param1 = x;
                tail.param2 = y;
                return;
            }
        }
        action_queue_.push_back(QueuedAction{QueuedActionType::MOUSE, flags, x, y, {}});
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
        std::lock_guard<std::mutex> lock(action_mutex_);
        action_queue_.push_back(QueuedAction{QueuedActionType::SCANCODE, flags, scancode, 0, {}});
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
        std::lock_guard<std::mutex> lock(action_mutex_);
        action_queue_.push_back(
            QueuedAction{QueuedActionType::UNICODE_CHAR, flags, utf16_code, 0, {}});
    }
    if (wake_event_ != nullptr) {
        SetEvent(wake_event_);
    }
}

void RdpSession::EnqueueDisplayResize(uint32_t width, uint32_t height) {
    if (stop_requested_.load(std::memory_order_acquire)) {
        return;
    }
    const uint32_t aligned_w = AlignEvenDimension(width, 320U, 4096U);
    const uint32_t aligned_h = AlignEvenDimension(height, 240U, 4096U);
    {
        std::lock_guard<std::mutex> lock(action_mutex_);
        // Coalesce consecutive resize actions
        if (!action_queue_.empty() &&
            action_queue_.back().type == QueuedActionType::DISPLAY_RESIZE) {
            action_queue_.back().param1 = aligned_w;
            action_queue_.back().param2 = aligned_h;
        } else {
            action_queue_.push_back(
                QueuedAction{QueuedActionType::DISPLAY_RESIZE, 0, aligned_w, aligned_h, {}});
        }
    }
    if (wake_event_ != nullptr) {
        SetEvent(wake_event_);
    }
}

void RdpSession::EnqueueClientClipboardText(std::string utf8_text) {
    if (stop_requested_.load(std::memory_order_acquire)) {
        return;
    }
    {
        std::lock_guard<std::mutex> lock(action_mutex_);
        action_queue_.push_back(
            QueuedAction{QueuedActionType::CLIPBOARD_TEXT, 0, 0, 0, std::move(utf8_text)});
    }
    if (wake_event_ != nullptr) {
        SetEvent(wake_event_);
    }
}

void RdpSession::SetClipboardSyncEnabled(bool enabled) noexcept {
    if (cliprdr_handler_ != nullptr) {
        cliprdr_handler_->SetSyncEnabled(enabled);
    }
}

bool RdpSession::OnPreConnect(freerdp* instance) {
    rdpSettings* settings = instance->context->settings;
    if (settings == nullptr) {
        return false;
    }

    // Never fall back to FreeRDP's CLI stdin/stdout prompts on Android (stdin is /dev/null).
    freerdp_settings_set_bool(settings, FreeRDP_UseCommonStdioCallbacks, FALSE);
    freerdp_settings_set_uint32(settings, FreeRDP_TcpConnectTimeout, 10000);

    if (!config_.files_dir.empty()) {
        const std::string config_path = config_.files_dir + "/.config/freerdp";
        freerdp_settings_set_string(settings, FreeRDP_HomePath, config_.files_dir.c_str());
        freerdp_settings_set_string(settings, FreeRDP_ConfigPath, config_path.c_str());
    }

    if (!freerdp_settings_set_string(settings, FreeRDP_ServerHostname, config_.host.c_str())) {
        return false;
    }
    if (!freerdp_settings_set_uint32(settings, FreeRDP_ServerPort, config_.port)) {
        return false;
    }
    const char* username =
        config_.username.empty() ? "Administrator" : config_.username.c_str();
    // Always set credentials (even an empty password) so FreeRDP never invokes
    // an interactive AuthenticateEx prompt with a null Username/Password.
    const bool creds_ok =
        freerdp_settings_set_string(settings, FreeRDP_Username, username) &&
        freerdp_settings_set_string(settings, FreeRDP_Password, config_.password.c_str()) &&
        (config_.domain.empty() ||
         freerdp_settings_set_string(settings, FreeRDP_Domain, config_.domain.c_str()));

    if (!config_.password.empty()) {
        OPENSSL_cleanse(config_.password.data(), config_.password.size());
        config_.password.clear();
    }
    if (!creds_ok) {
        return false;
    }

    freerdp_settings_set_uint32(settings, FreeRDP_DesktopWidth, config_.desktop_width);
    freerdp_settings_set_uint32(settings, FreeRDP_DesktopHeight, config_.desktop_height);
    freerdp_settings_set_uint32(settings, FreeRDP_ColorDepth, 32);

    // Zero-trust NLA / TLS security policy
    freerdp_settings_set_bool(settings, FreeRDP_NlaSecurity, config_.require_nla ? TRUE : FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_TlsSecurity, config_.allow_legacy_tls ? TRUE : FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_RdpSecurity, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_ExtSecurity, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_IgnoreCertificate, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_AutoAcceptCertificate, FALSE);

    // Phase 3: Enable MS-RDPEGFX + H.264 / AVC444 with automatic RemoteFX / Software fallback
    freerdp_settings_set_bool(settings, FreeRDP_SupportGraphicsPipeline, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_GfxH264, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_GfxAVC444, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_GfxAVC444v2, TRUE);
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

    // Phase 3 Virtual Channels: DISP (Dynamic Display Resize) & CLIPRDR (UTF-8 Clipboard)
    freerdp_settings_set_bool(settings, FreeRDP_SupportDisplayControl, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_DynamicResolutionUpdate, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_RedirectClipboard, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_NetworkAutoDetect, TRUE);

    PubSub_SubscribeChannelConnected(instance->context->pubSub, CallbackChannelConnected);
    PubSub_SubscribeChannelDisconnected(instance->context->pubSub, CallbackChannelDisconnected);

    return true;
}

void RdpSession::OnChannelConnected(rdpContext* context, const ChannelConnectedEventArgs* e) {
    if (std::strcmp(e->name, RDPGFX_DVC_CHANNEL_NAME) == 0) {
        // Initialize standard GDI surface tracking & fallback decoders first
        freerdp_client_OnChannelConnectedEventHandler(context, e);
        auto* gfx = reinterpret_cast<RdpgfxClientContext*>(e->pInterface);
        if (gfx != nullptr) {
            orig_gfx_on_open_ = gfx->OnOpen;
            orig_gfx_reset_graphics_ = gfx->ResetGraphics;
            orig_gfx_start_frame_ = gfx->StartFrame;
            orig_gfx_surface_command_ = gfx->SurfaceCommand;
            orig_gfx_end_frame_ = gfx->EndFrame;

            gfx->OnOpen = CallbackGfxOpen;
            gfx->ResetGraphics = CallbackGfxResetGraphics;
            gfx->StartFrame = CallbackGfxStartFrame;
            gfx->SurfaceCommand = CallbackGfxSurfaceCommand;
            gfx->EndFrame = CallbackGfxEndFrame;
            __android_log_print(ANDROID_LOG_INFO, kTag, "MS-RDPEGFX channel hooked for AMediaCodec H.264");
        }
    } else if (std::strcmp(e->name, DISP_DVC_CHANNEL_NAME) == 0) {
        disp_context_ = reinterpret_cast<DispClientContext*>(e->pInterface);
        __android_log_print(ANDROID_LOG_INFO, kTag, "DISP dynamic resize channel connected");
    } else if (std::strcmp(e->name, CLIPRDR_SVC_CHANNEL_NAME) == 0) {
        if (cliprdr_handler_ != nullptr) {
            cliprdr_handler_->AttachChannel(reinterpret_cast<CliprdrClientContext*>(e->pInterface));
            __android_log_print(ANDROID_LOG_INFO, kTag, "CLIPRDR clipboard channel connected");
        }
    } else {
        freerdp_client_OnChannelConnectedEventHandler(context, e);
    }
}

void RdpSession::OnChannelDisconnected(rdpContext* context, const ChannelDisconnectedEventArgs* e) {
    if (std::strcmp(e->name, DISP_DVC_CHANNEL_NAME) == 0) {
        disp_context_ = nullptr;
    } else if (std::strcmp(e->name, CLIPRDR_SVC_CHANNEL_NAME) == 0) {
        if (cliprdr_handler_ != nullptr) {
            cliprdr_handler_->DetachChannel(reinterpret_cast<CliprdrClientContext*>(e->pInterface));
        }
    } else {
        freerdp_client_OnChannelDisconnectedEventHandler(context, e);
    }
}

UINT RdpSession::OnGfxOpen(
    RdpgfxClientContext* gfx,
    BOOL* do_caps_advertise,
    BOOL* do_frame_acks) {
    UINT rc = CHANNEL_RC_OK;
    if (orig_gfx_on_open_ != nullptr) {
        rc = orig_gfx_on_open_(gfx, do_caps_advertise, do_frame_acks);
    }
    if (do_caps_advertise != nullptr) {
        *do_caps_advertise = TRUE;
    }
    // We emit FrameAcknowledge ourselves in OnGfxEndFrame with AMediaCodec queue depth pacing
    if (do_frame_acks != nullptr) {
        *do_frame_acks = FALSE;
    }
    return rc;
}

UINT RdpSession::OnGfxResetGraphics(
    RdpgfxClientContext* gfx,
    const RDPGFX_RESET_GRAPHICS_PDU* pdu) {
    hw_decoder_.Reset();
    UINT rc = CHANNEL_RC_OK;
    if (orig_gfx_reset_graphics_ != nullptr) {
        rc = orig_gfx_reset_graphics_(gfx, pdu);
    }
    if (pdu != nullptr) {
        ScopedThreadJniEnv scoped_env(vm_);
        NotifyConnected(
            scoped_env.env(),
            static_cast<int32_t>(pdu->width),
            static_cast<int32_t>(pdu->height));
    }
    return rc;
}

UINT RdpSession::OnGfxStartFrame(
    RdpgfxClientContext* gfx,
    const RDPGFX_START_FRAME_PDU* pdu) {
    frame_used_software_gfx_ = false;
    if (orig_gfx_start_frame_ != nullptr) {
        return orig_gfx_start_frame_(gfx, pdu);
    }
    return CHANNEL_RC_OK;
}

UINT RdpSession::OnGfxSurfaceCommand(
    RdpgfxClientContext* gfx,
    const RDPGFX_SURFACE_COMMAND* cmd) {
    if (gfx == nullptr || cmd == nullptr) {
        return ERROR_INVALID_PARAMETER;
    }

    uint32_t surf_w = config_.desktop_width;
    uint32_t surf_h = config_.desktop_height;
    if (gfx->GetSurfaceData != nullptr) {
        auto* surf = static_cast<gdiGfxSurface*>(
            gfx->GetSurfaceData(gfx, static_cast<UINT16>(cmd->surfaceId & 0xFFFFU)));
        if (surf != nullptr && surf->width > 0 && surf->height > 0) {
            surf_w = surf->width;
            surf_h = surf->height;
        }
    }

    if (cmd->codecId == RDPGFX_CODECID_AVC420 && cmd->extra != nullptr) {
        const auto* bs = static_cast<const RDPGFX_AVC420_BITMAP_STREAM*>(cmd->extra);
        if (hw_decoder_.SubmitAnnexBFrame(bs->data, bs->length, surf_w, surf_h)) {
            SetHardwareModeState(true);
            return CHANNEL_RC_OK;
        }
    } else if ((cmd->codecId == RDPGFX_CODECID_AVC444 ||
                cmd->codecId == RDPGFX_CODECID_AVC444v2) &&
               cmd->extra != nullptr) {
        const auto* bs444 = static_cast<const RDPGFX_AVC444_BITMAP_STREAM*>(cmd->extra);
        if (bs444->LC == 2U) {
            // Aux chroma plane; if base stream already rendered via AMediaCodec, skip CPU pass
            if (IsHardwareH264Active()) {
                return CHANNEL_RC_OK;
            }
        } else {
            const auto& base_avc = bs444->bitstream[0];
            if (hw_decoder_.SubmitAnnexBFrame(base_avc.data, base_avc.length, surf_w, surf_h)) {
                SetHardwareModeState(true);
                return CHANNEL_RC_OK;
            }
        }
    }

    // Automatic fallback to FreeRDP GDI software / RFX / ClearCodec / Progressive path
    frame_used_software_gfx_ = true;
    if (orig_gfx_surface_command_ != nullptr) {
        return orig_gfx_surface_command_(gfx, cmd);
    }
    return CHANNEL_RC_OK;
}

UINT RdpSession::OnGfxEndFrame(
    RdpgfxClientContext* gfx,
    const RDPGFX_END_FRAME_PDU* pdu) {
    hw_decoder_.DrainOutputBuffers();

    UINT rc = CHANNEL_RC_OK;
    if (frame_used_software_gfx_ && orig_gfx_end_frame_ != nullptr) {
        rc = orig_gfx_end_frame_(gfx, pdu);
    }

    if (gfx != nullptr && pdu != nullptr && gfx->FrameAcknowledge != nullptr) {
        RDPGFX_FRAME_ACKNOWLEDGE_PDU ack{};
        ack.frameId = pdu->frameId;
        ack.totalFramesDecoded = ++total_gfx_frames_decoded_;
        ack.queueDepth = hw_decoder_.GetInFlightFrames();
        const UINT ack_rc = gfx->FrameAcknowledge(gfx, &ack);
        if (rc == CHANNEL_RC_OK) {
            rc = ack_rc;
        }
    }

    return rc;
}

void RdpSession::SetHardwareModeState(bool hw_active) {
    const bool previous = hardware_h264_active_.exchange(hw_active, std::memory_order_acq_rel);
    if (previous != hw_active) {
        ScopedThreadJniEnv scoped_env(vm_);
        NotifyVideoModeChanged(scoped_env.env(), hw_active);
    }
}

bool RdpSession::OnPostConnect(freerdp* instance) {
    if (!gdi_init(instance, PIXEL_FORMAT_RGBX32)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "gdi_init(PIXEL_FORMAT_RGBX32) failed");
        return false;
    }
    if (!RegisterNoopPointer(instance->context->graphics)) {
        __android_log_print(ANDROID_LOG_WARN, kTag, "graphics_register_pointer failed");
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
    hw_decoder_.Reset();
    disp_context_ = nullptr;
    if (instance != nullptr) {
        gdi_free(instance);
    }
}

void RdpSession::OnPostFinalDisconnect(freerdp* instance) {
    if (instance != nullptr && instance->context != nullptr &&
        instance->context->pubSub != nullptr) {
        PubSub_UnsubscribeChannelConnected(instance->context->pubSub, CallbackChannelConnected);
        PubSub_UnsubscribeChannelDisconnected(
            instance->context->pubSub, CallbackChannelDisconnected);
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

    SetHardwareModeState(false);
    StageSoftwareFallbackFrame(gdi, x1, y1, x2 - x1, y2 - y1);
    BlitDirtyRegionToWindow(gdi, x1, y1, x2 - x1, y2 - y1);
    return true;
}

void RdpSession::StageSoftwareFallbackFrame(
    rdpGdi* gdi,
    int32_t x,
    int32_t y,
    int32_t w,
    int32_t h) {
    if (gdi == nullptr || gdi->primary_buffer == nullptr || w <= 0 || h <= 0) {
        return;
    }

    const int32_t left = std::clamp(x, 0, gdi->width);
    const int32_t top = std::clamp(y, 0, gdi->height);
    const int32_t right = std::clamp(x + w, left, gdi->width);
    const int32_t bottom = std::clamp(y + h, top, gdi->height);
    const int32_t copy_w = right - left;
    const int32_t copy_h = bottom - top;
    if (copy_w <= 0 || copy_h <= 0) {
        return;
    }

    {
        std::lock_guard<std::mutex> lock(sw_buffer_mutex_);
        const size_t total_bytes =
            static_cast<size_t>(gdi->width) * static_cast<size_t>(gdi->height) * 4ULL;
        if (sw_width_ != gdi->width || sw_height_ != gdi->height ||
            sw_rgba_buffer_.size() != total_bytes) {
            sw_width_ = gdi->width;
            sw_height_ = gdi->height;
            sw_rgba_buffer_.assign(total_bytes, 0);
            freerdp_image_copy(
                sw_rgba_buffer_.data(),
                PIXEL_FORMAT_RGBX32,
                static_cast<size_t>(sw_width_) * 4ULL,
                0,
                0,
                static_cast<uint32_t>(sw_width_),
                static_cast<uint32_t>(sw_height_),
                gdi->primary_buffer,
                gdi->dstFormat,
                gdi->stride,
                0,
                0,
                &gdi->palette,
                FREERDP_FLIP_NONE);
            sw_dirty_y1_ = 0;
            sw_dirty_y2_ = sw_height_;
        } else {
            freerdp_image_copy(
                sw_rgba_buffer_.data(),
                PIXEL_FORMAT_RGBX32,
                static_cast<size_t>(sw_width_) * 4ULL,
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
            if (!sw_frame_dirty_) {
                sw_dirty_y1_ = top;
                sw_dirty_y2_ = bottom;
            } else {
                sw_dirty_y1_ = std::min(sw_dirty_y1_, top);
                sw_dirty_y2_ = std::max(sw_dirty_y2_, bottom);
            }
        }
        sw_frame_dirty_ = true;
    }

    sw_rendered_frames_.fetch_add(1, std::memory_order_relaxed);
    ScopedThreadJniEnv scoped_env(vm_);
    NotifySoftwareFrameAvailable(scoped_env.env());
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

    ARect dirty = force_full_redraw_ ? ARect{0, 0, gdi->width, gdi->height}
                                     : ARect{x, y, x + w, y + h};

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
}

bool RdpSession::OnDesktopResize(rdpContext* context) {
    if (context == nullptr || context->settings == nullptr || context->gdi == nullptr) {
        return false;
    }
    const uint32_t width = freerdp_settings_get_uint32(context->settings, FreeRDP_DesktopWidth);
    const uint32_t height = freerdp_settings_get_uint32(context->settings, FreeRDP_DesktopHeight);

    hw_decoder_.Reset();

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

    jstring j_host = Utf8ToJString(env, host ? host : "");
    jstring j_cn = Utf8ToJString(env, common_name ? common_name : "");
    jstring j_subj = Utf8ToJString(env, subject ? subject : "");
    jstring j_issuer = Utf8ToJString(env, issuer ? issuer : "");
    jstring j_fp = Utf8ToJString(env, fingerprint ? fingerprint : "");
    jstring j_old_fp = old_fingerprint ? Utf8ToJString(env, old_fingerprint) : nullptr;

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

    return decision > 0 ? 2U : 0U;
}

bool RdpSession::DrainActionQueue(rdpContext* context) {
    if (context == nullptr || context->input == nullptr) {
        return true;
    }

    std::deque<QueuedAction> local_batch;
    {
        std::lock_guard<std::mutex> lock(action_mutex_);
        local_batch.swap(action_queue_);
    }

    for (const auto& act : local_batch) {
        BOOL ok = TRUE;
        switch (act.type) {
            case QueuedActionType::MOUSE:
                ok = freerdp_input_send_mouse_event(
                    context->input,
                    act.flags,
                    static_cast<UINT16>(act.param1 & 0xFFFFU),
                    static_cast<UINT16>(act.param2 & 0xFFFFU));
                break;

            case QueuedActionType::SCANCODE:
                ok = freerdp_input_send_keyboard_event(
                    context->input, act.flags, static_cast<UINT8>(act.param1 & 0xFFU));
                break;

            case QueuedActionType::UNICODE_CHAR:
                ok = freerdp_input_send_unicode_keyboard_event(
                    context->input, act.flags, static_cast<UINT16>(act.param1 & 0xFFFFU));
                break;

            case QueuedActionType::DISPLAY_RESIZE: {
                if (disp_context_ != nullptr && disp_context_->SendMonitorLayout != nullptr &&
                    context->settings != nullptr) {
                    const uint32_t cur_w =
                        freerdp_settings_get_uint32(context->settings, FreeRDP_DesktopWidth);
                    const uint32_t cur_h =
                        freerdp_settings_get_uint32(context->settings, FreeRDP_DesktopHeight);
                    if (act.param1 != cur_w || act.param2 != cur_h) {
                        DISPLAY_CONTROL_MONITOR_LAYOUT layout{};
                        layout.Flags = DISPLAY_CONTROL_MONITOR_PRIMARY;
                        layout.Left = 0;
                        layout.Top = 0;
                        layout.Width = act.param1;
                        layout.Height = act.param2;
                        layout.PhysicalWidth = 0;
                        layout.PhysicalHeight = 0;
                        layout.Orientation = 0;
                        layout.DesktopScaleFactor = 100;
                        layout.DeviceScaleFactor = 100;
                        disp_context_->SendMonitorLayout(disp_context_, 1, &layout);
                    }
                }
                break;
            }

            case QueuedActionType::CLIPBOARD_TEXT:
                if (cliprdr_handler_ != nullptr) {
                    cliprdr_handler_->PushClientUtf8TextOnWorker(act.text);
                }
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

        // Opportunistically drain any asynchronous AMediaCodec frames
        hw_decoder_.DrainOutputBuffers();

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

        const DWORD timeout_ms = hw_decoder_.GetInFlightFrames() > 0 ? 8U : 200U;
        const DWORD wait_rc = WaitForMultipleObjects(count, handles, FALSE, timeout_ms);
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

        if (!DrainActionQueue(context)) {
            __android_log_print(ANDROID_LOG_WARN, kTag, "Failed dispatching queued session action");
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

    const auto connect_t0 = std::chrono::steady_clock::now();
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
    const auto connect_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                                std::chrono::steady_clock::now() - connect_t0)
                                .count();
    // Initial NLA/TLS handshake takes ~3-4 round-trips; estimate 1-RTT baseline until autodetect updates
    baseline_rtt_ms_.store(
        static_cast<uint32_t>(std::clamp<int64_t>(connect_ms / 4, 1, 2000)),
        std::memory_order_relaxed);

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

uint32_t RdpSession::GetCurrentRttMs() const noexcept {
    if (rdp_context_ != nullptr && rdp_context_->autodetect != nullptr) {
        const UINT32 avg = rdp_context_->autodetect->netCharAverageRTT;
        if (avg > 0) {
            return avg;
        }
        const UINT32 base = rdp_context_->autodetect->netCharBaseRTT;
        if (base > 0) {
            return base;
        }
    }
    return baseline_rtt_ms_.load(std::memory_order_relaxed);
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
    jstring j_reason = Utf8ToJString(env, reason.c_str());
    env->CallVoidMethod(listener_global_, mid_on_disconnected_, j_reason, error_code);
    ClearPendingException(env);
    env->DeleteLocalRef(j_reason);
}

void RdpSession::NotifyError(JNIEnv* env, const std::string& message, int32_t error_code) {
    if (env == nullptr || listener_global_ == nullptr || mid_on_error_ == nullptr) {
        return;
    }
    jstring j_msg = Utf8ToJString(env, message.c_str());
    env->CallVoidMethod(listener_global_, mid_on_error_, j_msg, error_code);
    ClearPendingException(env);
    env->DeleteLocalRef(j_msg);
}

void RdpSession::NotifyVideoModeChanged(JNIEnv* env, bool hardware_h264) {
    if (env == nullptr || listener_global_ == nullptr || mid_on_video_mode_changed_ == nullptr) {
        return;
    }
    env->CallVoidMethod(
        listener_global_, mid_on_video_mode_changed_, hardware_h264 ? JNI_TRUE : JNI_FALSE);
    ClearPendingException(env);
}

void RdpSession::NotifySoftwareFrameAvailable(JNIEnv* env) {
    if (env == nullptr || listener_global_ == nullptr || mid_on_sw_frame_available_ == nullptr) {
        return;
    }
    env->CallVoidMethod(listener_global_, mid_on_sw_frame_available_);
    ClearPendingException(env);
}

void RdpSession::NotifyRemoteClipboardText(const std::string& utf8_text) {
    ScopedThreadJniEnv scoped_env(vm_);
    JNIEnv* env = scoped_env.env();
    if (env == nullptr || listener_global_ == nullptr || mid_on_remote_clipboard_ == nullptr) {
        return;
    }
    jstring j_text = Utf8ToJString(env, utf8_text.c_str());
    env->CallVoidMethod(listener_global_, mid_on_remote_clipboard_, j_text);
    ClearPendingException(env);
    env->DeleteLocalRef(j_text);
}

}  // namespace cloudrdp
