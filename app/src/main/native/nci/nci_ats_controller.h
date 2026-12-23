#pragma once

#include <stddef.h>
#include <stdint.h>

namespace mipayhce::nci {

/**
 * Sets NCI Listen-A ATS parameters (LA_HIST_BY=0x59, LI_A_RATS_TB1=0x58, LI_A_RATS_TC1=0x5C)
 * via NFA_SetConfig from an ISO 14443-4 ATS payload starting at T0 (excluding TL).
 *
 * Supported payload modes:
 * 1. length == 0 (or ats == nullptr): Clear historical bytes and restore default TB1/TC1.
 * 2. Default header + custom historical bytes (ats[0] == 0x00):
 *    MUST use the fixed 4-byte zero prefix: `00 00 00 00 <1..15 historical bytes>`
 *    with at least one non-zero historical byte (total 5..19 bytes).
 *    Any other payload starting with 0x00 (e.g. `00 <hist>`, `00 00 <hist>`,
 *    `00 00 00 <hist>`, `00 00 00 00`, or all-zero historical bytes) is rejected (-2).
 *    Keeps Android default header (restoring TB1/TC1 if modified) and overrides only LA_HIST_BY.
 * 3. Full ISO 14443-4 ATS (ats[0] != 0x00): Applies LA_HIST_BY and any present TB1/TC1.
 *
 * Returns tNFA_STATUS (0 = OK) for primary params (LA_HIST_BY / LI_A_RATS_TB1),
 * -1 if NFA_SetConfig could not be resolved, or -2 if the ATS payload is invalid.
 */
int set_listen_a_ats(const uint8_t* ats, size_t length);

}  // namespace mipayhce::nci
