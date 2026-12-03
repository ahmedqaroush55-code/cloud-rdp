#ifndef CLOUD_RDP_CLIPRDR_H
#define CLOUD_RDP_CLIPRDR_H

#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string>
#include <vector>

extern "C" {
#include <freerdp/client/cliprdr.h>
#include <winpr/clipboard.h>
}

namespace cloudrdp {

/**
 * Bidirectional UTF-8 clipboard virtual channel (`CLIPRDR`) handler.
 * Supports instant privacy pause (`SetSyncEnabled(false)`) to block clipboard reads/writes
 * when handling sensitive passwords or keys.
 */
class CliprdrHandler {
public:
    using RemoteTextCallback = std::function<void(const std::string&)>;

    explicit CliprdrHandler(RemoteTextCallback on_remote_text);
    ~CliprdrHandler();

    CliprdrHandler(const CliprdrHandler&) = delete;
    CliprdrHandler& operator=(const CliprdrHandler&) = delete;

    void AttachChannel(CliprdrClientContext* cliprdr);
    void DetachChannel(CliprdrClientContext* cliprdr);

    void SetSyncEnabled(bool enabled) noexcept {
        sync_enabled_.store(enabled, std::memory_order_release);
    }

    bool IsSyncEnabled() const noexcept {
        return sync_enabled_.load(std::memory_order_acquire);
    }

    /**
     * Must be invoked on the FreeRDP worker thread to advertise new client UTF-8 text to Windows.
     */
    bool PushClientUtf8TextOnWorker(const std::string& utf8_text);

private:
    UINT OnMonitorReady(const CLIPRDR_MONITOR_READY* monitor_ready);
    UINT OnServerCapabilities(const CLIPRDR_CAPABILITIES* capabilities);
    UINT OnServerFormatList(const CLIPRDR_FORMAT_LIST* format_list);
    UINT OnServerFormatDataRequest(const CLIPRDR_FORMAT_DATA_REQUEST* request);
    UINT OnServerFormatDataResponse(const CLIPRDR_FORMAT_DATA_RESPONSE* response);

    UINT SendClientCapabilities();
    UINT SendClientFormatList();

    RemoteTextCallback on_remote_text_;
    wClipboard* system_clipboard_ = nullptr;
    UINT32 utf8_format_id_ = 0;

    std::mutex mutex_;
    CliprdrClientContext* cliprdr_ = nullptr;
    UINT32 requested_server_format_ = 0;
    bool has_local_text_ = false;
    std::atomic<bool> sync_enabled_{true};
};

}  // namespace cloudrdp

#endif  // CLOUD_RDP_CLIPRDR_H
