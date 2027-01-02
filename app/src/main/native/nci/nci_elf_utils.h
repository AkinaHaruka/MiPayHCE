#pragma once

#include <link.h>
#include <stddef.h>
#include <stdint.h>

namespace mipayhce::nci {

struct NciLibraryInfo {
    uintptr_t base_addr = 0;
    const ElfW(Dyn)* dynamic = nullptr;
    uintptr_t relro_start = 0;
    uintptr_t relro_end = 0;
    char name[256] = {0};
};

/**
 * Resolves a DT_* pointer relative to a shared library's load bias.
 */
inline uintptr_t resolve_dt_ptr(uintptr_t dlpi_addr, uintptr_t ptr) {
    if (ptr == 0) return 0;
    return (ptr < dlpi_addr) ? (dlpi_addr + ptr) : ptr;
}

/**
 * Returns true if the loaded shared object name matches an NFC NCI library
 * (excluding MiPayHCE's own native bridge).
 */
bool is_candidate_nci_lib_name(const char* name);

/**
 * Extracts dynamic symbol, string, GNU hash, and SysV hash table pointers from PT_DYNAMIC.
 */
void extract_dynamic_tables(
    uintptr_t dlpi_addr,
    const ElfW(Dyn)* dyn,
    uintptr_t* symtab_ptr,
    uintptr_t* strtab_ptr,
    uintptr_t* gnu_hash_ptr,
    uintptr_t* sysv_hash_ptr
);

/**
 * Looks up any candidate symbol name in the given dynamic tables (DT_GNU_HASH / DT_HASH).
 */
void* lookup_in_tables(
    uintptr_t dlpi_addr,
    const char* name,
    uintptr_t symtab_ptr,
    uintptr_t strtab_ptr,
    uintptr_t gnu_hash_ptr,
    uintptr_t sysv_hash_ptr,
    const char* const* candidates,
    size_t count
);

/**
 * Walks loaded ELF headers via dl_iterate_phdr to resolve a symbol from any NFC NCI library.
 */
void* resolve_symbol_via_phdr(const char* const* candidates, size_t count);

/**
 * Finds the loaded NFC NCI stack library via dl_iterate_phdr.
 * If required_symbols is non-null and required_count > 0, only matches a library
 * that defines at least one of those symbols in its dynamic symbol table.
 */
bool find_nci_library(
    NciLibraryInfo* out,
    const char* const* required_symbols = nullptr,
    size_t required_count = 0
);

}  // namespace mipayhce::nci
