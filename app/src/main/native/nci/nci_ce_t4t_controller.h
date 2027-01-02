#pragma once

namespace mipayhce::nci {

/**
 * Controls whether ce_select_t4t() pre-sets CE_T4T_STATUS_WILDCARD_AID_SELECTED (0x40)
 * so that non-SELECT-AID first APDUs (e.g. SELECT MF 00 A4 00 00 02 3F 00) bypass
 * libnfc-nci's 6986 rejection and are forwarded to HostEmulationManager.
 *
 * Returns:
 *   0  on success (hook installed and flag updated, or disabled cleanly)
 *  -1  if libnfc-nci library or required symbols could not be located
 *  -2  if ce_select_t4t JUMP_SLOT relocation was not found in DT_JMPREL
 *  -3  if mprotect failed on the GOT page
 */
int set_ce_t4t_wildcard_preselect(bool enabled);

}  // namespace mipayhce::nci
