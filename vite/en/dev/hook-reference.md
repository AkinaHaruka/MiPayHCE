# Hook reference

Target processes: `com.miui.tsmclient` (Xiaomi Smart cards / TSM), `com.android.nfc` / `com.google.android.nfc`  
Framework: libxposed API 102

## Cross-process architecture

```text
MiPayHCE App (RemotePreferences / cover files)
  │
  ▼
com.miui.tsmclient
  ├── TsmCardStore + TsmSyntheticCardFactory
  ├── TsmCardManagerHook (CardInfoManager / CardInfo)
  ├── TsmDaemonHook (InternalDaemonService / NfcEventMonitorService) ── persistent=true ──┐
  ├── TsmQuickSwipeHook (SlideView / Preference / k7.n0 / DoubleClickActivity) ── persistent=false ──┤
  └── TsmActivationNotifier ◄──────────────────────────────────────────────────────────────────────┘
        │
        │ ACTION_SET_ACTIVE_HCE
        ▼
com.android.nfc / com.google.android.nfc
  ├── NfcTargetStateManager (dual slots: default / transient)
  ├── NfcRoutingController (HOST routing + Native NCI)
  ├── NfcServiceHook (NfcService / AidRoutingManager / HostEmulationManager)
  │     │
  │     ├── RF_ON (default-only mode) ──► TsmDaemonHook / NfcEventMonitorService
  │     └── APDU
  ▼
HceApduForwarder ◄──► Target HostApduService
```

## `com.miui.tsmclient` hooks

### Card management and safety barriers

Source: `app/src/main/java/com/akinachan/mipayhce/xposed/tsm/hook/TsmCardManagerHook.kt`

| Target class | Method signature | Intercept behavior | Purpose |
| :--- | :--- | :--- | :--- |
| `com.miui.tsmclient.entity.CardInfoManager` | `hasCard()` | Returns `true` when any standard or extended HCE card is enabled | Keeps card features usable with no physical eSE cards |
| `com.miui.tsmclient.entity.CardInfoManager` | `getAll(CacheLauncher)` | Appends synthetic `MifareCardInfo` entries to a copy of the returned list (deduped by `mAid`) without modifying `mList` | Single read-only injection point for Default Card, Smart Card Selection, geofencing, and double-press picker |
| `com.miui.tsmclient.entity.CardInfo` | `getAids()` | For synthetic AIDs (`MIPAY_HCE:` prefix), returns the real AID list (uppercase, trailing `*`/`#` stripped, deduplicated) | Lets Xiaomi's smart selection engine (`i5.h.matchAid()`) match readers |
| `com.miui.tsmclient.entity.CardInfoManager$Editor` | `put(CardInfo)` | Skips `proceed()` and returns `this` for synthetic AIDs | Prevents paths such as `convert()` from writing virtual cards into `mList` or disk |
| `com.miui.tsmclient.entity.CardInfoManager$Editor` | `put(List)` | Filters out synthetic AIDs; returns `this` if nothing remains | Blocks batch writes from polluting the local database |
| `com.miui.tsmclient.entity.CardInfoManager` | `put(CardInfo)` / `put(List)` | Same synthetic AID filter as `Editor.put` (returns `null` if nothing remains) | Guards direct manager write entry points |
| `com.miui.tsmclient.entity.CardInfoManager` | `updateCards(CardInfo, Bundle)`, `updateCards(CardInfo)`, `update(CardInfo, Bundle)`, `deleteCard(CardInfo, Bundle)`, `processCard(CardInfo)`, `issue(CardInfo, Bundle)`, `transferOut(CardInfo, Bundle)`, `returnCard(CardInfo, Bundle)` | Short-circuits to `com.miui.tsmclient.model.h(-2, [])` when the first `CardInfo` argument has a synthetic AID | Stops virtual cards from hitting eSE `IScTerminal` or Xiaomi Cloud sync/delete APIs |

Synthetic cards are built by `xposed/tsm/store/TsmSyntheticCardFactory.kt` with `mCardType = "MIFARE_ENTRANCE"`, `mCardGroupId = 3`, `mMifareCardType = 7` (`CARD_TYPE_ONLINE_CPU`, so `isMiFareCard() == true`, `isM1Card() == false`, and `convert()` skips car-key conversion), `mApplyStatus = "ISSUED"`, `mHasIssue = true`, `mTechType = 7`, and `mCardArt = syntheticAid`. All write and cloud flags (`isSupportBackup`, `isBackedUp`, `isDeletable`, `isSupportDownload`, `isSupportQueryTransRecord`, `isSupportRecharge`, `isCustomizable`, `mIsSupportPersonalArt`) are set to `false`.

### Background daemon and `RF_ON` integration

Source: `app/src/main/java/com/akinachan/mipayhce/xposed/tsm/hook/TsmDaemonHook.kt`

| Target class | Method signature | Intercept behavior | Purpose |
| :--- | :--- | :--- | :--- |
| `com.miui.tsmclient.service.InternalDaemonService$b` | `e4(CardInfo, long, boolean)` | For synthetic AIDs, intercepts eSE activation, broadcasts `persistent=true`, saves `ActivateRecord`, and returns `true`; for real eSE cards, calls `deactivateDefault()` before proceeding | Handles default card, scheduled time-slot, and geofence switching |
| `com.miui.tsmclient.service.InternalDaemonService$b` | `h3(Intent)` | For synthetic `card_info`, deactivates any previously active real eSE card via `k4(ctx, false)`, then activates persistent HCE and updates `ActivateRecord`; otherwise clears persistent HCE before proceeding | Handles AIDL `CARD_ACTIVATE` requests |
| `com.miui.tsmclient.service.InternalDaemonService$b` | `A3(Intent)` | After the original method returns, checks `ActivateRecord`: if synthetic and not just activated by `e4` during this `A3` call, re-broadcasts persistent HCE; otherwise calls `deactivateDefault()` | Keeps the default HCE route synced when `A3` skips `e4` after an NFC toggle or reboot |
| `com.miui.tsmclient.service.InternalDaemonService$b` | `k4(Context, boolean)` | When `ActivateRecord` holds a synthetic AID, clears persistent HCE and `ActivateRecord` and returns `true` | Blocks eSE calls while deactivating the current card |
| `com.miui.tsmclient.service.InternalDaemonService$b` | `j4(Context, String)` | When the target AID is synthetic, clears persistent HCE (and clears `ActivateRecord` if it matches) and returns `true` | Blocks eSE calls while deactivating by AID |
| `com.miui.tsmclient.service.NfcEventMonitorService` | `q()` | Returns `true` when any standard or extended HCE card is enabled | Allows `RF_ON` to raise the swipe screen or Dynamic Island prompt without physical eSE cards |

The `WeakReference<Context>` field in `InternalDaemonService$b` appears as `f12145a` in decompiled output and `a` at runtime. `TsmDaemonHook` resolves it in order: `a`, `f12145a`, then the first declared field assignable to `WeakReference`.

### Quick-swipe UI, settings icons, and fingerprint gate

Source: `app/src/main/java/com/akinachan/mipayhce/xposed/tsm/hook/TsmQuickSwipeHook.kt`

| Target class | Method signature | Intercept behavior | Purpose |
| :--- | :--- | :--- | :--- |
| `com.miui.tsmclient.ui.widget.SlideView` | `*(CardInfo)` (single `CardInfo` parameter) | Renders the custom cover via `TsmSlideViewRenderer` for synthetic AIDs | Shows custom covers in the double-press card picker |
| `com.miui.tsmclient.ui.widget.ServerIconRadioButtonPreference` | `f1(String, int)` | Sets a rounded thumbnail via `C0(Drawable)` or `setIcon(Drawable)` when arg 0 is a synthetic AID | Shows custom covers on the Default Card settings page |
| `com.miui.tsmclient.ui.widget.ExtendTextPreference` | `f1(String, int)` | Same as above | Shows custom covers on the Smart Card Selection settings page |
| `com.miui.tsmclient.util.f3` | `c(Context, String, f3$c)` | Generates a rounded `Icon` for synthetic AIDs and invokes `f3$c.c(Icon)` | Displays custom covers in Simple Swipe and Dynamic Island notifications instead of Glide URL loads |
| `com.miui.tsmclient.util.f3` | `n(Context, CardInfo)` | Returns `null` when `mAid` is synthetic | Stops Glide preloading from treating synthetic AIDs as URLs |
| `k7.n0` | `E7()` | For synthetic AIDs, computes `needFp`, writes both `mIsSecure` and `mFingerAuthFlag` (`needFp ? 0 : 1`), and returns `needFp` | Reuses Xiaomi's lockscreen fingerprint prompt while keeping `MifareCardInfo.isSecure()` consistent |
| `k7.n0` | `Z6(CardInfo)` (fallback: `private void *(CardInfo)`) | For synthetic AIDs, broadcasts `persistent=false` and posts `ContactLessPayEvent.ENABLE_PAY`; for non-synthetic cards, clears the transient slot before proceeding | Switches transient HCE cards inside the double-press picker |
| `com.miui.tsmclient.ui.quick.CardStackAdapter` | `onCardsPoppedUp()` | Calls `notifier.deactivate(ctx)` (`persistent=false`) | Clears the transient slot when the wallet expands (falling back to the default HCE card if set) |
| `com.miui.tsmclient.ui.quick.DoubleClickActivity` | `onPause()` / `onDestroy()` | Calls `notifier.deactivate(activity)` (`persistent=false`) | Clears the transient slot on exit (falling back to the default HCE card if set) |

## `com.android.nfc` / `com.google.android.nfc` hooks

Source: `app/src/main/java/com/akinachan/mipayhce/xposed/nfc/NfcServiceHook.kt`

| Target class | Method signature | Intercept behavior | Purpose |
| :--- | :--- | :--- | :--- |
| `com.android.nfc.NfcService` | All constructors | Captures the `NfcService` instance and `Context`, registers the `ACTION_SET_ACTIVE_HCE` receiver | Sets up control entry and resolves `sendData`, `commitRouting`, and `applyRouting_ext` |
| `com.android.nfc.NfcService` | `getDefaultSeSetting()` | Returns `ROUTE_HOST (0)` when an HCE target is active and not inside the `getSeRouting()` bypass stack | Switches internal default routing decisions to Host (DH) |
| `com.android.nfc.NfcService$*` | `getSeRouting()` | Sets `bypassDefaultSeSpoof` (`ThreadLocal<Boolean>`) around `chain.proceed()` | Returns the real system default wallet setting to external callers such as Xiaomi Wallet |
| `com.android.nfc.NfcService` | `GetDefaultRouteEntry()` | Returns `HOST_DEFAULT_ROUTE_ENTRY (0x0039)` when an HCE target is active | Routes default traffic to Host with screen-on/off and lock/unlock power states (`0x39`) |
| `com.android.nfc.NfcService` | `getConfiguredDefaultRouteEntry()` | Returns `HOST_DEFAULT_ROUTE_ENTRY (0x0039)` when an HCE target is active | Prevents `computeAndSetRoutingParameters()` from writing back eSE |
| `com.android.nfc.NfcService` | `computeAndSetRoutingParameters()` | Calls `applyHostProtocolAndTechRouting()` and skips the original method when an HCE target is active | Routes Protocol ISO-DEP (`2, 1`) and Tech A/B/F (`1, 7`) to `HOST (0)` with power state `0x39` (plus `2, 32` and `2, 4` on NCI 1.0) |
| `com.android.nfc.NfcService` | `computeDiscoveryParameters(int)` | Forces `mEnableHostRouting = true` when `screenState >= 2`, an HCE target is active, and ReaderMode is inactive | Keeps Host routing active while locked or screen-off |
| `com.android.nfc.cardemulation.AidRoutingManager` | `configureRouting(HashMap, boolean)` | Keeps only `isOnHost == true` entries with `route = 0, power = 0x39`, appends the active service's real AIDs (exact, `*` prefix, `#` subset), and proceeds with `force = true` | Routes the target service's AIDs to Host without eSE preemption |
| `com.android.nfc.cardemulation.HostEmulationManager` | `onHostEmulationActivated()` | Sets `sessionIntercepted = true` and pre-binds the target service; in default-only mode (`defaultTarget != null && transientTarget == null`), sends `com.miui.nfc.action.RF_ON` to `com.miui.tsmclient` with a 2-second debounce | Pre-warms service binding and triggers Xiaomi's swipe prompt or Dynamic Island outside the picker |
| `com.android.nfc.cardemulation.HostEmulationManager` | `onHostEmulationData(byte[])` | Calls `HceApduForwarder.forwardApdu(apdu)` and returns `null` when an HCE target is active | Forwards APDUs to the target `HostApduService` and replies via `NfcService.sendData(byte[])` |
| `com.android.nfc.cardemulation.HostEmulationManager` | `onHostEmulationDeactivated()` | Calls `forwarder.onDeactivated()` (`MSG_DEACTIVATED` / `DEACTIVATION_LINK_LOSS`) and resets `sessionIntercepted` | Keeps standard `HostApduService` lifecycle behavior |

## Native / NCI parameter control

- JNI bridge: `com.akinachan.mipayhce.xposed.nfc.NciNativeBridge`. It stays in the `xposed.nfc` package to match static JNI symbol names in `app/src/main/native/jni/nci_jni_bridge.cpp`.
- Symbol lookup: `app/src/main/native/nci/nci_symbol_resolver.cpp` uses `dl_iterate_phdr` to scan `PT_DYNAMIC` `DT_GNU_HASH` / `DT_HASH` tables (requiring `st_shndx != SHN_UNDEF`) for `NFA_SetConfig`, working with non-zero offset `mmap` libraries inside `NQNfcNci-v1.apk`.
- Update sequence: in `NfcRoutingController.reapplyNfccRouting()`, activation sends `MSG_TECH_AUTO_RECOVERY (1001)` before `commitRouting()`. Afterwards it pauses discovery (`applyRouting_ext(false)`), writes NCI parameters, sleeps 30ms, and resumes discovery (`applyRouting_ext(true)`).

| Parameter | NCI PMID | Behavior and restore value |
| :--- | :--- | :--- |
| `LA_NFCID1` | `0x33` | Custom 4-, 7-, or 10-byte UID; passes `len=0` for default UID or eSE restore |
| `LI_A_RATS_TB1` | `0x58` | Custom ATS TB1; restores to `0x41` |
| `LA_HIST_BY` | `0x59` | Custom ATS Historical Bytes (up to 15 bytes); cleared on restore |
| `LI_A_RATS_TC1` | `0x5C` | Custom ATS TC1; restores to `0x00` |

## Dual-slot state machine

Source: `app/src/main/java/com/akinachan/mipayhce/xposed/nfc/state/NfcTargetStateManager.kt`

| Broadcast | `transientTarget` | Behavior |
| :--- | :--- | :--- |
| `active=true, persistent=true` | Empty | Updates `defaultTarget`; skips NFCC reset if already hijacked with the same routing config, otherwise applies persistent routing |
| `active=true, persistent=true` | Active | Updates `defaultTarget` only, leaving the active double-press session intact |
| `active=false, persistent=true` | Empty | Clears `defaultTarget` and restores eSE routing |
| `active=false, persistent=true` | Active | Clears `defaultTarget` only, keeping the transient session |
| `active=true, persistent=false` | Any | Updates `transientTarget` and resets the 65s TTL; skips NFCC reset if it matches the active routing config |
| `active=false, persistent=false` (or TTL expired) | Any | Clears `transientTarget`; switches back to `defaultTarget` if present and different, keeps current routing if identical, or restores eSE if no `defaultTarget` is set |

## `xposed/` directory layout

```text
app/src/main/java/com/akinachan/mipayhce/xposed/
├── MiPayHceModule.kt                  # libxposed entry point, dispatches TSM / NFC hooks
├── common/
│   └── ReflectUtils.kt                # Reflection field helpers and JSON utilities
├── nfc/
│   ├── NciNativeBridge.kt             # JNI bridge (fixed package for static JNI symbols)
│   ├── NfcServiceHook.kt              # NfcService / AidRoutingManager / HostEmulationManager hooks
│   ├── forward/
│   │   └── HceApduForwarder.kt        # Cross-user HostApduService binding and APDU forwarding
│   ├── routing/
│   │   └── NfcRoutingController.kt    # HOST protocol/tech routing, commitRouting, NCI UID/ATS writes
│   └── state/
│       ├── ActiveHceTarget.kt         # Target card model (persistent flag and TTL check)
│       └── NfcTargetStateManager.kt   # Dual-slot state machine and same-config skip logic
└── tsm/
    ├── TsmClientHook.kt               # TSM hook entry point
    ├── bridge/
    │   └── TsmActivationNotifier.kt   # ACTION_SET_ACTIVE_HCE broadcasts and EventBus events
    ├── hook/
    │   ├── TsmCardManagerHook.kt      # Read-only CardInfoManager injection, real AIDs, write/cloud barriers
    │   ├── TsmDaemonHook.kt           # InternalDaemonService and NfcEventMonitorService.q() hooks
    │   └── TsmQuickSwipeHook.kt       # SlideView, settings icons, fingerprint gate, double-press lifecycle
    ├── render/
    │   └── TsmSlideViewRenderer.kt    # Cover cache, SlideView rendering, settings thumbnails
    └── store/
        ├── TsmCardStore.kt            # RemotePreferences listener, standard/extended caches, AID lookup
        └── TsmSyntheticCardFactory.kt # Safe MifareCardInfo (CPU access card) factory
```
