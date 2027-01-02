#pragma once

#include <stddef.h>
#include <stdint.h>

#include "nci/nci_elf_utils.h"

namespace mipayhce::nci {

/**
 * Finds the GOT slot address for the first matching symbol name in DT_JMPREL.
 * Returns 0 if no matching JUMP_SLOT relocation is found.
 */
uintptr_t find_jump_slot(
    const NciLibraryInfo& lib,
    const char* const* symbol_names,
    size_t symbol_count
);

/**
 * Atomically patches a GOT slot while respecting page alignment and PT_GNU_RELRO.
 *
 * Returns:
 *   0  on success (or if the slot already contains replacement)
 *  -2  if got_addr is 0 or currently holds null
 *  -3  if mprotect fails on the GOT page
 */
int patch_got_slot(
    const NciLibraryInfo& lib,
    uintptr_t got_addr,
    void* replacement,
    void** out_original
);

}  // namespace mipayhce::nci
