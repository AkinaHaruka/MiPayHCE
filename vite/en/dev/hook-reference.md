# Hook reference

Target processes: `com.miui.tsmclient` (Xiaomi Smart cards / TSM), `com.android.nfc` / `com.google.android.nfc`  
Framework: libxposed API 102 (dynamic scope `staticScope=false`)

This document lists every hook installed by MiPayHCE's current HyperOS adapter. Each entry documents five elements: **Target class & method** (including obfuscated names and parameter signatures), **Original purpose**, **Hook behavior**, **Impact**, and **Purpose**. To add an adapter for another ROM, see the [System Adapter Guide](/en/dev/adapter-guide).

## Cross-process architecture

```text
MiPayHCE App (RemotePreferences / cover files / dynamic requestScope)
  │
  ├── KEY_CARDS_JSON / KEY_ENHANCED_* ──► com.miui.tsmclient (HyperOsSystemAdapter)
  └── KEY_KIT_MODULES_JSON ─────────────► com.android.nfc (HyperOsSystemAdapter)

com.miui.tsmclient (SystemAdapterRegistry -> HyperOsSystemAdapter + HyperOsSymbols)
  ├── Core: WalletFeatureController (implements WalletEventListener)
  │     ├── WalletCardStore + WalletEnhancedCardRepository + CardCoverLoader (raw Bitmap only)
  │     ├── OrphanCardPolicy (set-diff reconciliation, 500ms debounce)
  │     ├── ActivationBroadcaster (ACTION_SET_ACTIVE_HCE + enhanced callbacks)
  │     └── WalletKitBridgeClient + WalletKitOverlayStore
  └── Adapter: HyperOsWalletInjector (implements WalletInjectionPort)
        ├── HyperOsCardManagerHook + HyperOsSyntheticCardFactory
        ├── HyperOsDaemonHook (InternalDaemonService / NfcEventMonitorService)
        ├── HyperOsQuickSwipeHook + HyperOsSlideViewRenderer
        ├── HyperOsOrphanCleaner (geofences / custom time / util.r2|w2 / DaemonService)
        └── wallet/kit/ (HyperOsKitUiHook / BalanceController / TransactionController / ReflectHelper)
              │                                       ▲
              │ ACTION_SET_ACTIVE_HCE                 │ Internal Binder bridge (ITsmKitBridge / INfcKitBridge)
              │ (with EXTRA_SYNTHETIC_AID)            │ PendingIntent UID verified against adapter.walletPackages
              ▼                                       ▼
com.android.nfc / com.google.android.nfc (SystemAdapterRegistry -> HyperOsSystemAdapter)
  ├── Core: NfcFeatureController (implements NfcEventListener)
  │     ├── NfcTargetStateManager (dual slots: default / transient)
  │     ├── HceApduForwarder ◄──► Target HostApduService
  │     ├── EnhanceHceWakeHelper (ACTION_WAKE_ENHANCE_HCE on-demand wake for extended apps)
  │     └── KitRuntimeHub (KitConfigStore / KitModuleConnection / KitHostBinderImpl / KitWalletBridgeServer)
  └── Adapter: HyperOsNfcInjector (implements NfcInjectionPort)
        ├── HyperOsNfcServiceHooks (NfcService / MiNfcAdapterService direct lookup + declaredClasses fallback)
        ├── HyperOsNfcRoutingExecutor (HOST routing + Native NCI + 30ms discovery pause/resume)
        └── adapter/aosp/ (AospAidRoutingInjector / AospHostEmulationInjector)
              ▲
              │ Bidirectional AIDL (oneway IMiPayHCEKitModule / sync IMiPayHCEKitHost)
              ▼
Third-party MiPayHCEKitService (standalone :MiPayHCEKit SDK)
```

---

## `com.miui.tsmclient` hooks

### Card management and safety barriers (`HyperOsCardManagerHook.kt`)

Source: `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/wallet/HyperOsCardManagerHook.kt`

#### 1. `CardInfoManager#hasCard()`
- **Target class & method**: `com.miui.tsmclient.entity.CardInfoManager#hasCard()`
- **Original purpose**: Reports whether the device has at least one issued physical/eSE card locally.
- **Hook behavior**: Returns `true` immediately when `cardStore.getEnabledCards()` or `cardStore.getEnabledEnhancedServices()` is non-empty; otherwise delegates to `chain.proceed()`.
- **Impact**: All Xiaomi Smart cards entry checks and feature gates that depend on card presence.
- **Purpose**: Keeps MiPay swipe and card features usable on devices with no physical eSE cards.

#### 2. `CardInfoManager#getAll(CacheLauncher)`
- **Target class & method**: `com.miui.tsmclient.entity.CardInfoManager#getAll(com.miui.tsmclient.entity.CardInfoManager$CacheLauncher)`
- **Original purpose**: Returns a copy of the cached card list (backed by `mList`) for UI screens, settings, smart selection, and daemon services.
- **Hook behavior**: Proceeds to obtain the original list, then pulls `mContext`, calls `reloadCards()`, `reloadEnhancedServices()`, `refreshEnhancedCards(ctx)`, and `orphanCleaner.attachContext(ctx, classLoader, triggerReconcile = ctx != null)` to schedule background GC. Appends synthetic `MifareCardInfo` instances to a new `merged` copy deduplicated by `mAid` **without mutating `mList`**. Returns the original list if no HCE cards are enabled.
- **Impact**: Default Card settings, Smart Card Selection, geofencing, custom time-slot rules, the double-press picker, and any other consumer of `getAll`.
- **Purpose**: Provides a single read-only injection point across all MiPay screens while keeping remote config synced and triggering orphan-card reconciliation.

#### 3. `CardInfo#getAids()`
- **Target class & method**: `com.miui.tsmclient.entity.CardInfo#getAids()`
- **Original purpose**: Returns the list of AIDs associated with a card for reader matching.
- **Hook behavior**: Reads `this.mAid`. Non-synthetic AIDs (without the `MIPAY_HCE:` prefix) proceed normally. For synthetic AIDs, reads real AIDs from `cardStore.getRealAidsForSyntheticAid(mAid)`, trims, uppercases, strips trailing `*`/`#`, drops blanks, and deduplicates; falls back to `[mAid]` if empty.
- **Impact**: Xiaomi's smart card selection engine (`i5.h#matchAid()`) and any logic reading card AIDs.
- **Purpose**: Maps the synthetic primary-key AID back to the target HCE service's real AIDs so Smart Card Selection can match reader probes.

#### 4. `CardInfoManager$Editor#put(CardInfo)` / `put(List)`
- **Target class & method**: `com.miui.tsmclient.entity.CardInfoManager$Editor#put(CardInfo)` and `put(List)`
- **Original purpose**: Writes one or more `CardInfo` objects through the editor into `mList` and persistent local storage.
- **Hook behavior**:
  - `put(CardInfo)`: Skips `chain.proceed()` and returns `this` when `mAid` is synthetic.
  - `put(List)`: Filters out synthetic entries; proceeds unchanged if none were filtered, returns `this` if all were filtered, or proceeds with the filtered list.
- **Impact**: All editor-backed cache writes and persistence paths (including card conversion paths such as `convert()`).
- **Purpose**: **Write barrier 1** — stops synthetic HCE cards from entering `mList` or polluting Xiaomi's local card database.

#### 5. `CardInfoManager#put(CardInfo)` / `put(List)`
- **Target class & method**: `com.miui.tsmclient.entity.CardInfoManager#put(CardInfo)` and `put(List)`
- **Original purpose**: Writes one or more `CardInfo` objects directly on `CardInfoManager`.
- **Hook behavior**: Applies the same synthetic-AID filter as `Editor#put`; returns `null` when a single synthetic card is blocked or the filtered list is empty.
- **Impact**: Direct write paths that bypass `Editor`.
- **Purpose**: **Double protection for write barrier 1**, sealing direct manager write entry points.

#### 6. `CardInfoManager` write / cloud / eSE operations
- **Target class & method**: The following methods on `com.miui.tsmclient.entity.CardInfoManager` (when present):
  - `updateCards(CardInfo, Bundle)`
  - `updateCards(CardInfo)`
  - `update(CardInfo, Bundle)`
  - `deleteCard(CardInfo, Bundle)`
  - `processCard(CardInfo)`
  - `issue(CardInfo, Bundle)`
  - `transferOut(CardInfo, Bundle)`
  - `returnCard(CardInfo, Bundle)`
- **Original purpose**: Performs card updates, deletion, issuance, transfer-out, return, or sync against the eSE (`IScTerminal`) and Xiaomi Cloud.
- **Hook behavior**: Checks whether arg 0 (`CardInfo`) has a synthetic `mAid`. If so, logs the block, skips `chain.proceed()`, and returns a reflectively constructed `com.miui.tsmclient.model.h(-2, emptyArray)` (unsupported response). Real eSE cards proceed normally.
- **Impact**: All per-card cloud API calls, eSE terminal operations, and lifecycle mutations.
- **Purpose**: **Safety barrier 2** — prevents synthetic cards from ever touching physical eSE hardware or Xiaomi Cloud sync/delete endpoints.

#### Synthetic card construction (`HyperOsSyntheticCardFactory.kt`)

`app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/wallet/HyperOsSyntheticCardFactory.kt` constructs `MifareCardInfo` instances with `mCardType = "MIFARE_ENTRANCE"`, `mCardGroupId = 3`, `mMifareCardType = 7` (`CARD_TYPE_ONLINE_CPU`, so `isMiFareCard() == true`, `isM1Card() == false`, and `convert()` skips car-key conversion), `mApplyStatus = "ISSUED"`, `mHasIssue = true`, `mTechType = 7`, and `mCardArt = syntheticAid`. All write/cloud flags (`isSupportBackup`, `isBackedUp`, `isDeletable`, `isSupportDownload`, `isSupportQueryTransRecord`, `isSupportRecharge`, `isCustomizable`, `mIsSupportPersonalArt`) are set to `false`.

---

### Background daemon and `RF_ON` integration (`HyperOsDaemonHook.kt`)

Source: `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/wallet/HyperOsDaemonHook.kt` (parameterized by `HyperOsSymbols`)

> HyperOS 4 symbol differences: `h3(Intent)` is `o3(Intent)`, `A3(Intent)` is `G3(Intent)`, and the `WeakReference<Context>` JADX fallback also checks `f11906a`.

#### 7. `InternalDaemonService$b#e4(CardInfo, long, boolean)`
- **Target class & method**: `com.miui.tsmclient.service.InternalDaemonService$b#e4(CardInfo, long, boolean)` (private `activateCard`)
- **Original purpose**: Executes actual card activation inside the daemon service, calling eSE activation and recording the active card.
- **Hook behavior**:
  - For synthetic AIDs: skips `chain.proceed()`, reloads card and extended-service caches, broadcasts `persistent = true` via `notifier.activateBySyntheticAid(...)`, and on success records `lastActivatedAidInA3` and writes `ActivateRecord.h(aid, "MIFARE_ENTRANCE", timeMs)`. Returns the boolean result.
  - For real eSE cards: calls `notifier.deactivateDefault(ctx)` before proceeding to eSE activation.
- **Impact**: Default-card switching, custom time-slot switching, geofence switching, and activations triggered during `A3`.
- **Purpose**: **Daemon barrier 3** — converts persistent card activations into persistent HCE routing without forwarding synthetic AIDs to the eSE.

#### 8. `InternalDaemonService$b#h3(Intent)`
- **Target class & method**: `com.miui.tsmclient.service.InternalDaemonService$b#h3(Intent)` (AIDL `CARD_ACTIVATE`)
- **Original purpose**: Handles external AIDL `CARD_ACTIVATE` intents to switch the active card.
- **Hook behavior**: Loads `card_info` (`Parcelable`) and `extra_time` from `intent.extras` using `cardInfoClass.classLoader`. For synthetic AIDs, reads `ActivateRecord.d()` and deactivates any previously active real eSE card via `k4(ctx, false)` before calling `activateSyntheticCard(..., time)`. Otherwise calls `notifier.deactivateDefault(ctx)` and proceeds.
- **Impact**: Cross-component card switches sent via AIDL `CARD_ACTIVATE`.
- **Purpose**: Enforces mutual exclusion between physical eSE activation and persistent HCE routing for external activation requests.

#### 9. `InternalDaemonService$b#A3(Intent)`
- **Target class & method**: `com.miui.tsmclient.service.InternalDaemonService$b#A3(Intent)` (AIDL `INIT_SE_CARDS`)
- **Original purpose**: Re-initializes and synchronizes eSE/active-card state on default card changes, NFC toggles, device boot, or geofence updates.
- **Hook behavior**: Clears `ThreadLocal` `lastActivatedAidInA3` before proceeding. After the original method returns:
  1. Calls `orphanCleaner.attachContext(ctx, classLoader, triggerReconcile = true)` to schedule orphan config GC.
  2. Checks `ActivateRecord.d()`. If it holds a synthetic AID that was not just activated by `e4` during this `A3` call, calls `activateSyntheticCard(..., System.currentTimeMillis())` to re-broadcast persistent HCE; otherwise calls `notifier.deactivateDefault(ctx)`.
  3. Clears `lastActivatedAidInA3` in `finally`.
- **Impact**: Routing synchronization between `com.miui.tsmclient` and `com.android.nfc` after NFC toggles, reboots, default-card changes, and geofence updates.
- **Purpose**: Fixes lost default HCE routes when `A3` skips `e4` because `ActivateRecord` already matches, while avoiding duplicate broadcasts inside the same `A3` call.

#### 10. `InternalDaemonService$b#k4(Context, boolean)`
- **Target class & method**: `com.miui.tsmclient.service.InternalDaemonService$b#k4(Context, boolean)` (deactivate current card)
- **Original purpose**: Deactivates the currently active eSE card and clears activation state.
- **Hook behavior**: If `ActivateRecord.d()` holds a synthetic AID, calls `notifier.deactivateDefault(ctx)`, clears `ActivateRecord` via `c()`, skips `chain.proceed()`, and returns `true`. Otherwise proceeds normally.
- **Impact**: All paths that deactivate the currently active card (including pre-switch eSE deactivation).
- **Purpose**: Prevents eSE deactivation calls when the active card is synthetic, keeping persistent HCE routing and `ActivateRecord` in sync.

#### 11. `InternalDaemonService$b#j4(Context, String)`
- **Target class & method**: `com.miui.tsmclient.service.InternalDaemonService$b#j4(Context, String)` (deactivate by AID)
- **Original purpose**: Deactivates the eSE card matching the specified AID.
- **Hook behavior**: If arg 1 (`aid`) is synthetic, calls `notifier.deactivateDefault(ctx)`, clears `ActivateRecord` if it matches `aid`, skips `chain.proceed()`, and returns `true`. Otherwise proceeds normally.
- **Impact**: Targeted AID deactivation requests inside the daemon.
- **Purpose**: Blocks eSE calls for synthetic AIDs and releases the corresponding persistent HCE state.

#### 12. `NfcEventMonitorService#q()`
- **Target class & method**: `com.miui.tsmclient.service.NfcEventMonitorService#q()`
- **Original purpose**: Reports whether the device has cards eligible to react to NFC RF events such as `RF_ON`.
- **Hook behavior**: Returns `true` when `cardStore.getEnabledCards()` or `cardStore.getEnabledEnhancedServices()` is non-empty; otherwise proceeds normally.
- **Impact**: Swipe-screen launch and Dynamic Island / Simple Swipe notification handling triggered by `com.miui.nfc.action.RF_ON`.
- **Purpose**: Lets devices without physical eSE cards still trigger Xiaomi's swipe prompt or Dynamic Island notification when tapping a default HCE card.

> Field resolution note: the `WeakReference<Context>` field in `InternalDaemonService$b` appears as `f12145a` (OS3) / `f11906a` (OS4) in JADX decompilation and `a` at runtime. `HyperOsDaemonHook.getBinderContext()` checks `HyperOsSymbols.daemonBinderContextFields` in order, then falls back to the first declared field assignable to `WeakReference`.

---

### Quick-swipe UI, settings icons, and fingerprint gate (`HyperOsQuickSwipeHook.kt`)

Source: `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/wallet/HyperOsQuickSwipeHook.kt`, `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/wallet/HyperOsSlideViewRenderer.kt` (parameterized by `HyperOsSymbols`)

> HyperOS 4 symbol differences: `ExtendTextPreference#f1` is `g1`; `com.miui.tsmclient.util.f3` is `l3`; `k7.n0#E7()` is `l7.l0#m7()` (`H0` -> `J0`, `f14164a` -> `f14132a`); `k7.n0#Z6(CardInfo)` is `l7.l0#I6(CardInfo)`.

#### 13. `SlideView#*(CardInfo)`
- **Target class & method**: The single-parameter `com.miui.tsmclient.entity.CardInfo` method on `com.miui.tsmclient.ui.widget.SlideView`
- **Original purpose**: Binds and renders a card view (art, number, logo, text) in the double-press card picker.
- **Hook behavior**: Checks `cardInfo.mAid`. When matched by `findCardByAid(aid)` or `findEnhancedCardByAid(aid)`, delegates to `renderer.renderInjectedSlideView(...)` or `renderer.renderEnhancedSlideView(...)` and skips the original method (returns `null`). Otherwise proceeds.
- **Impact**: Visual rendering of injected cards inside `DoubleClickActivity`.
- **Purpose**: Displays the user's custom cover cleanly without treating the synthetic AID as a remote asset or showing unrelated physical-card chrome.

#### 14. `ServerIconRadioButtonPreference#f1(String, int)`
- **Target class & method**: `com.miui.tsmclient.ui.widget.ServerIconRadioButtonPreference#f1(String, int)`
- **Original purpose**: Asynchronously loads a card thumbnail icon into a radio-button preference row from the supplied URL/AID key.
- **Hook behavior**: Proceeds for non-synthetic AIDs. For synthetic AIDs, resolves `Context` via `n()` / `getContext()`, builds a rounded thumbnail via `renderer.createSettingsIconDrawable(ctx, aid, cardStore)`, applies it with `C0(Drawable)` (fallback `setIcon(Drawable)`), and returns `null`. Falls back to `chain.proceed()` on failure.
- **Impact**: Injected card icons on the Default Card settings screen.
- **Purpose**: Shows custom covers on the Default Card page instead of failing remote URL loads.

#### 15. `ExtendTextPreference#f1(String, int)`
- **Target class & method**: `com.miui.tsmclient.ui.widget.ExtendTextPreference#f1(String, int)`
- **Original purpose**: Loads a card thumbnail icon into an extended-text preference row.
- **Hook behavior**: Same as `ServerIconRadioButtonPreference#f1`: replaces synthetic-AID loads with a locally rendered rounded thumbnail via `C0(Drawable)` / `setIcon(Drawable)`.
- **Impact**: Injected card icons on the Smart Card Selection settings screen.
- **Purpose**: Keeps custom covers consistent on the Smart Card Selection settings page.

#### 16. `com.miui.tsmclient.util.f3#c(Context, String, f3$c)`
- **Target class & method**: `com.miui.tsmclient.util.f3#c(Context, String, com.miui.tsmclient.util.f3$c)` (`SimpleCardSwipingNotificationUtils`)
- **Original purpose**: Loads a card art URL via Glide into an `Icon` and delivers it through `f3$c#c(Icon)` for Simple Swipe / Dynamic Island notifications.
- **Hook behavior**: When arg 1 (`aid`) is synthetic and `ctx`/`callback` are non-null, reloads caches if the card is not yet cached, builds a rounded `Icon` with `renderer.createNotificationIcon(ctx, aid, cardStore)`, invokes `f3$c#c(Icon)`, and returns `null`. Otherwise proceeds normally.
- **Impact**: Card cover icon shown in Simple Swipe (unlocked tap without full-screen UI) and Dynamic Island notifications.
- **Purpose**: Fixes the fallback default icon caused by Glide attempting to fetch `syntheticAid` as a URL.

#### 17. `com.miui.tsmclient.util.f3#n(Context, CardInfo)`
- **Target class & method**: `com.miui.tsmclient.util.f3#n(Context, com.miui.tsmclient.entity.CardInfo)`
- **Original purpose**: Preloads notification card artwork for a `CardInfo` via Glide using `mCardArt`.
- **Hook behavior**: Skips `chain.proceed()` and returns `null` when `cardInfo.mAid` is synthetic; otherwise proceeds.
- **Impact**: Background notification-icon preloading.
- **Purpose**: Prevents pointless Glide requests and errors when preloading synthetic cards.

#### 18. `k7.n0#E7()`
- **Target class & method**: `k7.n0#E7()` (`SwitchCardFragment`)
- **Original purpose**: Decides whether the currently selected card in the swipe picker requires fingerprint verification before use while locked.
- **Hook behavior**: Reads `H0` (`stackItem`), extracts `CardInfo` via `a()` (fallback field `f14164a`), and checks `mAid`. For standard or enhanced HCE cards, computes `needFp` via `shouldRequireFingerprint(...)` / `shouldRequireFingerprintForEnhanced(...)`, writes both `mIsSecure = needFp` and `mFingerAuthFlag = if (needFp) 0 else 1`, and returns `needFp`. Non-synthetic cards proceed normally.
- **Impact**: Lockscreen fingerprint prompt inside `DoubleClickActivity` and downstream checks against `MifareCardInfo.isSecure()` (`mFingerAuthFlag != 1`).
- **Purpose**: Reuses Xiaomi's native fingerprint prompt while keeping `mIsSecure` and `mFingerAuthFlag` consistent.

#### 19. `k7.n0#Z6(CardInfo)`
- **Target class & method**: `k7.n0#Z6(com.miui.tsmclient.entity.CardInfo)` (fallback: unique `private void *(CardInfo)` method)
- **Original purpose**: Performs transient card activation when the user picks a card inside the double-press picker.
- **Hook behavior**: For standard/enhanced HCE cards, calls `notifier.activateStandardCard(...)` or `notifier.activateEnhancedCard(...)` (broadcasts `persistent = false` and posts `ContactLessPayEvent.ENABLE_PAY`) and returns `null`. For non-synthetic cards, calls `notifier.deactivate(context)` to clear the transient slot before proceeding.
- **Impact**: Transient NFC routing state while switching cards inside the picker.
- **Purpose**: Temporarily routes NFC traffic to the picked HCE card without overwriting the user's configured default card.

#### 20. `CardStackAdapter#onCardsPoppedUp()`
- **Target class & method**: `com.miui.tsmclient.ui.quick.CardStackAdapter#onCardsPoppedUp()`
- **Original purpose**: Callback invoked when the card stack pops up / expands in the double-press picker.
- **Hook behavior**: Calls `notifier.deactivate(mContext)` (`persistent = false`) before proceeding.
- **Impact**: The `transientTarget` slot in `com.android.nfc` when expanding the wallet stack.
- **Purpose**: Releases any transient hijack when no single card is focused (falling back to the default HCE card if set, or eSE otherwise).

#### 21. `DoubleClickActivity#onPause()` / `onDestroy()`
- **Target class & method**: `com.miui.tsmclient.ui.quick.DoubleClickActivity#onPause()` and `onDestroy()`
- **Original purpose**: Lifecycle callbacks when the double-press picker pauses or is destroyed.
- **Hook behavior**: Calls `notifier.deactivate(this)` (`persistent = false`) before proceeding.
- **Impact**: The `transientTarget` slot after leaving the picker.
- **Purpose**: Guarantees transient HCE overrides do not linger once the double-press session ends.

---

### MiPayHCEKit native UI and bridge (`wallet/kit/` / `HyperOsSymbols.kt`)

Source:
- Core layer: `app/src/main/java/com/akinachan/mipayhce/xposed/core/kit/wallet/WalletKitBridgeClient.kt`, `WalletKitOverlayStore.kt`
- Adapter layer: `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/wallet/kit/` (`HyperOsKitUiHook.kt`, `HyperOsKitBalanceController.kt`, `HyperOsKitTransactionController.kt`, `HyperOsKitReflectHelper.kt`) and `HyperOsSymbols.kt`

| Role | HyperOS 3 (`HYPER_OS_3`) | HyperOS 4 (`HYPER_OS_4`) |
| :--- | :--- | :--- |
| `SwitchCardFragment` | `k7.n0` | `l7.l0` |
| `onViewCreated` | `b2(View, Bundle)` | `L1(View, Bundle)` |
| Balance update method | `n7(boolean)` | `W6(boolean)` |
| Flip UI toggle | `v9()` | `Z8()` |
| Transaction result display | `q8(HciEventInfo)` | `W7(HciEventInfo)` |
| Recharge click listener | `k7.n0$h#b(View)` | `l7.l0$h#b(View)` |
| Blur manager | `k7.g#h().o(Context, View)` | `l7.g#i().p(Context, View)` |
| Simple swipe util / Island check | `com.miui.tsmclient.util.f3` / `f5.j` | `com.miui.tsmclient.util.l3` / `f5.m` |

#### 21b. `Application#onCreate()` / `CardInfoManager#getAll` (early context capture and bridge registration)
- **Target class & method**: `android.app.Application#onCreate()`, `com.miui.tsmclient.entity.CardInfoManager#getAll(CacheLauncher)`
- **Original purpose**: Process initialization and card list queries.
- **Hook behavior**: Captures `Application` / `mContext` and triggers `WalletKitBridgeClient.ensureRegistered(ctx)` via `listener.onWalletContextReady(ctx)`, sending `ACTION_REGISTER_TSM_KIT_BRIDGE` with an immutable `PendingIntent` identity and `ITsmKitBridge.Stub` binder to `adapter.nfcPackages`.
- **Impact**: Main `com.miui.tsmclient` process startup.
- **Purpose**: Completes the NFC-to-TSM Binder handshake and syncs in-memory balance overlays before the user ever opens the picker.

#### 21c. `SwitchCardFragment#<onViewCreated>(View, Bundle)` / `onDestroyView()`
- **Target class & method**: `k7.n0#b2` (OS3) / `l7.l0#L1` (OS4) and `onDestroyView()`
- **Original purpose**: Creates and destroys the double-press picker fragment view.
- **Hook behavior**: Tracks the active `SwitchCardFragment` with a `WeakReference` and triggers bridge registration if needed; clears the reference on destroy.
- **Impact**: Foreground balance updates and foreground transaction results.
- **Purpose**: Gives `HyperOsKitUiHook` access to the visible picker without leaking the fragment.

#### 21d. `SwitchCardFragment#<updateBalance>(boolean)` / `<toggleFlipUi>()`
- **Target class & method**: `k7.n0#n7(boolean)` / `v9()` (OS3), `l7.l0#W6(boolean)` / `Z8()` (OS4)
- **Original purpose**: Lays out and toggles `layout_balance_reminder` and `btn_balance_reminder_recharge`; `toggleFlipUi` resets the recharge button visibility when flip-screen mode changes.
- **Hook behavior**: Keeps synthetic cards as `MifareCardInfo` (never flips `isTransCard()` or `isSupportRecharge`). When the card stack is collapsed on a synthetic card:
  - If `WalletKitOverlayStore` (via `listener.getBalanceOverlay(aid)`) holds an entry for `syntheticAid`, mirrors `balanceFen` into `cardInfo.mCardBalance`, positions `layout_balance_reminder`, applies blur, formats `trans_card_balance_reminder_content` directly (avoiding the native `-100` to `1000` yuan cap in `n4`/`w4`), and sets recharge button visibility to `showRechargeButton && !isFlipTinyScreen`. Runs fade-in (`U8`/`z8`) only when transitioning from hidden to visible.
  - If no overlay exists, clears animations and hides `layout_balance_reminder`.
  - After `<toggleFlipUi>()`, re-enforces hidden recharge button when `showRechargeButton == false`.
  - Live `updateCardBalance` notifications mutate text and button visibility in place without flickering when already visible, or re-run `<updateBalance>(true)` plus finger/resource repositioning when visibility toggles.
- **Impact**: Balance bar and recharge button on synthetic HCE cards inside `DoubleClickActivity`.
- **Purpose**: Lets MiPayHCEKit modules show and update balances without triggering cloud queries or `PayableCardInfo` casts.

#### 21e. `<rechargeClickListener>#b(View)`
- **Target class & method**: `k7.n0$h#b(View)` (OS3) / `l7.l0$h#b(View)` (OS4)
- **Original purpose**: Handles recharge button taps after `OnValidClickListener`'s 850ms debounce, dismissing keyguard and launching `RechargeActivity` or access-card settings.
- **Hook behavior**: Resolves the enclosing `SwitchCardFragment` by field type, reads `H0`/`J0` -> `CardInfo.mAid`, and for synthetic AIDs calls `listener.onRechargeButtonClicked(ctx, aid)` (forwarded via `WalletKitBridgeClient.notifyChargeButtonPressed`) and returns `null`.
- **Impact**: Recharge button clicks on synthetic cards.
- **Purpose**: Keeps native click debouncing while routing clicks to the scoped MiPayHCEKit module over `INfcKitBridge` instead of opening TSM's own screens.

#### 21f. `UploadHciEventWorker#t(Context, HciEventInfo, CardInfo, Location)`
- **Target class & method**: `com.miui.tsmclient.worker.UploadHciEventWorker#t(Context, HciEventInfo, CardInfo, Location)`
- **Original purpose**: Uploads HCI transaction telemetry to Xiaomi Cloud.
- **Hook behavior**: Skips `chain.proceed()` and returns `null` when `cardInfo.mAid` or `hciEventInfo`'s AID is synthetic.
- **Impact**: Cloud upload worker invoked by `<showHciResult>`.
- **Purpose**: Prevents synthetic MiPayHCEKit transaction events from being sent to Xiaomi servers.

#### 21g. `SwitchCardFragment#<showHciResult>(HciEventInfo)`
- **Target class & method**: `k7.n0#q8(HciEventInfo)` (OS3) / `l7.l0#W7(HciEventInfo)` (OS4)
- **Original purpose**: Animates the result footer inside the top `SlideView` (icon, status, amount, time, sound, haptics) and schedules dismissal.
- **Hook behavior**: Foreground calls build a `NonTransaction` `HciEventInfo` carrying `kit_synthetic_tx`, `kit_has_amount`, `kit_amount_fen`, and `kit_message` in `mExtra`, clear any prior footer via `topSlideView.b()`, and invoke `q8`/`W7`. The post-hook updates `trade_amount`, `trade_amount_symbol`, and `trade_status` for synthetic AIDs.
- **Impact**: Transaction result footer while `DoubleClickActivity` is open.
- **Purpose**: Reuses native success/failure icons and 800ms auto-close while supporting arbitrary amounts.

#### 21h. `SimpleCardSwipingNotificationUtils` (`f3` / `l3`) `#m`, `#l`, `#d`
- **Target class & method**: `com.miui.tsmclient.util.f3` (OS3) / `com.miui.tsmclient.util.l3` (OS4) methods `m(Context, CardInfo, HciEventInfo)` (title), `l(Context, CardInfo, HciEventInfo)` (subtitle), and `d(Context, CardInfo, HciEventInfo, Icon)` (`RemoteViews`)
- **Original purpose**: Builds Dynamic Island and Simple Swipe notification content. Native code ignores amount and failure state for `isMiFareCard() == true`.
- **Hook behavior**: Acts only when `hciEventInfo != null` and `cardInfo.mAid` is synthetic (leaving `hciEventInfo == null` `RF_ON` prompts untouched):
  - `m`: returns the native success/failure label or custom failure message.
  - `l`: joins formatted amount, volatile balance overlay, and optional message (reusing `simple_card_swiping_status_content` when applicable).
  - `d`: hides `btn_right`, shows `iv_right_icon`, and sets `simple_card_swiping_successed` or `simple_card_swiping_failed`.
- **Impact**: Background transaction notifications triggered via `f5.j.a` / `f5.m.a` (falling back to `DoubleClickActivity` when Island is unavailable).
- **Purpose**: Displays transaction outcome, amount, and balance for synthetic `MifareCardInfo` cards inside Dynamic Island notifications.

---

## `com.android.nfc` / `com.google.android.nfc` hooks

Source: `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/nfc/` (`HyperOsNfcInjector.kt`, `HyperOsNfcServiceHooks.kt`, `HyperOsNfcRoutingExecutor.kt`) and `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/aosp/` (`AospAidRoutingInjector.kt`, `AospHostEmulationInjector.kt`, `AospNfcRoutingConstants.kt`).

`HyperOsNfcServiceHooks.hookSeRoutingBridge()` uses the unified HyperOS 4 lookup strategy: it loads `com.android.nfc.NfcService$MiNfcAdapterService` directly first, then falls back to scanning `NfcService.declaredClasses` with per-class `try-catch` guards.

> **System default wallet gating**: All NFC-side routing overrides, `RF_ON` wake-ups, APDU forwarding, and custom UID/ATS writes apply only when the real system default wallet is **Mi Wallet** (`ROUTE_ID_SMX = 1`). When switched to **HCE Wallet** (`0`) or any other wallet, the module suspends itself and resets custom UID/ATS back to native Android behavior.

#### 22. `NfcService` constructors
- **Target class & method**: All declared constructors of `com.android.nfc.NfcService`
- **Original purpose**: Initializes the system NFC service, `DeviceHost`, and service context.
- **Hook behavior**: Proceeds with construction, caches `nfcServiceInstance` and `nfcContext` (from constructor args or `mContext`), calls `listener.onNfcServiceReady(ctx)` to attach `KitRuntimeHub`, and idempotently registers the receiver for `ACTION_SET_ACTIVE_HCE`, `ACTION_WAKE_ENHANCE_HCE` (`EnhanceHceWakeHelper`), and `ACTION_REGISTER_TSM_KIT_BRIDGE` (`KitWalletBridgeServer`) with `RECEIVER_EXPORTED` on API 33+. Method handles for `sendData`, `isNfcEnabled`, `getNciVersion`, `computeRoutingParameters`, `commitRouting`, and `applyRouting_ext` are resolved during hook installation.
- **Impact**: Control entry point and IPC broadcast listener inside `com.android.nfc` / `com.google.android.nfc`.
- **Purpose**: Establishes the control channel from TSM and caches handles required for routing commits, discovery toggling, and APDU replies.

#### 23. `NfcService#getDefaultSeSetting()`
- **Target class & method**: `com.android.nfc.NfcService#getDefaultSeSetting()`
- **Original purpose**: Returns the internal default secure-element/wallet route (e.g., Host `0` or eSE `1`).
- **Hook behavior**: Returns `ROUTE_HOST (0)` when `bypassDefaultSeSpoof.get() != true` and `stateManager.currentValidTarget() != null`; otherwise proceeds normally.
- **Impact**: Internal `NfcService` routing decisions (excluding callers wrapped by the `getSeRouting()` bypass flag).
- **Purpose**: Steers internal default routing to Host (DH) while an HCE target is active.

#### 24. `NfcService$*#getSeRouting()`
- **Target class & method**: `getSeRouting()` on any inner class declared in `com.android.nfc.NfcService` (e.g., AIDL binder stub)
- **Original purpose**: Exposes the device's configured default wallet/SE routing to external callers such as Xiaomi Wallet (`MiNfcAdapter.getSeRouting()`).
- **Hook behavior**: Sets `ThreadLocal<Boolean>` `bypassDefaultSeSpoof` to `true` around `chain.proceed()`, clearing it in `finally`.
- **Impact**: Only re-entrant calls to `getDefaultSeSetting()` on the same thread during `getSeRouting()`.
- **Purpose**: Prevents `DoubleClickActivity` from seeing `0` and showing "Set Mi Wallet as your default wallet or payment method first" when a default HCE card is active.

#### 24b. `NfcService$*#setSeRouting(int)`
- **Target class & method**: `setSeRouting(int)` on any inner class declared in `com.android.nfc.NfcService` (`MiNfcAdapterService` AIDL implementation)
- **Original purpose**: Switches the system default wallet (`0 = HCE Wallet`, `1 = Mi Wallet / eSE`, `2 = SIM`), updates `PREF_SET_DEFAULT_ROUTE_ID`, and clears/rebuilds/commits the NFCC routing table.
- **Hook behavior**: Temporarily sets `walletSwitchBypass = true` around `chain.proceed()` so `setDefaultWallet`, `onNfcEnabled`, `computeRoutingParameters`, and `commitRouting` execute natively. After resetting the flag in `finally`, reads the real default wallet and calls `listener.onSystemWalletChanged(nowMiWallet)`. Switching away from Mi Wallet cancels deferred actions, clears the transient slot, unbinds the forwarder, and calls `resetRadioIdentity()` to restore random UID and default ATS. Switching back to Mi Wallet re-activates any stored `defaultTarget` when no transient target is active.
- **Impact**: Global NFC routing, discovery, `RF_ON` wake-up, APDU forwarding, and custom UID/ATS state across wallet switches.
- **Purpose**: Ensures selecting HCE Wallet in system settings fully restores native Android card emulation (no MiPay popup, no leftover custom UID/ATS), while switching back to Mi Wallet seamlessly resumes hijacking.

#### 25. `NfcService#GetDefaultRouteEntry()`
- **Target class & method**: `com.android.nfc.NfcService#GetDefaultRouteEntry()`
- **Original purpose**: Returns the packed default route entry (route in upper byte, power-state bitmask in lower byte) programmed into the NFCC.
- **Hook behavior**: Returns `HOST_DEFAULT_ROUTE_ENTRY` (`0x0039`, i.e., `ROUTE_HOST = 0` and `POWER_STATE_HOST_ALL = 0x39`) when an HCE target is active; otherwise proceeds.
- **Impact**: Default routing entry programmed into the NFCC.
- **Purpose**: Directs default traffic to Host across all screen/lock power states (`0x39 = 0x01 | 0x08 | 0x10 | 0x20`).

#### 26. `NfcService#getConfiguredDefaultRouteEntry()`
- **Target class & method**: `com.android.nfc.NfcService#getConfiguredDefaultRouteEntry()`
- **Original purpose**: Returns the configured default route entry used by routing calculation routines.
- **Hook behavior**: Returns `HOST_DEFAULT_ROUTE_ENTRY (0x0039)` when an HCE target is active; otherwise proceeds.
- **Impact**: Default route input for `computeAndSetRoutingParameters()`.
- **Purpose**: Stops routing recalculation from reverting the default route back to eSE.

#### 27. `NfcService#computeAndSetRoutingParameters()`
- **Target class & method**: `com.android.nfc.NfcService#computeAndSetRoutingParameters()`
- **Original purpose**: Computes and pushes protocol and technology routing entries to `mDeviceHost`.
- **Hook behavior**: When an HCE target is active, skips the original method and calls `routingExecutor.applyHostProtocolAndTechRouting(this)`, setting Protocol ISO-DEP (`2, 1`) and Tech A/B/F (`1, 7`) to `HOST (0)` with power state `0x39` (plus `(2, 32, 0, 0x39)` and `(2, 4, 0, 1)` when `getNciVersion() == 16`). Otherwise proceeds.
- **Impact**: Hardware-level protocol and technology routing in the NFCC.
- **Purpose**: Ensures RF activation routes directly to Host (DH) rather than being captured by eSE.

#### 28. `NfcService#computeDiscoveryParameters(int)`
- **Target class & method**: `com.android.nfc.NfcService#computeDiscoveryParameters(int)`
- **Original purpose**: Builds discovery parameters for the given `screenState` (polling, listening, and Host routing flags).
- **Hook behavior**: Proceeds to obtain the parameter object; if `screenState >= 2`, an HCE target is active, and `mReaderModeParams == null`, sets `mEnableHostRouting = true`.
- **Impact**: Discovery configuration while locked or screen-off (`screenState >= 2`).
- **Purpose**: Fixes the case where locked/screen-off taps woke the UI with the right UID but failed APDU forwarding because Host routing stayed disabled.

#### 29. `AidRoutingManager#configureRouting(HashMap, boolean)`
- **Target class & method**: `com.android.nfc.cardemulation.AidRoutingManager#configureRouting(java.util.HashMap, boolean)`
- **Original purpose**: Commits the AID routing table and `force` flag to the NFCC.
- **Hook behavior**: When an HCE target is active, builds a new `modifiedMap` that retains only `isOnHost == true` entries forced to `route = 0, power = 0x39`, appends new `AidEntry` objects for each real AID of the target service (exact `0x00`, `*` prefix `0x10`, `#` subset `0x20`, all on-host with `power = 0x39`), and calls `chain.proceed(arrayOf(modifiedMap, force))` preserving the original `force` flag so background `updateRoutingLocked(false)` calls do not spuriously trigger `commitRouting()` and drop an active RF session. Otherwise proceeds normally.
- **Impact**: Hardware AID routing table and AID conflict resolution.
- **Purpose**: Eliminates off-host eSE AID preemption and ensures all target service AIDs route to Host across all power states.

#### 30. `HostEmulationManager#onHostEmulationActivated()`
- **Target class & method**: `com.android.nfc.cardemulation.HostEmulationManager#onHostEmulationActivated()`
- **Original purpose**: Invoked when a reader selects Host routing and starts a card-emulation session.
- **Hook behavior**: If an HCE target is active, sets `sessionIntercepted = true`, saves `activeRfTarget = target`, dispatches `kitRuntimeHub.onCardActived(target.syntheticAid, target.serviceKey)` asynchronously, and calls `ensureForwarder(target).prepareBind()`. In default-only mode (`defaultTarget != null && transientTarget == null`), starts `com.miui.tsmclient` with `com.miui.nfc.action.RF_ON` (`event_source = "key_rf_on"`) using a 2-second debounce. Otherwise clears `sessionIntercepted = false`. Always proceeds afterward.
- **Impact**: Service bind latency at session start and Xiaomi's foreground/Dynamic Island wake-up when tapping outside the picker.
- **Purpose**: Pre-warms cross-user `HostApduService` binding and triggers native `RF_ON` UX for default HCE cards.

#### 31. `HostEmulationManager#onHostEmulationData(byte[])`
- **Target class & method**: `com.android.nfc.cardemulation.HostEmulationManager#onHostEmulationData(byte[])`
- **Original purpose**: Dispatches each incoming APDU byte array during a Host card-emulation session.
- **Hook behavior**: When an HCE target is active and `apdu` is non-null, sets `sessionIntercepted = true`. If `activeRfTarget == null` it emits `onCardActived`, or if the target card changed mid-session it emits `onCardDeactived` then `onCardActived`. It then calls `ensureForwarder(target).forwardApdu(apdu)` (responses return via `NfcService.sendData(byte[])`, followed by `onApduResponseSent` dispatching `onPhoneSentApdu`), emits `onPhoneReceivedApdu` asynchronously, skips `chain.proceed()`, and returns `null`. Otherwise proceeds.
- **Impact**: All incoming APDU traffic while an HCE target is active.
- **Purpose**: Bypasses Android's default `AidCache` routing to deliver APDUs directly to the selected MiPay HCE service.

#### 32. `HostEmulationManager#onHostEmulationDeactivated()`
- **Target class & method**: `com.android.nfc.cardemulation.HostEmulationManager#onHostEmulationDeactivated()`
- **Original purpose**: Invoked when the RF field drops or the reader leaves Host card emulation.
- **Hook behavior**: If `sessionIntercepted == true`, dispatches `kitRuntimeHub.onCardDeactived`, clears `activeRfTarget`, calls `forwarder?.onDeactivated()` (sending `MSG_DEACTIVATED` / `DEACTIVATION_LINK_LOSS`), and resets `sessionIntercepted = false`, then flushes any deferred routing action and proceeds.
- **Impact**: Session teardown notification and state reset on the proxied `HostApduService`.
- **Purpose**: Preserves standard `HostApduService` lifecycle semantics.

---

## MiPayHCEKit NFC runtime (`xposed/core/kit/nfc/`)

`KitRuntimeHub` manages third-party bidirectional AIDL sessions inside `com.android.nfc` without adding extra hooks:

- `KitConfigStore`: watches `KEY_KIT_MODULES_JSON` and `KEY_CARDS_JSON` in `RemotePreferences`, re-verifies `ACTION_MODULE_SERVICE` (`setPackage` + exact component match), API version compatibility, module UID, and `META_DATA_STATIC_SCOPE` intersection via `PackageManager`, and maps standard/extended `cardId` values back to `serviceKey`.
- `KitModuleConnection`: handles `bindServiceAsUser`, backoff reconnects (1s to 30s), and per-module single-thread daemon dispatch (`MiPayHCEKit-Disp-<shortName>`). On unload, it invalidates the host binder, clears owned volatile balances, sends `oneway onModuleUnloaded`, and unbinds after 300ms.
- `KitHostBinderImpl`: per-session `IMiPayHCEKitHost.Stub` checking session liveness, `Binder.getCallingUid()`, and live scope config on every call. `startActivity` and `startService` require an explicit non-blank `ComponentName`, `selector == null`, and a target package in the module itself or its active scoped services, stripping all four `FLAG_GRANT_*_URI_PERMISSION` bits before launching under `Binder.clearCallingIdentity()`.
- `KitWalletBridgeServer`: authenticates `ACTION_REGISTER_TSM_KIT_BRIDGE` by verifying `PendingIntent` `creatorPackage` and `creatorUid` against the UID of packages in `SystemAdapter.walletPackages`, and checks calling UID in `INfcKitBridge#onChargeButtonPressed`. Balance overlays live only in memory (`ConcurrentHashMap`) and push via `syncBalanceOverlays` when the wallet connects.

---

## Orphan config garbage collection (`OrphanCardPolicy` / `HyperOsOrphanCleaner`)

Source:
- Core policy: `app/src/main/java/com/akinachan/mipayhce/xposed/core/wallet/store/OrphanCardPolicy.kt`
- HyperOS implementation: `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/wallet/HyperOsOrphanCleaner.kt`

`OrphanCardPolicy` runs on a single background thread (`MiPayHCE-GC`) with a 500ms debounce, triggered by `WalletCardStore` config updates and `WalletFeatureController.onSystemStateSynced`. Using set-diff reconciliation, it distinguishes deleted vs. disabled-or-deleted synthetic AIDs (extended-service sub-cards are only removed after `get_cards` succeeds in the current session), then delegates removal to `WalletInjectionPort.cleanupOrphanCards(...)`:

- **Geofences**: Reads the fence map from `com.miui.tsmclient.geofence.b#k(Context)` (checking `a`, `f11081a`, and `f11289a`) and invokes `com.miui.tsmclient.geofence.g#p().i(aid)` for deleted synthetic AIDs.
- **Custom time-slot rules**: Reads `RfCardsCustomTimeManager#getInstance(Context).getCustomTimeCards()` and calls `delete(aid)` for deleted synthetic AIDs.
- **Default & quick-pick prefs**: Checks `HyperOsSymbols.prefUtilClass` (`com.miui.tsmclient.util.r2` on OS3, `com.miui.tsmclient.util.w2` on OS4) default RF card (`h`/`v`) and `key_rf_intelligent_quick_card_aid` (`j`/`t`), clearing entries that point to disabled or deleted synthetic AIDs.
- **Active record & route release**: Checks `InternalDaemonService$a#d()`, clears matching records via `c()`, and triggers `onCardDeactivated(..., ActivationMode.PERSISTENT)`. If any state changed, invokes `DaemonService#i(Context)` (`INIT_SE_CARDS`) to resync.

---

## Native / NCI parameter control

- **JNI bridge**: `com.akinachan.mipayhce.xposed.common.nfc.NciNativeBridge`. It stays in `xposed.common.nfc` to match static JNI symbol names in `app/src/main/native/jni/nci_jni_bridge.cpp`.
- **Symbol lookup**: `app/src/main/native/nci/nci_symbol_resolver.cpp` uses `dl_iterate_phdr` to scan `PT_DYNAMIC` `DT_GNU_HASH` / `DT_HASH` tables (requiring `st_shndx != SHN_UNDEF`) for `NFA_SetConfig`, working with non-zero offset `mmap` libraries inside `NQNfcNci-v1.apk`.
- **Update sequence**: in `HyperOsNfcRoutingExecutor.reapplyRouting()`, `APPLY_TARGET` sends `MSG_TECH_AUTO_RECOVERY (1001)` before `commitRouting()`. Afterwards it pauses discovery (`applyRouting_ext(false)`), invokes `setCustomUid` / `setCustomAts`, sleeps 30ms, and resumes discovery (`applyRouting_ext(true)`).

| Parameter | NCI PMID | Behavior and restore value |
| :--- | :--- | :--- |
| `LA_NFCID1` | `0x33` | Custom 4-, 7-, or 10-byte UID; passes `len=0` for default UID or eSE restore |
| `LI_A_RATS_TB1` | `0x58` | Custom ATS TB1; restores to `0x41` |
| `LA_HIST_BY` | `0x59` | Custom ATS Historical Bytes (up to 15 bytes); cleared on restore |
| `LI_A_RATS_TC1` | `0x5C` | Custom ATS TC1; restores to `0x00` |

---

## Dual-slot state machine

Source: `app/src/main/java/com/akinachan/mipayhce/xposed/core/nfc/state/NfcTargetStateManager.kt`

| Broadcast | `transientTarget` | Behavior |
| :--- | :--- | :--- |
| `active=true, persistent=true` | Empty | Updates `defaultTarget`; skips NFCC reset if already hijacked with the same routing config, otherwise applies persistent routing |
| `active=true, persistent=true` | Active | Updates `defaultTarget` only, leaving the active double-press session intact |
| `active=false, persistent=true` | Empty | Clears `defaultTarget` and restores eSE routing |
| `active=false, persistent=true` | Active | Clears `defaultTarget` only, keeping the transient session |
| `active=true, persistent=false` | Any | Updates `transientTarget` and resets the 65s TTL; skips NFCC reset if it matches the active routing config |
| `active=false, persistent=false` (or TTL expired) | Any | Clears `transientTarget`; switches back to `defaultTarget` if present and different, keeps current routing if identical, or restores eSE if no `defaultTarget` is set |

---

## `xposed/` directory layout

```text
app/src/main/aidl/com/akinachan/mipayhce/xposed/common/kit/
├── INfcKitBridge.aidl                  # Wallet -> NFC internal oneway bridge (recharge button)
└── ITsmKitBridge.aidl                  # NFC -> Wallet internal oneway bridge (tx result / balances)

app/src/main/java/com/akinachan/mipayhce/xposed/
├── MiPayHceModule.kt                   # libxposed entry point, dispatches via SystemAdapterRegistry
├── common/
│   ├── ReflectUtils.kt                 # Reflection field helpers and JSON utilities
│   └── nfc/
│       └── NciNativeBridge.kt          # JNI bridge (fixed package for static JNI symbols)
├── core/                               # Feature layer (no ROM classes, symbols, or View code)
│   ├── port/
│   │   ├── PortModels.kt               # RoutingAction, ActivationMode, CardCategory, descriptors
│   │   ├── SystemAdapter.kt            # Adapter entry contract
│   │   ├── NfcInjectionPort.kt         # NFC injection port and NfcEventListener
│   │   └── WalletInjectionPort.kt      # Wallet injection port and WalletEventListener
│   ├── nfc/
│   │   ├── NfcFeatureController.kt     # NFC controller (broadcasts, deferred routing, Kit hub)
│   │   ├── forward/HceApduForwarder.kt # Cross-user HostApduService bind and APDU forwarding
│   │   ├── state/
│   │   │   ├── ActiveHceTarget.kt      # Target card model (syntheticAid, persistent, TTL)
│   │   │   └── NfcTargetStateManager.kt# Dual-slot state machine and wallet-switch suspend
│   │   └── wake/EnhanceHceWakeHelper.kt# ACTION_WAKE_ENHANCE_HCE wake helper for extended apps
│   ├── wallet/
│   │   ├── WalletFeatureController.kt  # Wallet controller
│   │   ├── bridge/ActivationBroadcaster.kt # ACTION_SET_ACTIVE_HCE broadcasts and enhanced callbacks
│   │   ├── media/CardCoverLoader.kt    # Cover decoding, 3-tier cache, gradient fallback (raw Bitmap)
│   │   └── store/
│   │       ├── OrphanCardPolicy.kt     # Orphan set-diff policy and 500ms debounced executor
│   │       ├── WalletCardStore.kt      # RemotePreferences listener, caches, AID lookup
│   │       └── WalletEnhancedCardRepository.kt # Dual-tier snapshot cache and async wake refresh
│   └── kit/
│       ├── nfc/
│       │   ├── KitConfigStore.kt       # RemotePreferences, static scope intersection, UID check
│       │   ├── KitHostBinderImpl.kt    # Per-session IMiPayHCEKitHost and Intent sanitization
│       │   ├── KitModuleConnection.kt  # Binding, backoff reconnect, single-thread dispatch
│       │   ├── KitRuntimeHub.kt        # NFC-side MiPayHCEKit coordinator
│       │   └── KitWalletBridgeServer.kt# Wallet bridge UID-verified via adapter.walletPackages
│       └── wallet/
│           ├── WalletKitBridgeClient.kt# Wallet bridge registration (PendingIntent) and reconnect
│           └── WalletKitOverlayStore.kt# Volatile in-memory balance overlay map
└── adapter/                            # Injection layer (ROM implementations)
    ├── SystemAdapterRegistry.kt        # Adapter registry, priority resolution, dynamic scope list
    ├── aosp/
    │   ├── AospAidRoutingInjector.kt   # Standard AidRoutingManager.configureRouting hook
    │   ├── AospHostEmulationInjector.kt# Standard HostEmulationManager hook
    │   └── AospNfcRoutingConstants.kt  # Routing and power-state constants
    └── hyperos/                        # Unified HyperOS 3 / 4 adapter
        ├── HyperOsSystemAdapter.kt     # Device detection, version dispatch, port factory
        ├── HyperOsSymbols.kt           # HyperOS 3 / 4 obfuscated symbol table
        ├── nfc/
        │   ├── HyperOsNfcInjector.kt   # NfcInjectionPort orchestrator and debounced RF_ON
        │   ├── HyperOsNfcServiceHooks.kt # NfcService hooks and MiNfcAdapterService lookup
        │   └── HyperOsNfcRoutingExecutor.kt # Single-thread routing rebuild and NCI writes
        └── wallet/
            ├── HyperOsWalletInjector.kt     # WalletInjectionPort orchestrator and EventBus post
            ├── HyperOsCardManagerHook.kt    # Read-only CardInfoManager injection, real AIDs, barriers
            ├── HyperOsDaemonHook.kt         # InternalDaemonService / NfcEventMonitorService hooks
            ├── HyperOsQuickSwipeHook.kt     # Picker, settings icons, notification icons, fp gate
            ├── HyperOsSlideViewRenderer.kt  # SlideView binding and thumbnail/notification icons
            ├── HyperOsSyntheticCardFactory.kt # Safe MifareCardInfo (CPU access card) factory
            ├── HyperOsOrphanCleaner.kt      # Geofence, time-rule, r2|w2, ActivateRecord cleanup
            └── kit/
                ├── HyperOsKitUiHook.kt            # Lifecycle, context capture, UploadHciEventWorker guard
                ├── HyperOsKitBalanceController.kt # Balance bar rendering, blur, recharge click
                ├── HyperOsKitTransactionController.kt # Foreground result, Island/DoubleClick, HciEventInfo
                └── HyperOsKitReflectHelper.kt     # Reflection, resource, and amount helpers
```
