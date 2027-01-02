#pragma once

#include <stddef.h>
#include <stdint.h>

#include "nci/nci_elf_utils.h"

namespace mipayhce::nci {

using NfaSetConfigFn = uint8_t (*)(uint8_t param_id, uint8_t length, uint8_t* p_data);

/**
 * Resolves a symbol from the loaded NFC NCI stack using RTLD_DEFAULT,
 * known library names, and a dl_iterate_phdr ELF table fallback.
 */
void* resolve_nci_symbol(const char* const* candidates, size_t count);

/**
 * Resolves and caches the NFA_SetConfig symbol from the loaded NFC NCI stack
 * (libnfc-nci.so, libnqnfc-nci.so, libstnfc-nci.so, or any loaded *nfc*nci*.so).
 */
NfaSetConfigFn resolve_nfa_set_config();

}  // namespace mipayhce::nci
