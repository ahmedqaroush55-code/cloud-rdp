#ifndef CLOUD_RDP_H264_HW_DECODER_H
#define CLOUD_RDP_H264_HW_DECODER_H

#include <android/native_window.h>
#include <media/NdkMediaCodec.h>

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <mutex>

namespace cloudrdp {

struct NalStreamSummary {
    bool has_codec_config = false;  // SPS (7) or PPS (8)
    bool is_idr = false;            // IDR slice (5)
    bool is_disposable = false;     // nal_ref_idc == 0 non-IDR slice
};

/**
 * Zero-copy Android NDK `AMediaCodec` (`video/avc`) hardware decoder.
 *
 * Pipes Annex-B H.264 NAL units from FreeRDP `MS-RDPEGFX` callbacks directly into
 * an `ANativeWindow` backed by an OpenGL ES `GL_TEXTURE_EXTERNAL_OES` `SurfaceTexture`,
 * enforcing a 2-frame stale-drop policy for 4G/5G cellular resilience.
 */
class H264HardwareDecoder {
public:
    static constexpr int32_t kMaxPendingDecodeQueue = 2;

    H264HardwareDecoder() = default;
    ~H264HardwareDecoder();

    H264HardwareDecoder(const H264HardwareDecoder&) = delete;
    H264HardwareDecoder& operator=(const H264HardwareDecoder&) = delete;

    void SetOutputWindow(ANativeWindow* window);
    void ClearOutputWindow();

    bool HasOutputWindow() const noexcept;

    /**
     * Submits an Annex-B H.264 access unit (`00 00 00 01 ...`) for zero-copy hardware decode.
     * Returns `true` if handled by hardware (decoded or intentionally dropped by latency policy),
     * or `false` if hardware decode is unavailable and caller should fall back to software GDI.
     */
    bool SubmitAnnexBFrame(
        const uint8_t* data,
        size_t length,
        uint32_t surface_width,
        uint32_t surface_height);

    void DrainOutputBuffers();
    void Reset();

    uint32_t GetInFlightFrames() const noexcept {
        const int32_t v = in_flight_frames_.load(std::memory_order_relaxed);
        return v > 0 ? static_cast<uint32_t>(v) : 0U;
    }

    uint32_t GetRenderedFrames() const noexcept {
        return rendered_frames_.load(std::memory_order_relaxed);
    }

    uint32_t GetDroppedFrames() const noexcept {
        return dropped_frames_.load(std::memory_order_relaxed);
    }

    static NalStreamSummary InspectAnnexB(const uint8_t* data, size_t length) noexcept;

private:
    bool ConfigureLocked(uint32_t width, uint32_t height);
    void ReleaseCodecLocked();
    void DrainOutputBuffersLocked(bool drop_intermediate_frames);

    mutable std::mutex mutex_;
    AMediaCodec* codec_ = nullptr;
    ANativeWindow* output_window_ = nullptr;
    uint32_t configured_width_ = 0;
    uint32_t configured_height_ = 0;
    uint64_t pts_counter_us_ = 0;
    bool awaiting_keyframe_ = true;

    std::atomic<int32_t> in_flight_frames_{0};
    std::atomic<uint32_t> rendered_frames_{0};
    std::atomic<uint32_t> dropped_frames_{0};
};

}  // namespace cloudrdp

#endif  // CLOUD_RDP_H264_HW_DECODER_H
