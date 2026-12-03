#include "rdp_cliprdr.h"

#include <cstdlib>
#include <cstring>

namespace cloudrdp {

namespace {
constexpr const char* kUtf8Mime = "UTF8_STRING";
}  // namespace

CliprdrHandler::CliprdrHandler(RemoteTextCallback on_remote_text)
    : on_remote_text_(std::move(on_remote_text)) {
    system_clipboard_ = ClipboardCreate();
    if (system_clipboard_ != nullptr) {
        utf8_format_id_ = ClipboardRegisterFormat(system_clipboard_, kUtf8Mime);
    }
}

CliprdrHandler::~CliprdrHandler() {
    if (system_clipboard_ != nullptr) {
        ClipboardDestroy(system_clipboard_);
        system_clipboard_ = nullptr;
    }
}

void CliprdrHandler::AttachChannel(CliprdrClientContext* cliprdr) {
    if (cliprdr == nullptr) {
        return;
    }
    std::lock_guard<std::mutex> lock(mutex_);
    cliprdr_ = cliprdr;
    cliprdr_->custom = this;

    cliprdr_->MonitorReady = [](CliprdrClientContext* ctx,
                                const CLIPRDR_MONITOR_READY* mr) -> UINT {
        auto* self = static_cast<CliprdrHandler*>(ctx->custom);
        return self != nullptr ? self->OnMonitorReady(mr) : ERROR_INTERNAL_ERROR;
    };
    cliprdr_->ServerCapabilities = [](CliprdrClientContext* ctx,
                                      const CLIPRDR_CAPABILITIES* caps) -> UINT {
        auto* self = static_cast<CliprdrHandler*>(ctx->custom);
        return self != nullptr ? self->OnServerCapabilities(caps) : ERROR_INTERNAL_ERROR;
    };
    cliprdr_->ServerFormatList = [](CliprdrClientContext* ctx,
                                    const CLIPRDR_FORMAT_LIST* list) -> UINT {
        auto* self = static_cast<CliprdrHandler*>(ctx->custom);
        return self != nullptr ? self->OnServerFormatList(list) : ERROR_INTERNAL_ERROR;
    };
    cliprdr_->ServerFormatListResponse =
        [](CliprdrClientContext* /*ctx*/, const CLIPRDR_FORMAT_LIST_RESPONSE* /*resp*/) -> UINT {
        return CHANNEL_RC_OK;
    };
    cliprdr_->ServerFormatDataRequest = [](CliprdrClientContext* ctx,
                                           const CLIPRDR_FORMAT_DATA_REQUEST* req) -> UINT {
        auto* self = static_cast<CliprdrHandler*>(ctx->custom);
        return self != nullptr ? self->OnServerFormatDataRequest(req) : ERROR_INTERNAL_ERROR;
    };
    cliprdr_->ServerFormatDataResponse = [](CliprdrClientContext* ctx,
                                            const CLIPRDR_FORMAT_DATA_RESPONSE* resp) -> UINT {
        auto* self = static_cast<CliprdrHandler*>(ctx->custom);
        return self != nullptr ? self->OnServerFormatDataResponse(resp) : ERROR_INTERNAL_ERROR;
    };
}

void CliprdrHandler::DetachChannel(CliprdrClientContext* cliprdr) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (cliprdr_ == cliprdr) {
        cliprdr_ = nullptr;
    }
}

bool CliprdrHandler::PushClientUtf8TextOnWorker(const std::string& utf8_text) {
    if (!IsSyncEnabled() || system_clipboard_ == nullptr) {
        return true;
    }

    ClipboardLock(system_clipboard_);
    if (utf8_text.empty()) {
        ClipboardEmpty(system_clipboard_);
        has_local_text_ = false;
    } else {
        ClipboardSetData(
            system_clipboard_,
            utf8_format_id_,
            utf8_text.c_str(),
            static_cast<UINT32>(utf8_text.size() + 1U));
        has_local_text_ = true;
    }
    ClipboardUnlock(system_clipboard_);

    std::lock_guard<std::mutex> lock(mutex_);
    if (cliprdr_ == nullptr) {
        return true;
    }
    return SendClientFormatList() == CHANNEL_RC_OK;
}

UINT CliprdrHandler::SendClientCapabilities() {
    if (cliprdr_ == nullptr || cliprdr_->ClientCapabilities == nullptr) {
        return ERROR_INVALID_PARAMETER;
    }
    CLIPRDR_GENERAL_CAPABILITY_SET general_caps{};
    general_caps.capabilitySetType = CB_CAPSTYPE_GENERAL;
    general_caps.capabilitySetLength = 12;
    general_caps.version = CB_CAPS_VERSION_2;
    general_caps.generalFlags = CB_USE_LONG_FORMAT_NAMES;

    CLIPRDR_CAPABILITIES caps{};
    caps.cCapabilitiesSets = 1;
    caps.capabilitySets = reinterpret_cast<CLIPRDR_CAPABILITY_SET*>(&general_caps);
    return cliprdr_->ClientCapabilities(cliprdr_, &caps);
}

UINT CliprdrHandler::SendClientFormatList() {
    if (cliprdr_ == nullptr || cliprdr_->ClientFormatList == nullptr) {
        return ERROR_INVALID_PARAMETER;
    }

    CLIPRDR_FORMAT formats[2]{};
    UINT32 count = 0;
    if (has_local_text_ && IsSyncEnabled()) {
        formats[count++].formatId = CF_UNICODETEXT;
        formats[count++].formatId = CF_TEXT;
    }

    CLIPRDR_FORMAT_LIST list{};
    list.common.msgType = CB_FORMAT_LIST;
    list.common.msgFlags = 0;
    list.numFormats = count;
    list.formats = count > 0 ? formats : nullptr;
    return cliprdr_->ClientFormatList(cliprdr_, &list);
}

UINT CliprdrHandler::OnMonitorReady(const CLIPRDR_MONITOR_READY* /*monitor_ready*/) {
    std::lock_guard<std::mutex> lock(mutex_);
    const UINT rc = SendClientCapabilities();
    if (rc != CHANNEL_RC_OK) {
        return rc;
    }
    return SendClientFormatList();
}

UINT CliprdrHandler::OnServerCapabilities(const CLIPRDR_CAPABILITIES* /*capabilities*/) {
    return CHANNEL_RC_OK;
}

UINT CliprdrHandler::OnServerFormatList(const CLIPRDR_FORMAT_LIST* format_list) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (cliprdr_ == nullptr || format_list == nullptr) {
        return ERROR_INVALID_PARAMETER;
    }

    CLIPRDR_FORMAT_LIST_RESPONSE ack{};
    ack.common.msgType = CB_FORMAT_LIST_RESPONSE;
    ack.common.msgFlags = CB_RESPONSE_OK;
    ack.common.dataLen = 0;
    if (cliprdr_->ClientFormatListResponse != nullptr) {
        const UINT rc = cliprdr_->ClientFormatListResponse(cliprdr_, &ack);
        if (rc != CHANNEL_RC_OK) {
            return rc;
        }
    }

    if (!IsSyncEnabled()) {
        return CHANNEL_RC_OK;
    }

    UINT32 chosen_format = 0;
    for (UINT32 i = 0; i < format_list->numFormats; ++i) {
        const UINT32 fid = format_list->formats[i].formatId;
        if (fid == CF_UNICODETEXT) {
            chosen_format = CF_UNICODETEXT;
            break;
        }
        if (fid == CF_TEXT && chosen_format == 0) {
            chosen_format = CF_TEXT;
        }
    }

    if (chosen_format != 0 && cliprdr_->ClientFormatDataRequest != nullptr) {
        requested_server_format_ = chosen_format;
        CLIPRDR_FORMAT_DATA_REQUEST req{};
        req.common.msgType = CB_FORMAT_DATA_REQUEST;
        req.common.msgFlags = 0;
        req.requestedFormatId = chosen_format;
        return cliprdr_->ClientFormatDataRequest(cliprdr_, &req);
    }

    return CHANNEL_RC_OK;
}

UINT CliprdrHandler::OnServerFormatDataRequest(const CLIPRDR_FORMAT_DATA_REQUEST* request) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (cliprdr_ == nullptr || request == nullptr || cliprdr_->ClientFormatDataResponse == nullptr) {
        return ERROR_INVALID_PARAMETER;
    }

    CLIPRDR_FORMAT_DATA_RESPONSE resp{};
    resp.common.msgType = CB_FORMAT_DATA_RESPONSE;

    if (!IsSyncEnabled() || system_clipboard_ == nullptr) {
        resp.common.msgFlags = CB_RESPONSE_FAIL;
        resp.common.dataLen = 0;
        resp.requestedFormatData = nullptr;
        return cliprdr_->ClientFormatDataResponse(cliprdr_, &resp);
    }

    UINT32 size = 0;
    ClipboardLock(system_clipboard_);
    auto* data = static_cast<BYTE*>(
        ClipboardGetData(system_clipboard_, request->requestedFormatId, &size));
    ClipboardUnlock(system_clipboard_);

    if (data != nullptr && size > 0) {
        resp.common.msgFlags = CB_RESPONSE_OK;
        resp.common.dataLen = size;
        resp.requestedFormatData = data;
    } else {
        resp.common.msgFlags = CB_RESPONSE_FAIL;
        resp.common.dataLen = 0;
        resp.requestedFormatData = nullptr;
    }

    const UINT rc = cliprdr_->ClientFormatDataResponse(cliprdr_, &resp);
    std::free(data);
    return rc;
}

UINT CliprdrHandler::OnServerFormatDataResponse(const CLIPRDR_FORMAT_DATA_RESPONSE* response) {
    if (response == nullptr || (response->common.msgFlags & CB_RESPONSE_OK) == 0 ||
        response->requestedFormatData == nullptr || response->common.dataLen == 0) {
        return CHANNEL_RC_OK;
    }

    if (!IsSyncEnabled() || system_clipboard_ == nullptr) {
        return CHANNEL_RC_OK;
    }

    UINT32 src_format = 0;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        src_format = requested_server_format_;
        requested_server_format_ = 0;
    }
    if (src_format == 0) {
        return CHANNEL_RC_OK;
    }

    UINT32 utf8_size = 0;
    char* utf8_ptr = nullptr;

    ClipboardLock(system_clipboard_);
    if (ClipboardSetData(
            system_clipboard_, src_format, response->requestedFormatData, response->common.dataLen)) {
        utf8_ptr = static_cast<char*>(
            ClipboardGetData(system_clipboard_, utf8_format_id_, &utf8_size));
    }
    ClipboardUnlock(system_clipboard_);

    if (utf8_ptr != nullptr && utf8_size > 0) {
        const size_t str_len = strnlen(utf8_ptr, utf8_size);
        std::string text(utf8_ptr, str_len);
        std::free(utf8_ptr);
        if (!text.empty() && on_remote_text_) {
            on_remote_text_(text);
        }
    } else {
        std::free(utf8_ptr);
    }

    return CHANNEL_RC_OK;
}

}  // namespace cloudrdp
