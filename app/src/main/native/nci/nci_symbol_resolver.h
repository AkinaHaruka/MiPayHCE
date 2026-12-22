#pragma once

#include <stdint.h>

namespace mipayhce::nci {

using NfaSetConfigFn = uint8_t (*)(uint8_t param_id, uint8_t length, uint8_t* p_data);

/**
 * Resolves and caches the NFA_SetConfig symbol from the loaded NFC NCI stack
 * (libnfc-nci.so, libnqnfc-nci.so, libstnfc-nci.so, or any loaded *nfc*nci*.so).
 */
NfaSetConfigFn resolve_nfa_set_config();

}  // namespace mipayhce::nci
