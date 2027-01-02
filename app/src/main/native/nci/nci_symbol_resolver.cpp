#include "nci/nci_symbol_resolver.h"

#include <android/log.h>
#include <dlfcn.h>

#include <atomic>
#include <mutex>

#include "nci/nci_elf_utils.h"

#define LOG_TAG "MiPayHCE-NCI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace mipayhce::nci {
namespace {

std::mutex g_resolve_mutex;
std::atomic<NfaSetConfigFn> g_cached_fn{nullptr};

constexpr const char* kNfaSetConfigSymbols[] = {
    "_Z13NFA_SetConfighhPh",
    "NFA_SetConfig",
};

constexpr const char* kCandidateLibs[] = {
    "libsn100nfc-nci-v1.so",
    "libsn100nfc-nci.so",
    "libnfc-nci.so",
    "libnqnfc-nci.so",
    "libstnfc-nci.so",
    "libtmsnfc-nci.so",
};

}  // namespace

void* resolve_nci_symbol(const char* const* candidates, size_t count) {
    if (candidates == nullptr || count == 0) return nullptr;

    // 1. Try RTLD_DEFAULT
    for (size_t i = 0; i < count; ++i) {
        const char* sym = candidates[i];
        if (sym == nullptr) continue;
        if (void* ptr = dlsym(RTLD_DEFAULT, sym)) {
            LOGI("Resolved %s via RTLD_DEFAULT at %p", sym, ptr);
            return ptr;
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
        for (size_t i = 0; i < count; ++i) {
            const char* sym = candidates[i];
            if (sym == nullptr) continue;
            if (void* ptr = dlsym(handle, sym)) {
                LOGI("Resolved %s via dlopen(%s) at %p", sym, lib, ptr);
                return ptr;
            }
        }
    }

    // 3. Fallback: walk loaded ELF headers in memory via dl_iterate_phdr
    // (works for APK-embedded .so mapped at non-zero offsets and bypasses linker namespaces)
    return resolve_symbol_via_phdr(candidates, count);
}

NfaSetConfigFn resolve_nfa_set_config() {
    if (auto cached = g_cached_fn.load(std::memory_order_acquire)) {
        return cached;
    }

    std::lock_guard<std::mutex> lock(g_resolve_mutex);
    if (auto cached = g_cached_fn.load(std::memory_order_relaxed)) {
        return cached;
    }

    void* ptr = resolve_nci_symbol(
        kNfaSetConfigSymbols,
        sizeof(kNfaSetConfigSymbols) / sizeof(kNfaSetConfigSymbols[0])
    );
    if (ptr != nullptr) {
        auto fn = reinterpret_cast<NfaSetConfigFn>(ptr);
        g_cached_fn.store(fn, std::memory_order_release);
        return fn;
    }

    LOGE("Failed to resolve NFA_SetConfig symbol in current process");
    return nullptr;
}

}  // namespace mipayhce::nci
