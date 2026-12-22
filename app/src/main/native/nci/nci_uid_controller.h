#pragma once

#include <stddef.h>
#include <stdint.h>

namespace mipayhce::nci {

/**
 * Sets NCI Listen-A NFCID1 (param 0x33) via NFA_SetConfig.
 * Pass length == 0 (or uid == nullptr) to restore standard Android/NCI random UID.
 * Valid custom UID lengths are 4, 7, or 10 bytes.
 *
 * Returns tNFA_STATUS (0 = OK), -1 if NFA_SetConfig could not be resolved,
 * or -2 if length is invalid.
 */
int set_listen_a_uid(const uint8_t* uid, size_t length);

}  // namespace mipayhce::nci
