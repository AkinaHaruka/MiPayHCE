#include "nci/nci_elf_utils.h"

#include <android/log.h>
#include <elf.h>
#include <stdio.h>
#include <string.h>

#define LOG_TAG "MiPayHCE-NCI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace mipayhce::nci {
namespace {

uint32_t gnu_hash(const char* name) {
    uint32_t h = 5381;
    for (const auto* s = reinterpret_cast<const unsigned char*>(name); *s != '\0'; ++s) {
        h = (h << 5) + h + *s;
    }
    return h;
}

void* lookup_gnu_hash(
    uintptr_t dlpi_addr,
    const uint32_t* gnu_hash_tab,
    const ElfW(Sym)* symtab,
    const char* strtab,
    const char* target,
    const char* dlpi_name
) {
    const uint32_t nbuckets = gnu_hash_tab[0];
    const uint32_t symoffset = gnu_hash_tab[1];
    const uint32_t bloom_size = gnu_hash_tab[2];
    if (nbuckets == 0) return nullptr;

    const auto* bloom = reinterpret_cast<const ElfW(Addr)*>(gnu_hash_tab + 4);
    const auto* buckets = reinterpret_cast<const uint32_t*>(bloom + bloom_size);
    const uint32_t* chains = buckets + nbuckets;

    const uint32_t h = gnu_hash(target);
    uint32_t symidx = buckets[h % nbuckets];
    if (symidx < symoffset) return nullptr;

    for (;; ++symidx) {
        const ElfW(Sym)& sym = symtab[symidx];
        const uint32_t chain_val = chains[symidx - symoffset];
        if ((chain_val | 1u) == (h | 1u) &&
            sym.st_shndx != SHN_UNDEF &&
            sym.st_value != 0 &&
            strcmp(strtab + sym.st_name, target) == 0) {
            void* ptr = reinterpret_cast<void*>(dlpi_addr + sym.st_value);
            LOGI("Resolved %s in %s via DT_GNU_HASH at %p", target, dlpi_name, ptr);
            return ptr;
        }
        if ((chain_val & 1u) != 0) break;
    }
    return nullptr;
}

void* lookup_sysv_hash(
    uintptr_t dlpi_addr,
    const uint32_t* hash_tab,
    const ElfW(Sym)* symtab,
    const char* strtab,
    const char* target,
    const char* dlpi_name
) {
    const uint32_t nchain = hash_tab[1];
    for (uint32_t i = 0; i < nchain; ++i) {
        const ElfW(Sym)& sym = symtab[i];
        if (sym.st_shndx == SHN_UNDEF || sym.st_value == 0) {
            continue;
        }
        if (strcmp(strtab + sym.st_name, target) == 0) {
            void* ptr = reinterpret_cast<void*>(dlpi_addr + sym.st_value);
            LOGI("Resolved %s in %s via DT_HASH at %p", target, dlpi_name, ptr);
            return ptr;
        }
    }
    return nullptr;
}

struct PhdrSearchCtx {
    const char* const* candidates = nullptr;
    size_t count = 0;
    void* result = nullptr;
};

int phdr_symbol_callback(struct dl_phdr_info* info, size_t /*size*/, void* data) {
    auto* ctx = static_cast<PhdrSearchCtx*>(data);
    if (!is_candidate_nci_lib_name(info->dlpi_name)) return 0;

    const ElfW(Dyn)* dyn = nullptr;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = reinterpret_cast<const ElfW(Dyn)*>(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (dyn == nullptr) return 0;

    uintptr_t symtab_ptr = 0;
    uintptr_t strtab_ptr = 0;
    uintptr_t gnu_hash_ptr = 0;
    uintptr_t sysv_hash_ptr = 0;
    extract_dynamic_tables(info->dlpi_addr, dyn, &symtab_ptr, &strtab_ptr, &gnu_hash_ptr, &sysv_hash_ptr);

    if (void* ptr = lookup_in_tables(
            info->dlpi_addr,
            info->dlpi_name,
            symtab_ptr,
            strtab_ptr,
            gnu_hash_ptr,
            sysv_hash_ptr,
            ctx->candidates,
            ctx->count)) {
        ctx->result = ptr;
        return 1;
    }
    return 0;
}

struct PhdrLibSearchCtx {
    NciLibraryInfo* out = nullptr;
    const char* const* required_symbols = nullptr;
    size_t required_count = 0;
    bool found = false;
};

int phdr_library_callback(struct dl_phdr_info* info, size_t /*size*/, void* data) {
    auto* ctx = static_cast<PhdrLibSearchCtx*>(data);
    if (!is_candidate_nci_lib_name(info->dlpi_name)) return 0;

    const ElfW(Dyn)* dyn = nullptr;
    uintptr_t relro_start = 0;
    uintptr_t relro_end = 0;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        const ElfW(Phdr)& phdr = info->dlpi_phdr[i];
        if (phdr.p_type == PT_DYNAMIC) {
            dyn = reinterpret_cast<const ElfW(Dyn)*>(info->dlpi_addr + phdr.p_vaddr);
        } else if (phdr.p_type == PT_GNU_RELRO) {
            relro_start = info->dlpi_addr + phdr.p_vaddr;
            relro_end = relro_start + phdr.p_memsz;
        }
    }
    if (dyn == nullptr) return 0;

    if (ctx->required_symbols != nullptr && ctx->required_count > 0) {
        uintptr_t symtab_ptr = 0;
        uintptr_t strtab_ptr = 0;
        uintptr_t gnu_hash_ptr = 0;
        uintptr_t sysv_hash_ptr = 0;
        extract_dynamic_tables(info->dlpi_addr, dyn, &symtab_ptr, &strtab_ptr, &gnu_hash_ptr, &sysv_hash_ptr);
        if (lookup_in_tables(
                info->dlpi_addr,
                info->dlpi_name,
                symtab_ptr,
                strtab_ptr,
                gnu_hash_ptr,
                sysv_hash_ptr,
                ctx->required_symbols,
                ctx->required_count) == nullptr) {
            return 0;
        }
    } else if (strstr(info->dlpi_name, "jni") != nullptr) {
        return 0;
    }

    ctx->out->base_addr = info->dlpi_addr;
    ctx->out->dynamic = dyn;
    ctx->out->relro_start = relro_start;
    ctx->out->relro_end = relro_end;
    snprintf(ctx->out->name, sizeof(ctx->out->name), "%s", info->dlpi_name);
    ctx->found = true;
    return 1;
}

}  // namespace

bool is_candidate_nci_lib_name(const char* name) {
    if (name == nullptr || name[0] == '\0') return false;
    if (strstr(name, "mipayhce") != nullptr) return false;
    return strstr(name, "nfc") != nullptr && strstr(name, "nci") != nullptr;
}

void extract_dynamic_tables(
    uintptr_t dlpi_addr,
    const ElfW(Dyn)* dyn,
    uintptr_t* symtab_ptr,
    uintptr_t* strtab_ptr,
    uintptr_t* gnu_hash_ptr,
    uintptr_t* sysv_hash_ptr
) {
    *symtab_ptr = 0;
    *strtab_ptr = 0;
    *gnu_hash_ptr = 0;
    *sysv_hash_ptr = 0;
    for (const ElfW(Dyn)* d = dyn; d->d_tag != DT_NULL; ++d) {
        switch (d->d_tag) {
            case DT_SYMTAB:
                *symtab_ptr = resolve_dt_ptr(dlpi_addr, d->d_un.d_ptr);
                break;
            case DT_STRTAB:
                *strtab_ptr = resolve_dt_ptr(dlpi_addr, d->d_un.d_ptr);
                break;
            case DT_GNU_HASH:
                *gnu_hash_ptr = resolve_dt_ptr(dlpi_addr, d->d_un.d_ptr);
                break;
            case DT_HASH:
                *sysv_hash_ptr = resolve_dt_ptr(dlpi_addr, d->d_un.d_ptr);
                break;
            default:
                break;
        }
    }
}

void* lookup_in_tables(
    uintptr_t dlpi_addr,
    const char* name,
    uintptr_t symtab_ptr,
    uintptr_t strtab_ptr,
    uintptr_t gnu_hash_ptr,
    uintptr_t sysv_hash_ptr,
    const char* const* candidates,
    size_t count
) {
    if (symtab_ptr == 0 || strtab_ptr == 0) return nullptr;
    const auto* symtab = reinterpret_cast<const ElfW(Sym)*>(symtab_ptr);
    const char* strtab = reinterpret_cast<const char*>(strtab_ptr);
    for (size_t i = 0; i < count; ++i) {
        const char* target = candidates[i];
        if (target == nullptr) continue;
        if (gnu_hash_ptr != 0) {
            if (void* ptr = lookup_gnu_hash(
                    dlpi_addr,
                    reinterpret_cast<const uint32_t*>(gnu_hash_ptr),
                    symtab,
                    strtab,
                    target,
                    name)) {
                return ptr;
            }
        }
        if (sysv_hash_ptr != 0) {
            if (void* ptr = lookup_sysv_hash(
                    dlpi_addr,
                    reinterpret_cast<const uint32_t*>(sysv_hash_ptr),
                    symtab,
                    strtab,
                    target,
                    name)) {
                return ptr;
            }
        }
    }
    return nullptr;
}

void* resolve_symbol_via_phdr(const char* const* candidates, size_t count) {
    if (candidates == nullptr || count == 0) return nullptr;
    PhdrSearchCtx ctx;
    ctx.candidates = candidates;
    ctx.count = count;
    dl_iterate_phdr(phdr_symbol_callback, &ctx);
    return ctx.result;
}

bool find_nci_library(
    NciLibraryInfo* out,
    const char* const* required_symbols,
    size_t required_count
) {
    if (out == nullptr) return false;
    *out = NciLibraryInfo{};
    PhdrLibSearchCtx ctx;
    ctx.out = out;
    ctx.required_symbols = required_symbols;
    ctx.required_count = required_count;
    dl_iterate_phdr(phdr_library_callback, &ctx);
    return ctx.found;
}

}  // namespace mipayhce::nci
