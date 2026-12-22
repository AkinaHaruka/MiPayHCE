#include "nci/nci_symbol_resolver.h"

#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <link.h>
#include <stdint.h>
#include <string.h>

#include <atomic>
#include <mutex>

#define LOG_TAG "MiPayHCE-NCI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace mipayhce::nci {
namespace {

std::mutex g_resolve_mutex;
std::atomic<NfaSetConfigFn> g_cached_fn{nullptr};

constexpr const char* kCandidateSymbols[] = {
    "_Z13NFA_SetConfighhPh",
    "NFA_SetConfig",
};

constexpr const char* kCandidateLibs[] = {
    "libsn100nfc-nci-v1.so",
    "libsn100nfc-nci.so",
    "libnfc-nci.so",
    "libnqnfc-nci.so",
    "libstnfc-nci.so",
};

uint32_t gnu_hash(const char* name) {
    uint32_t h = 5381;
    for (const auto* s = reinterpret_cast<const unsigned char*>(name); *s != '\0'; ++s) {
        h = (h << 5) + h + *s;
    }
    return h;
}

uintptr_t resolve_dt_ptr(uintptr_t dlpi_addr, uintptr_t ptr) {
    if (ptr == 0) return 0;
    return (ptr < dlpi_addr) ? (dlpi_addr + ptr) : ptr;
}

NfaSetConfigFn lookup_gnu_hash(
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
            auto fn = reinterpret_cast<NfaSetConfigFn>(dlpi_addr + sym.st_value);
            LOGI("Resolved %s in %s via DT_GNU_HASH at %p", target, dlpi_name, fn);
            return fn;
        }
        if ((chain_val & 1u) != 0) break;
    }
    return nullptr;
}

NfaSetConfigFn lookup_sysv_hash(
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
            auto fn = reinterpret_cast<NfaSetConfigFn>(dlpi_addr + sym.st_value);
            LOGI("Resolved %s in %s via DT_HASH at %p", target, dlpi_name, fn);
            return fn;
        }
    }
    return nullptr;
}

struct PhdrSearchCtx {
    NfaSetConfigFn result = nullptr;
};

int phdr_callback(struct dl_phdr_info* info, size_t /*size*/, void* data) {
    auto* ctx = static_cast<PhdrSearchCtx*>(data);
    const char* name = info->dlpi_name;
    if (name == nullptr || name[0] == '\0') return 0;
    if (strstr(name, "mipayhce") != nullptr) return 0;
    if (strstr(name, "nfc") == nullptr || strstr(name, "nci") == nullptr) return 0;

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

    for (const ElfW(Dyn)* d = dyn; d->d_tag != DT_NULL; ++d) {
        switch (d->d_tag) {
            case DT_SYMTAB:
                symtab_ptr = resolve_dt_ptr(info->dlpi_addr, d->d_un.d_ptr);
                break;
            case DT_STRTAB:
                strtab_ptr = resolve_dt_ptr(info->dlpi_addr, d->d_un.d_ptr);
                break;
            case DT_GNU_HASH:
                gnu_hash_ptr = resolve_dt_ptr(info->dlpi_addr, d->d_un.d_ptr);
                break;
            case DT_HASH:
                sysv_hash_ptr = resolve_dt_ptr(info->dlpi_addr, d->d_un.d_ptr);
                break;
            default:
                break;
        }
    }
    if (symtab_ptr == 0 || strtab_ptr == 0) return 0;

    const auto* symtab = reinterpret_cast<const ElfW(Sym)*>(symtab_ptr);
    const char* strtab = reinterpret_cast<const char*>(strtab_ptr);

    for (const char* target : kCandidateSymbols) {
        if (gnu_hash_ptr != 0) {
            if (auto fn = lookup_gnu_hash(
                    info->dlpi_addr,
                    reinterpret_cast<const uint32_t*>(gnu_hash_ptr),
                    symtab,
                    strtab,
                    target,
                    name)) {
                ctx->result = fn;
                return 1;
            }
        }
        if (sysv_hash_ptr != 0) {
            if (auto fn = lookup_sysv_hash(
                    info->dlpi_addr,
                    reinterpret_cast<const uint32_t*>(sysv_hash_ptr),
                    symtab,
                    strtab,
                    target,
                    name)) {
                ctx->result = fn;
                return 1;
            }
        }
    }
    return 0;
}

NfaSetConfigFn resolve_from_phdr() {
    PhdrSearchCtx ctx;
    dl_iterate_phdr(phdr_callback, &ctx);
    return ctx.result;
}

}  // namespace

NfaSetConfigFn resolve_nfa_set_config() {
    if (auto cached = g_cached_fn.load(std::memory_order_acquire)) {
        return cached;
    }

    std::lock_guard<std::mutex> lock(g_resolve_mutex);
    if (auto cached = g_cached_fn.load(std::memory_order_relaxed)) {
        return cached;
    }

    // 1. Try RTLD_DEFAULT
    for (const char* sym : kCandidateSymbols) {
        if (void* ptr = dlsym(RTLD_DEFAULT, sym)) {
            auto fn = reinterpret_cast<NfaSetConfigFn>(ptr);
            LOGI("Resolved %s via RTLD_DEFAULT at %p", sym, ptr);
            g_cached_fn.store(fn, std::memory_order_release);
            return fn;
        }
    }

    // 2. Try dlopen on known NFC NCI library names
    for (const char* lib : kCandidateLibs) {
        void* handle = dlopen(lib, RTLD_NOLOAD | RTLD_NOW);
        if (!handle) {
            handle = dlopen(lib, RTLD_LAZY);
        }
        if (!handle) {
            continue;
        }
        for (const char* sym : kCandidateSymbols) {
            if (void* ptr = dlsym(handle, sym)) {
                auto fn = reinterpret_cast<NfaSetConfigFn>(ptr);
                LOGI("Resolved %s via dlopen(%s) at %p", sym, lib, ptr);
                g_cached_fn.store(fn, std::memory_order_release);
                return fn;
            }
        }
    }

    // 3. Fallback: walk loaded ELF headers in memory via dl_iterate_phdr
    // (works for APK-embedded .so mapped at non-zero offsets and bypasses linker namespaces)
    if (auto fn = resolve_from_phdr()) {
        g_cached_fn.store(fn, std::memory_order_release);
        return fn;
    }

    LOGE("Failed to resolve NFA_SetConfig symbol in current process");
    return nullptr;
}

}  // namespace mipayhce::nci
