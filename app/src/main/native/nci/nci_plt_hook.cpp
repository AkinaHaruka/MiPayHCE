#include "nci/nci_plt_hook.h"

#include <android/log.h>
#include <elf.h>
#include <errno.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#define LOG_TAG "MiPayHCE-NCI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace mipayhce::nci {
namespace {

bool is_symbol_match(const char* sym_name, const char* const* symbol_names, size_t symbol_count) {
    if (sym_name == nullptr || symbol_names == nullptr) return false;
    for (size_t i = 0; i < symbol_count; ++i) {
        if (symbol_names[i] != nullptr && strcmp(sym_name, symbol_names[i]) == 0) {
            return true;
        }
    }
    return false;
}

bool is_jump_slot_type(unsigned long r_type) {
#if defined(__aarch64__)
    return r_type == R_AARCH64_JUMP_SLOT;
#elif defined(__arm__)
    return r_type == R_ARM_JUMP_SLOT;
#elif defined(__x86_64__)
    return r_type == R_X86_64_JUMP_SLOT;
#elif defined(__i386__)
    return r_type == R_386_JUMP_SLOT;
#else
    (void)r_type;
    return false;
#endif
}

uintptr_t get_rel_sym_index(const ElfW(Addr) r_info) {
#if defined(__LP64__)
    return static_cast<uintptr_t>(ELF64_R_SYM(r_info));
#else
    return static_cast<uintptr_t>(ELF32_R_SYM(r_info));
#endif
}

unsigned long get_rel_type(const ElfW(Addr) r_info) {
#if defined(__LP64__)
    return static_cast<unsigned long>(ELF64_R_TYPE(r_info));
#else
    return static_cast<unsigned long>(ELF32_R_TYPE(r_info));
#endif
}

}  // namespace

uintptr_t find_jump_slot(
    const NciLibraryInfo& lib,
    const char* const* symbol_names,
    size_t symbol_count
) {
    if (lib.dynamic == nullptr || symbol_names == nullptr || symbol_count == 0) {
        return 0;
    }

    uintptr_t symtab_ptr = 0;
    uintptr_t strtab_ptr = 0;
    uintptr_t jmprel_ptr = 0;
    size_t pltrelsz = 0;
    ElfW(Sxword) pltrel = 0;

    for (const ElfW(Dyn)* d = lib.dynamic; d->d_tag != DT_NULL; ++d) {
        switch (d->d_tag) {
            case DT_SYMTAB:
                symtab_ptr = resolve_dt_ptr(lib.base_addr, d->d_un.d_ptr);
                break;
            case DT_STRTAB:
                strtab_ptr = resolve_dt_ptr(lib.base_addr, d->d_un.d_ptr);
                break;
            case DT_JMPREL:
                jmprel_ptr = resolve_dt_ptr(lib.base_addr, d->d_un.d_ptr);
                break;
            case DT_PLTRELSZ:
                pltrelsz = static_cast<size_t>(d->d_un.d_val);
                break;
            case DT_PLTREL:
                pltrel = static_cast<ElfW(Sxword)>(d->d_un.d_val);
                break;
            default:
                break;
        }
    }

    if (symtab_ptr == 0 || strtab_ptr == 0 || jmprel_ptr == 0 || pltrelsz == 0) {
        return 0;
    }

    const auto* symtab = reinterpret_cast<const ElfW(Sym)*>(symtab_ptr);
    const char* strtab = reinterpret_cast<const char*>(strtab_ptr);

    if (pltrel == DT_RELA) {
        const size_t count = pltrelsz / sizeof(ElfW(Rela));
        const auto* rels = reinterpret_cast<const ElfW(Rela)*>(jmprel_ptr);
        for (size_t i = 0; i < count; ++i) {
            if (!is_jump_slot_type(get_rel_type(rels[i].r_info))) continue;
            const uintptr_t sym_idx = get_rel_sym_index(rels[i].r_info);
            if (is_symbol_match(strtab + symtab[sym_idx].st_name, symbol_names, symbol_count)) {
                return lib.base_addr + static_cast<uintptr_t>(rels[i].r_offset);
            }
        }
    } else if (pltrel == DT_REL) {
        const size_t count = pltrelsz / sizeof(ElfW(Rel));
        const auto* rels = reinterpret_cast<const ElfW(Rel)*>(jmprel_ptr);
        for (size_t i = 0; i < count; ++i) {
            if (!is_jump_slot_type(get_rel_type(rels[i].r_info))) continue;
            const uintptr_t sym_idx = get_rel_sym_index(rels[i].r_info);
            if (is_symbol_match(strtab + symtab[sym_idx].st_name, symbol_names, symbol_count)) {
                return lib.base_addr + static_cast<uintptr_t>(rels[i].r_offset);
            }
        }
    }

    return 0;
}

int patch_got_slot(
    const NciLibraryInfo& lib,
    uintptr_t got_addr,
    void* replacement,
    void** out_original
) {
    if (got_addr == 0 || replacement == nullptr) {
        return -2;
    }

    auto** got_slot = reinterpret_cast<void**>(got_addr);
    void* cur = __atomic_load_n(got_slot, __ATOMIC_ACQUIRE);
    if (cur == nullptr) {
        LOGE("GOT slot at %p is null in %s", got_slot, lib.name);
        return -2;
    }
    if (cur == replacement) {
        return 0;
    }
    if (out_original != nullptr) {
        *out_original = cur;
    }

    const size_t page_size = static_cast<size_t>(sysconf(_SC_PAGESIZE));
    const uintptr_t page_start = got_addr & ~(static_cast<uintptr_t>(page_size) - 1);
    const bool in_relro = (lib.relro_start != 0 && got_addr >= lib.relro_start && got_addr < lib.relro_end);

    if (mprotect(reinterpret_cast<void*>(page_start), page_size, PROT_READ | PROT_WRITE) != 0) {
        LOGE(
            "mprotect RW failed for GOT page 0x%lx (size=%zu): errno=%d (%s)",
            static_cast<unsigned long>(page_start),
            page_size,
            errno,
            strerror(errno)
        );
        return -3;
    }

    __atomic_store_n(got_slot, replacement, __ATOMIC_RELEASE);

    if (in_relro) {
        if (mprotect(reinterpret_cast<void*>(page_start), page_size, PROT_READ) != 0) {
            LOGE(
                "mprotect RO restore failed for GOT page 0x%lx: errno=%d (%s)",
                static_cast<unsigned long>(page_start),
                errno,
                strerror(errno)
            );
        }
    }

    return 0;
}

}  // namespace mipayhce::nci
