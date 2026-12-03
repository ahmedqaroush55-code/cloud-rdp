#include "h264_hw_decoder.h"

#include <android/log.h>
#include <media/NdkMediaFormat.h>

#include <cstring>
#include <vector>

namespace cloudrdp {

namespace {
constexpr const char* kTag = "CloudRdpHwH264";
constexpr const char* kAvcMime = "video/avc";
}  // namespace

H264HardwareDecoder::~H264HardwareDecoder() {
    std::lock_guard<std::mutex> lock(mutex_);
    ReleaseCodecLocked();
    if (output_window_ != nullptr) {
        ANativeWindow_release(output_window_);
        output_window_ = nullptr;
    }
}

NalStreamSummary H264HardwareDecoder::InspectAnnexB(
    const uint8_t* data,
    size_t length) noexcept {
    NalStreamSummary summary{};
    if (data == nullptr || length < 4) {
        return summary;
    }

    bool saw_vcl_slice = false;
    bool all_vcl_disposable = true;

    size_t i = 0;
    while (i + 3 < length) {
        size_t nal_offset = 0;
        if (data[i] == 0x00 && data[i + 1] == 0x00) {
            if (data[i + 2] == 0x01) {
                nal_offset = i + 3;
            } else if (i + 4 < length && data[i + 2] == 0x00 && data[i + 3] == 0x01) {
                nal_offset = i + 4;
            }
        }

        if (nal_offset > 0 && nal_offset < length) {
            const uint8_t header = data[nal_offset];
            const uint8_t nal_ref_idc = (header >> 5U) & 0x03U;
            const uint8_t nal_type = header & 0x1FU;

            if (nal_type == 7U || nal_type == 8U) {
                summary.has_codec_config = true;
            } else if (nal_type == 5U) {
                summary.is_idr = true;
                saw_vcl_slice = true;
                all_vcl_disposable = false;
            } else if (nal_type >= 1U && nal_type <= 4U) {
                saw_vcl_slice = true;
                if (nal_ref_idc != 0U) {
                    all_vcl_disposable = false;
                }
            }
            i = nal_offset + 1;
        } else {
            ++i;
        }
    }

    summary.is_disposable =
        saw_vcl_slice && all_vcl_disposable && !summary.is_idr && !summary.has_codec_config;
    return summary;
}

void H264HardwareDecoder::SetOutputWindow(ANativeWindow* window) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (output_window_ == window) {
        if (window != nullptr) {
            // Caller transferred a fresh ANativeWindow_fromSurface reference; release duplicate
            ANativeWindow_release(window);
        }
        return;
    }

    ANativeWindow* old_window = output_window_;
    output_window_ = window;

    if (codec_ != nullptr) {
        if (output_window_ != nullptr) {
            const media_status_t st = AMediaCodec_setOutputSurface(codec_, output_window_);
            if (st != AMEDIA_OK) {
                __android_log_print(
                    ANDROID_LOG_WARN,
                    kTag,
                    "AMediaCodec_setOutputSurface returned %d; resetting codec",
                    static_cast<int>(st));
                ReleaseCodecLocked();
            }
        } else {
            ReleaseCodecLocked();
        }
    }

    if (old_window != nullptr) {
        ANativeWindow_release(old_window);
    }
}

void H264HardwareDecoder::ClearOutputWindow() {
    std::lock_guard<std::mutex> lock(mutex_);
    ReleaseCodecLocked();
    if (output_window_ != nullptr) {
        ANativeWindow_release(output_window_);
        output_window_ = nullptr;
    }
}

bool H264HardwareDecoder::HasOutputWindow() const noexcept {
    std::lock_guard<std::mutex> lock(mutex_);
    return output_window_ != nullptr;
}

void H264HardwareDecoder::Reset() {
    std::lock_guard<std::mutex> lock(mutex_);
    ReleaseCodecLocked();
}

void H264HardwareDecoder::ReleaseCodecLocked() {
    if (codec_ != nullptr) {
        AMediaCodec_stop(codec_);
        AMediaCodec_delete(codec_);
        codec_ = nullptr;
    }
    configured_width_ = 0;
    configured_height_ = 0;
    awaiting_keyframe_ = true;
    in_flight_frames_.store(0, std::memory_order_relaxed);
}

bool H264HardwareDecoder::ConfigureLocked(uint32_t width, uint32_t height) {
    if (output_window_ == nullptr || width == 0 || height == 0) {
        return false;
    }
    if (codec_ != nullptr && configured_width_ == width && configured_height_ == height) {
        return true;
    }

    ReleaseCodecLocked();

    codec_ = AMediaCodec_createDecoderByType(kAvcMime);
    if (codec_ == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "AMediaCodec_createDecoderByType failed");
        return false;
    }

    AMediaFormat* format = AMediaFormat_new();
    AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, kAvcMime);
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, static_cast<int32_t>(width));
    AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, static_cast<int32_t>(height));
    // Request hardware zero-latency realtime decode mode (API 30+ low-latency key, safe on 26+)
    AMediaFormat_setInt32(format, "low-latency", 1);
    AMediaFormat_setInt32(format, "priority", 0);
    AMediaFormat_setInt32(format, "operating-rate", 60);

    const media_status_t cfg_status =
        AMediaCodec_configure(codec_, format, output_window_, nullptr, 0);
    AMediaFormat_delete(format);

    if (cfg_status != AMEDIA_OK) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kTag,
            "AMediaCodec_configure(%ux%u) failed: %d",
            width,
            height,
            static_cast<int>(cfg_status));
        AMediaCodec_delete(codec_);
        codec_ = nullptr;
        return false;
    }

    const media_status_t start_status = AMediaCodec_start(codec_);
    if (start_status != AMEDIA_OK) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kTag,
            "AMediaCodec_start failed: %d",
            static_cast<int>(start_status));
        AMediaCodec_delete(codec_);
        codec_ = nullptr;
        return false;
    }

    configured_width_ = width;
    configured_height_ = height;
    awaiting_keyframe_ = true;
    __android_log_print(
        ANDROID_LOG_INFO, kTag, "AMediaCodec H.264 zero-copy configured (%ux%u)", width, height);
    return true;
}

bool H264HardwareDecoder::SubmitAnnexBFrame(
    const uint8_t* data,
    size_t length,
    uint32_t surface_width,
    uint32_t surface_height) {
    if (data == nullptr || length == 0) {
        return true;
    }

    const NalStreamSummary nal = InspectAnnexB(data, length);

    std::lock_guard<std::mutex> lock(mutex_);
    if (output_window_ == nullptr) {
        return false;
    }

    if (!ConfigureLocked(surface_width, surface_height)) {
        return false;
    }

    // Drain already-completed output buffers before checking queue depth
    DrainOutputBuffersLocked(/*drop_intermediate_frames=*/false);

    if (awaiting_keyframe_) {
        if (!nal.has_codec_config && !nal.is_idr) {
            // Cannot start hardware decode mid-GOP without SPS/PPS/IDR; let fallback handle if needed
            return false;
        }
        awaiting_keyframe_ = false;
    }

    const int32_t pending = in_flight_frames_.load(std::memory_order_relaxed);
    if (pending > kMaxPendingDecodeQueue && nal.is_disposable) {
        dropped_frames_.fetch_add(1, std::memory_order_relaxed);
        return true;
    }

    ssize_t in_idx = AMediaCodec_dequeueInputBuffer(codec_, 3000);
    if (in_idx < 0) {
        DrainOutputBuffersLocked(/*drop_intermediate_frames=*/true);
        in_idx = AMediaCodec_dequeueInputBuffer(codec_, 2000);
    }

    if (in_idx < 0) {
        if (nal.is_disposable) {
            dropped_frames_.fetch_add(1, std::memory_order_relaxed);
            return true;
        }
        return false;
    }

    size_t buf_capacity = 0;
    uint8_t* in_buf = AMediaCodec_getInputBuffer(codec_, static_cast<size_t>(in_idx), &buf_capacity);
    if (in_buf == nullptr || buf_capacity < length) {
        AMediaCodec_queueInputBuffer(codec_, static_cast<size_t>(in_idx), 0, 0, 0, 0);
        return false;
    }

    std::memcpy(in_buf, data, length);
    pts_counter_us_ += 16667ULL;  // Monotonic 60fps presentation timestamp

    const uint32_t flags = 0;
    const media_status_t q_rc = AMediaCodec_queueInputBuffer(
        codec_, static_cast<size_t>(in_idx), 0, length, pts_counter_us_, flags);
    if (q_rc != AMEDIA_OK) {
        __android_log_print(
            ANDROID_LOG_WARN, kTag, "AMediaCodec_queueInputBuffer failed: %d", static_cast<int>(q_rc));
        return false;
    }

    if (!nal.has_codec_config || nal.is_idr) {
        in_flight_frames_.fetch_add(1, std::memory_order_relaxed);
    }

    const bool lagging = in_flight_frames_.load(std::memory_order_relaxed) > kMaxPendingDecodeQueue;
    DrainOutputBuffersLocked(/*drop_intermediate_frames=*/lagging);
    return true;
}

void H264HardwareDecoder::DrainOutputBuffers() {
    std::lock_guard<std::mutex> lock(mutex_);
    const bool lagging = in_flight_frames_.load(std::memory_order_relaxed) > kMaxPendingDecodeQueue;
    DrainOutputBuffersLocked(lagging);
}

void H264HardwareDecoder::DrainOutputBuffersLocked(bool drop_intermediate_frames) {
    if (codec_ == nullptr) {
        return;
    }

    std::vector<size_t> ready_indices;
    AMediaCodecBufferInfo info{};

    // First poll waits briefly (1.5ms) so ultra-low-latency decoders render within the same turn
    int64_t timeout_us = 1500;
    for (;;) {
        const ssize_t out_idx = AMediaCodec_dequeueOutputBuffer(codec_, &info, timeout_us);
        timeout_us = 0;  // Subsequent polls are non-blocking

        if (out_idx >= 0) {
            ready_indices.push_back(static_cast<size_t>(out_idx));
            const int32_t prev = in_flight_frames_.fetch_sub(1, std::memory_order_relaxed);
            if (prev <= 0) {
                in_flight_frames_.store(0, std::memory_order_relaxed);
            }
        } else if (out_idx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED ||
                   out_idx == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
            continue;
        } else {
            break;
        }
    }

    if (ready_indices.empty()) {
        return;
    }

    if (ready_indices.size() > 1 && drop_intermediate_frames) {
        // Cellular burst catch-up: discard stale intermediate buffers, render only the newest
        for (size_t i = 0; i + 1 < ready_indices.size(); ++i) {
            AMediaCodec_releaseOutputBuffer(codec_, ready_indices[i], /*render=*/false);
            dropped_frames_.fetch_add(1, std::memory_order_relaxed);
        }
        AMediaCodec_releaseOutputBuffer(codec_, ready_indices.back(), /*render=*/true);
        rendered_frames_.fetch_add(1, std::memory_order_relaxed);
    } else {
        for (size_t i = 0; i < ready_indices.size(); ++i) {
            const bool render = (i + 1 == ready_indices.size());
            AMediaCodec_releaseOutputBuffer(codec_, ready_indices[i], render);
            if (render) {
                rendered_frames_.fetch_add(1, std::memory_order_relaxed);
            } else {
                dropped_frames_.fetch_add(1, std::memory_order_relaxed);
            }
        }
    }
}

}  // namespace cloudrdp
