#include "nci/nci_ats_controller.h"

#include <android/log.h>
#include <string.h>

#include <atomic>

#include "nci/nci_params.h"
#include "nci/nci_symbol_resolver.h"

#define LOG_TAG "MiPayHCE-NCI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace mipayhce::nci {
namespace {

std::atomic<bool> g_tb1_modified{false};
std::atomic<bool> g_tc1_modified{false};

struct ParsedAts {
    bool default_header_only = false;
    bool has_tb1 = false;
    bool has_tc1 = false;
    uint8_t tb1 = 0;
    uint8_t tc1 = 0;
    const uint8_t* hist_bytes = nullptr;
    size_t hist_len = 0;
};

bool has_any_nonzero(const uint8_t* data, size_t len) {
    for (size_t i = 0; i < len; ++i) {
        if (data[i] != 0) {
            return true;
        }
    }
    return false;
}

bool parse_ats_payload(const uint8_t* ats, size_t length, ParsedAts* out) {
    if (length == 0 || length > kMaxAtsPayloadBytes) {
        LOGE("Invalid ATS payload length: %zu (expected 1..%zu)", length, kMaxAtsPayloadBytes);
        return false;
    }

    const uint8_t t0 = ats[0];

    // Mode 2: Strict fixed 4-byte all-zero header: 00 00 00 00 <1..15 non-zero historical bytes>
    if (t0 == 0) {
        bool has_zero_prefix = (length > kZeroHeaderAtsPrefixBytes);
        if (has_zero_prefix) {
            for (size_t i = 0; i < kZeroHeaderAtsPrefixBytes; ++i) {
                if (ats[i] != 0) {
                    has_zero_prefix = false;
                    break;
                }
            }
        }
        if (!has_zero_prefix) {
            LOGE("Invalid T0=0x00 ATS: fixed 4-byte '00 00 00 00' prefix + 1..%zu non-zero historical bytes required",
                 kMaxAtsHistoricalBytes);
            return false;
        }
        const size_t hist_len = length - kZeroHeaderAtsPrefixBytes;
        if (hist_len < 1 || hist_len > kMaxAtsHistoricalBytes) {
            LOGE("Invalid zero-header ATS historical bytes length: %zu (expected 1..%zu)",
                 hist_len, kMaxAtsHistoricalBytes);
            return false;
        }
        if (!has_any_nonzero(ats + kZeroHeaderAtsPrefixBytes, hist_len)) {
            LOGE("Invalid zero-header ATS: historical bytes are all zero");
            return false;
        }
        out->default_header_only = true;
        out->has_tb1 = false;
        out->has_tc1 = false;
        out->hist_bytes = ats + kZeroHeaderAtsPrefixBytes;
        out->hist_len = hist_len;
        return true;
    }

    if ((t0 & 0x80u) != 0) {
        LOGE("Invalid ATS T0=0x%02x (RFU bit7 must be 0)", static_cast<unsigned>(t0));
        return false;
    }

    size_t offset = 1;
    const bool has_ta1 = (t0 & 0x10u) != 0;
    const bool has_tb1 = (t0 & 0x20u) != 0;
    const bool has_tc1 = (t0 & 0x40u) != 0;

    uint8_t tb1 = 0;
    uint8_t tc1 = 0;

    if (has_ta1) {
        if (offset >= length) {
            LOGE("Truncated ATS: missing TA1");
            return false;
        }
        // TA1 is controlled by NFCC hardware frame/bitrate capability; skip it.
        ++offset;
    }
    if (has_tb1) {
        if (offset >= length) {
            LOGE("Truncated ATS: missing TB1");
            return false;
        }
        tb1 = ats[offset++];
    }
    if (has_tc1) {
        if (offset >= length) {
            LOGE("Truncated ATS: missing TC1");
            return false;
        }
        tc1 = ats[offset++];
    }

    const size_t hist_len = length - offset;
    if (hist_len > kMaxAtsHistoricalBytes) {
        LOGE("Invalid ATS historical bytes length: %zu (max %zu)", hist_len, kMaxAtsHistoricalBytes);
        return false;
    }

    out->default_header_only = false;
    out->has_tb1 = has_tb1;
    out->has_tc1 = has_tc1;
    out->tb1 = tb1;
    out->tc1 = tc1;
    out->hist_bytes = (hist_len > 0) ? (ats + offset) : nullptr;
    out->hist_len = hist_len;
    return true;
}

uint8_t set_param_byte(NfaSetConfigFn fn, uint8_t param_id, uint8_t value) {
    uint8_t buf = value;
    return fn(param_id, 1, &buf);
}

}  // namespace

int set_listen_a_ats(const uint8_t* ats, size_t length) {
    auto fn = resolve_nfa_set_config();
    if (!fn) {
        return -1;
    }

    if (ats == nullptr || length == 0) {
        uint8_t empty_buf[1] = {0};
        uint8_t primary_status = fn(NFC_PMID_LA_HIST_BY, 0, empty_buf);
        LOGI("NFA_SetConfig(LA_HIST_BY=0x59, len=0) -> status=0x%02x",
             static_cast<unsigned>(primary_status));

        if (g_tb1_modified.exchange(false)) {
            const uint8_t tb1_status = set_param_byte(fn, NFC_PMID_LI_A_RATS_TB1, kDefaultRatsTb1);
            LOGI("NFA_SetConfig(LI_A_RATS_TB1=0x58, val=0x%02x) -> status=0x%02x",
                 static_cast<unsigned>(kDefaultRatsTb1), static_cast<unsigned>(tb1_status));
            if (primary_status == 0) {
                primary_status = tb1_status;
            }
        }

        if (g_tc1_modified.exchange(false)) {
            const uint8_t tc1_status = set_param_byte(fn, NFC_PMID_LI_A_RATS_TC1, kDefaultRatsTc1);
            if (tc1_status == 0) {
                LOGI("NFA_SetConfig(LI_A_RATS_TC1=0x5C, val=0x%02x) -> status=0x00",
                     static_cast<unsigned>(kDefaultRatsTc1));
            } else {
                LOGW("NFA_SetConfig(LI_A_RATS_TC1=0x5C, restore val=0x%02x) -> status=0x%02x (ignored)",
                     static_cast<unsigned>(kDefaultRatsTc1), static_cast<unsigned>(tc1_status));
            }
        }

        return static_cast<int>(primary_status);
    }

    ParsedAts parsed{};
    if (!parse_ats_payload(ats, length, &parsed)) {
        return -2;
    }

    uint8_t hist_buf[kMaxAtsHistoricalBytes] = {0};
    if (parsed.hist_len > 0 && parsed.hist_bytes != nullptr) {
        memcpy(hist_buf, parsed.hist_bytes, parsed.hist_len);
    }

    const char* header_mode = parsed.default_header_only ? "default" : "custom";
    uint8_t primary_status = fn(NFC_PMID_LA_HIST_BY, static_cast<uint8_t>(parsed.hist_len), hist_buf);
    LOGI("NFA_SetConfig(LA_HIST_BY=0x59, len=%zu, header_mode=%s) -> status=0x%02x",
         parsed.hist_len, header_mode, static_cast<unsigned>(primary_status));

    if (parsed.has_tb1) {
        const uint8_t tb1_status = set_param_byte(fn, NFC_PMID_LI_A_RATS_TB1, parsed.tb1);
        LOGI("NFA_SetConfig(LI_A_RATS_TB1=0x58, val=0x%02x) -> status=0x%02x",
             static_cast<unsigned>(parsed.tb1), static_cast<unsigned>(tb1_status));
        if (tb1_status == 0) {
            g_tb1_modified.store(true);
        }
        if (primary_status == 0) {
            primary_status = tb1_status;
        }
    } else if (g_tb1_modified.exchange(false)) {
        const uint8_t tb1_status = set_param_byte(fn, NFC_PMID_LI_A_RATS_TB1, kDefaultRatsTb1);
        LOGI("NFA_SetConfig(LI_A_RATS_TB1=0x58, restore val=0x%02x) -> status=0x%02x",
             static_cast<unsigned>(kDefaultRatsTb1), static_cast<unsigned>(tb1_status));
        if (primary_status == 0) {
            primary_status = tb1_status;
        }
    }

    if (parsed.has_tc1) {
        const uint8_t tc1_status = set_param_byte(fn, NFC_PMID_LI_A_RATS_TC1, parsed.tc1);
        if (tc1_status == 0) {
            g_tc1_modified.store(true);
            LOGI("NFA_SetConfig(LI_A_RATS_TC1=0x5C, val=0x%02x) -> status=0x00",
                 static_cast<unsigned>(parsed.tc1));
        } else {
            LOGW("NFA_SetConfig(LI_A_RATS_TC1=0x5C, val=0x%02x) -> status=0x%02x (tolerated)",
                 static_cast<unsigned>(parsed.tc1), static_cast<unsigned>(tc1_status));
        }
    } else if (g_tc1_modified.exchange(false)) {
        const uint8_t tc1_status = set_param_byte(fn, NFC_PMID_LI_A_RATS_TC1, kDefaultRatsTc1);
        if (tc1_status != 0) {
            LOGW("NFA_SetConfig(LI_A_RATS_TC1=0x5C, restore val=0x%02x) -> status=0x%02x (ignored)",
                 static_cast<unsigned>(kDefaultRatsTc1), static_cast<unsigned>(tc1_status));
        }
    }

    return static_cast<int>(primary_status);
}

}  // namespace mipayhce::nci
