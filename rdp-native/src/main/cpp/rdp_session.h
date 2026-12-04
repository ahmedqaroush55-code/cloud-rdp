#ifndef CLOUD_RDP_NATIVE_SESSION_H
#define CLOUD_RDP_NATIVE_SESSION_H

#include <GLES2/gl2.h>
#include <android/native_window.h>
#include <jni.h>

#include <atomic>
#include <cstdint>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "h264_hw_decoder.h"
#include "rdp_cliprdr.h"

extern "C" {
#include <freerdp/client.h>
#include <freerdp/client/disp.h>
#include <freerdp/client/rdpgfx.h>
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

void EnsureHomeInitializedOnce(const std::string& files_dir);
jstring NewJStringFromUtf8(JNIEnv* env, const char* utf8);

class RdpSession {
public:
    RdpSession(JavaVM* vm, JNIEnv* env, jobject listener, RdpSessionConfig config);
    ~RdpSession();

    RdpSession(const RdpSession&) = delete;
    RdpSession& operator=(const RdpSession&) = delete;

    bool Start();
    void RequestDisconnect();
    void Shutdown();

    // Zero-copy AMediaCodec output surface (backed by OpenGL ES GL_TEXTURE_EXTERNAL_OES)
    void AttachCodecSurface(ANativeWindow* codec_window);
    void DetachCodecSurface();

    // Direct ANativeWindow surface (optional raw SurfaceView path)
    void AttachSurface(ANativeWindow* window);
    void DetachSurface();

    // Software/RFX fallback OpenGL ES GL_TEXTURE_2D uploader (called on GLThread, zero JVM Bitmap)
    bool UploadSoftwareFrameToGlTexture(GLuint tex_id, int32_t* out_width, int32_t* out_height);

    // Input, DISP dynamic resize, and CLIPRDR sync
    void EnqueueMouseEvent(uint16_t flags, uint16_t x, uint16_t y);
    void EnqueueKeyboardScancode(uint16_t flags, uint8_t scancode);
    void EnqueueUnicodeKey(uint16_t flags, uint16_t utf16_code);
    void EnqueueDisplayResize(uint32_t width, uint32_t height);
    void EnqueueClientClipboardText(std::string utf8_text);
    void SetClipboardSyncEnabled(bool enabled) noexcept;

    uint32_t GetRenderedFrames() const noexcept {
        return sw_rendered_frames_.load(std::memory_order_relaxed) +
               hw_decoder_.GetRenderedFrames();
    }

    uint32_t GetDroppedFrames() const noexcept {
        return hw_decoder_.GetDroppedFrames();
    }

    uint32_t GetCurrentRttMs() const noexcept;

    bool IsHardwareH264Active() const noexcept {
        return hardware_h264_active_.load(std::memory_order_acquire);
    }

    // Internal FreeRDP C callbacks
    bool OnPreConnect(freerdp* instance);
    bool OnPostConnect(freerdp* instance);
    void OnPostDisconnect(freerdp* instance);
    void OnPostFinalDisconnect(freerdp* instance);
    bool OnBeginPaint(rdpContext* context);
    bool OnEndPaint(rdpContext* context);
    bool OnDesktopResize(rdpContext* context);

    void OnChannelConnected(rdpContext* context, const ChannelConnectedEventArgs* e);
    void OnChannelDisconnected(rdpContext* context, const ChannelDisconnectedEventArgs* e);

    UINT OnGfxOpen(RdpgfxClientContext* gfx, BOOL* do_caps_advertise, BOOL* do_frame_acks);
    UINT OnGfxResetGraphics(RdpgfxClientContext* gfx, const RDPGFX_RESET_GRAPHICS_PDU* pdu);
    UINT OnGfxStartFrame(RdpgfxClientContext* gfx, const RDPGFX_START_FRAME_PDU* pdu);
    UINT OnGfxSurfaceCommand(RdpgfxClientContext* gfx, const RDPGFX_SURFACE_COMMAND* cmd);
    UINT OnGfxEndFrame(RdpgfxClientContext* gfx, const RDPGFX_END_FRAME_PDU* pdu);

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
    enum class QueuedActionType : uint8_t {
        MOUSE,
        SCANCODE,
        UNICODE_CHAR,
        DISPLAY_RESIZE,
        CLIPBOARD_TEXT,
    };

    struct QueuedAction {
        QueuedActionType type;
        uint16_t flags = 0;
        uint32_t param1 = 0;
        uint32_t param2 = 0;
        std::string text;
    };

    void WorkerThreadMain();
    bool RunEventLoop(freerdp* instance);
    bool DrainActionQueue(rdpContext* context);
    void StageSoftwareFallbackFrame(rdpGdi* gdi, int32_t x, int32_t y, int32_t w, int32_t h);
    void BlitDirtyRegionToWindow(rdpGdi* gdi, int32_t x, int32_t y, int32_t w, int32_t h);
    void SetHardwareModeState(bool hw_active);

    void NotifyConnecting(JNIEnv* env);
    void NotifyConnected(JNIEnv* env, int32_t width, int32_t height);
    void NotifyDisconnected(JNIEnv* env, const std::string& reason, int32_t error_code);
    void NotifyError(JNIEnv* env, const std::string& message, int32_t error_code);
    void NotifyVideoModeChanged(JNIEnv* env, bool hardware_h264);
    void NotifySoftwareFrameAvailable(JNIEnv* env);
    void NotifyRemoteClipboardText(const std::string& utf8_text);

    JavaVM* vm_ = nullptr;
    jobject listener_global_ = nullptr;
    jmethodID mid_on_connecting_ = nullptr;
    jmethodID mid_on_connected_ = nullptr;
    jmethodID mid_on_disconnected_ = nullptr;
    jmethodID mid_on_error_ = nullptr;
    jmethodID mid_on_verify_cert_ = nullptr;
    jmethodID mid_on_video_mode_changed_ = nullptr;
    jmethodID mid_on_sw_frame_available_ = nullptr;
    jmethodID mid_on_remote_clipboard_ = nullptr;

    RdpSessionConfig config_;
    rdpContext* rdp_context_ = nullptr;
    HANDLE wake_event_ = nullptr;

    H264HardwareDecoder hw_decoder_;
    std::unique_ptr<CliprdrHandler> cliprdr_handler_;
    DispClientContext* disp_context_ = nullptr;

    // Chained original FreeRDP GDI RDPEGFX callbacks for automatic software fallback
    pcRdpgfxOnOpen orig_gfx_on_open_ = nullptr;
    pcRdpgfxResetGraphics orig_gfx_reset_graphics_ = nullptr;
    pcRdpgfxStartFrame orig_gfx_start_frame_ = nullptr;
    pcRdpgfxSurfaceCommand orig_gfx_surface_command_ = nullptr;
    pcRdpgfxEndFrame orig_gfx_end_frame_ = nullptr;
    bool frame_used_software_gfx_ = false;
    uint32_t total_gfx_frames_decoded_ = 0;

    std::mutex action_mutex_;
    std::deque<QueuedAction> action_queue_;

    // Optional direct ANativeWindow surface
    std::mutex surface_mutex_;
    ANativeWindow* native_window_ = nullptr;
    bool force_full_redraw_ = true;

    // Software fallback RGBA staging buffer for GL_TEXTURE_2D upload
    std::mutex sw_buffer_mutex_;
    std::vector<uint8_t> sw_rgba_buffer_;
    int32_t sw_width_ = 0;
    int32_t sw_height_ = 0;
    int32_t sw_gl_tex_width_ = 0;
    int32_t sw_gl_tex_height_ = 0;
    int32_t sw_dirty_y1_ = 0;
    int32_t sw_dirty_y2_ = 0;
    bool sw_frame_dirty_ = false;

    std::atomic<bool> started_{false};
    std::atomic<bool> stop_requested_{false};
    std::atomic<bool> hardware_h264_active_{false};
    std::atomic<uint32_t> sw_rendered_frames_{0};
    std::atomic<uint32_t> baseline_rtt_ms_{0};
    std::thread worker_thread_;
};

}  // namespace cloudrdp

#endif  // CLOUD_RDP_NATIVE_SESSION_H
