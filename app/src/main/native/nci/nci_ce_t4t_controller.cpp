#include "nci/nci_ce_t4t_controller.h"

#include <android/log.h>
#include <stdint.h>

#include <atomic>
#include <mutex>

#include "nci/nci_elf_utils.h"
#include "nci/nci_plt_hook.h"
#include "nci/nci_symbol_resolver.h"

#define LOG_TAG "MiPayHCE-NCI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace mipayhce::nci {
namespace {

constexpr uint8_t kCeT4tStatusWildcardAidSelected = 0x40;
constexpr uint8_t kCeT4tStatusNdefReadOnlyMask = 0x10;
constexpr size_t kCeCbScanStartOffset = 0x20;
constexpr size_t kCeCbScanEndOffset = 0x300;

constexpr const char* kCeSelectT4tSymbols[] = {
    "_Z13ce_select_t4tv",
    "ce_select_t4t",
};

constexpr const char* kCeCbSymbols[] = {
    "ce_cb",
};

constexpr const char* kWildcardCbackSymbols[] = {
    "_Z25nfa_ce_handle_t4t_aid_evthP8tCE_DATA",
    "nfa_ce_handle_t4t_aid_evt",
};

using CeSelectT4tFn = uint8_t (*)();

std::mutex g_hook_mutex;
std::mutex g_scan_mutex;
std::atomic<bool> g_enabled{false};
std::atomic<bool> g_hook_installed{false};
std::atomic<CeSelectT4tFn> g_orig_ce_select_t4t{nullptr};
std::atomic<void*> g_ce_cb{nullptr};
std::atomic<void*> g_expected_wildcard_cback{nullptr};
std::atomic<uint8_t*> g_status_ptr{nullptr};
std::atomic<void**> g_wildcard_slot_ptr{nullptr};

void try_locate_t4t_status() {
    if (g_status_ptr.load(std::memory_order_acquire) != nullptr &&
        g_wildcard_slot_ptr.load(std::memory_order_acquire) != nullptr) {
        return;
    }

    std::lock_guard<std::mutex> lock(g_scan_mutex);
    if (g_status_ptr.load(std::memory_order_relaxed) != nullptr &&
        g_wildcard_slot_ptr.load(std::memory_order_relaxed) != nullptr) {
        return;
    }

    void* ce_cb_void = g_ce_cb.load(std::memory_order_acquire);
    void* expected = g_expected_wildcard_cback.load(std::memory_order_acquire);
    if (ce_cb_void == nullptr || expected == nullptr) {
        return;
    }

    auto* base = static_cast<uint8_t*>(ce_cb_void);
    constexpr size_t step = sizeof(void*);
    for (size_t offset = kCeCbScanStartOffset; offset + step <= kCeCbScanEndOffset; offset += step) {
        auto** slot = reinterpret_cast<void**>(base + offset);
        if (*slot == expected) {
            if (offset < step) {
                continue;
            }
            uint8_t* status = base + offset - step;
            g_wildcard_slot_ptr.store(slot, std::memory_order_release);
            g_status_ptr.store(status, std::memory_order_release);
            LOGI(
                "Located ce_cb.mem.t4t.status at offset 0x%zx (wildcard_cback offset=0x%zx)",
                offset - step,
                offset
            );
            return;
        }
    }
}

uint8_t hooked_ce_select_t4t() {
    auto orig = g_orig_ce_select_t4t.load(std::memory_order_acquire);
    const uint8_t ret = orig ? orig() : 0;
    if (!g_enabled.load(std::memory_order_acquire)) {
        return ret;
    }

    uint8_t* status_ptr = g_status_ptr.load(std::memory_order_acquire);
    void** wildcard_slot = g_wildcard_slot_ptr.load(std::memory_order_acquire);
    if (status_ptr == nullptr || wildcard_slot == nullptr) {
        try_locate_t4t_status();
        status_ptr = g_status_ptr.load(std::memory_order_acquire);
        wildcard_slot = g_wildcard_slot_ptr.load(std::memory_order_acquire);
    }

    void* expected = g_expected_wildcard_cback.load(std::memory_order_acquire);
    if (status_ptr != nullptr && wildcard_slot != nullptr &&
        expected != nullptr && *wildcard_slot == expected) {
        const uint8_t before = *status_ptr;
        if ((before & ~kCeT4tStatusNdefReadOnlyMask) == 0) {
            *status_ptr = static_cast<uint8_t>(before | kCeT4tStatusWildcardAidSelected);
            LOGI(
                "ce_select_t4t: pre-selected wildcard AID (status 0x%02x -> 0x%02x)",
                static_cast<unsigned>(before),
                static_cast<unsigned>(*status_ptr)
            );
        } else {
            LOGE(
                "ce_select_t4t: unexpected status byte 0x%02x, skipping pre-select",
                static_cast<unsigned>(before)
            );
        }
    }
    return ret;
}

int install_ce_select_t4t_hook() {
    if (g_hook_installed.load(std::memory_order_acquire)) {
        return 0;
    }

    std::lock_guard<std::mutex> lock(g_hook_mutex);
    if (g_hook_installed.load(std::memory_order_relaxed)) {
        return 0;
    }

    constexpr size_t kCeSelectCount = sizeof(kCeSelectT4tSymbols) / sizeof(kCeSelectT4tSymbols[0]);
    NciLibraryInfo lib;
    if (!find_nci_library(&lib, kCeSelectT4tSymbols, kCeSelectCount)) {
        LOGE("Failed to locate libnfc-nci library exporting ce_select_t4t");
        return -1;
    }

    void* ce_cb_ptr = resolve_nci_symbol(kCeCbSymbols, sizeof(kCeCbSymbols) / sizeof(kCeCbSymbols[0]));
    void* wildcard_cback_ptr = resolve_nci_symbol(
        kWildcardCbackSymbols,
        sizeof(kWildcardCbackSymbols) / sizeof(kWildcardCbackSymbols[0])
    );
    if (ce_cb_ptr == nullptr || wildcard_cback_ptr == nullptr) {
        LOGE(
            "Failed to resolve ce_cb (%p) or nfa_ce_handle_t4t_aid_evt (%p)",
            ce_cb_ptr,
            wildcard_cback_ptr
        );
        return -1;
    }

    const uintptr_t got_addr = find_jump_slot(lib, kCeSelectT4tSymbols, kCeSelectCount);
    if (got_addr == 0) {
        LOGE("Failed to locate ce_select_t4t JUMP_SLOT in %s", lib.name);
        return -2;
    }

    auto** got_slot = reinterpret_cast<void**>(got_addr);
    void* cur = __atomic_load_n(got_slot, __ATOMIC_ACQUIRE);
    if (cur == nullptr) {
        LOGE("ce_select_t4t GOT slot at %p is null in %s", got_slot, lib.name);
        return -2;
    }

    g_ce_cb.store(ce_cb_ptr, std::memory_order_release);
    g_expected_wildcard_cback.store(wildcard_cback_ptr, std::memory_order_release);

    if (cur != reinterpret_cast<void*>(&hooked_ce_select_t4t)) {
        // Store original target before publishing the GOT patch to avoid any call race.
        g_orig_ce_select_t4t.store(reinterpret_cast<CeSelectT4tFn>(cur), std::memory_order_release);
        const int patch_rc = patch_got_slot(
            lib,
            got_addr,
            reinterpret_cast<void*>(&hooked_ce_select_t4t),
            nullptr
        );
        if (patch_rc != 0) {
            return patch_rc;
        }
    }

    try_locate_t4t_status();
    g_hook_installed.store(true, std::memory_order_release);
    LOGI(
        "Installed ce_select_t4t PLT/GOT hook in %s (got=%p, orig=%p, ce_cb=%p, wildcard_cback=%p)",
        lib.name,
        got_slot,
        cur,
        ce_cb_ptr,
        wildcard_cback_ptr
    );
    return 0;
}

}  // namespace

int set_ce_t4t_wildcard_preselect(bool enabled) {
    if (!enabled) {
        g_enabled.store(false, std::memory_order_release);
        return 0;
    }

    const int rc = install_ce_select_t4t_hook();
    if (rc != 0) {
        return rc;
    }

    g_enabled.store(true, std::memory_order_release);
    return 0;
}

}  // namespace mipayhce::nci
