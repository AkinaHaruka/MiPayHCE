#include "nci/nci_uid_controller.h"

#include <android/log.h>
#include <string.h>

#include "nci/nci_symbol_resolver.h"

#define LOG_TAG "MiPayHCE-NCI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace mipayhce::nci {

static constexpr uint8_t NFC_PMID_LA_NFCID1 = 0x33;

int set_listen_a_uid(const uint8_t* uid, size_t length) {
    if (length != 0 && length != 4 && length != 7 && length != 10) {
        LOGE("Invalid UID length: %zu (expected 0, 4, 7, or 10)", length);
        return -2;
    }

    auto fn = resolve_nfa_set_config();
    if (!fn) {
        return -1;
    }

    uint8_t buf[16] = {0};
    if (length > 0 && uid != nullptr) {
        memcpy(buf, uid, length);
    } else {
        length = 0;
    }

    const uint8_t status = fn(
        NFC_PMID_LA_NFCID1,
        static_cast<uint8_t>(length),
        buf
    );
    LOGI("NFA_SetConfig(LA_NFCID1=0x33, len=%zu) -> status=0x%02x", length, static_cast<unsigned>(status));
    return static_cast<int>(status);
}

}  // namespace mipayhce::nci
