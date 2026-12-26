# System Adapter Guide

MiPayHCE splits its Xposed code into a feature layer (`xposed/core/`) and an injection layer (`xposed/adapter/`), connected through interfaces in `xposed/core/port/`. Adding support for another Android ROM or wallet normally means writing a new package under `xposed/adapter/<rom>/` and registering it in `SystemAdapterRegistry`, leaving the core layer, main app UI, and MiPayHCEKit protocol unchanged.

## Layer boundaries

- The feature layer (`xposed/core/`) owns the dual-slot state machine, APDU forwarding, remote preference loading, extended-card caching, raw cover decoding, orphan-card policy, and the MiPayHCEKit runtime. It holds no vendor class names, obfuscated symbols, hardcoded wallet packages, or Android `View`/`Drawable`/`Icon` references.
- The port layer (`xposed/core/port/`) defines `SystemAdapter`, `NfcInjectionPort` / `NfcEventListener`, `WalletInjectionPort` / `WalletEventListener`, and plain models in `PortModels.kt`.
- The injection layer (`xposed/adapter/`) handles ROM detection, hooks into vendor NFC and wallet processes, synthetic card creation, cover cropping and binding, and vendor-specific UI or cleanup actions.

`WalletEventListener.loadCardCover(context, cardId)` returns only the raw `Bitmap`. Scaling, corner rounding, `RoundedBitmapDrawable` creation, and notification `Icon` conversion belong inside each adapter.

## 1. Implement `SystemAdapter`

Create an entry class under `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/<rom>/` implementing `com.akinachan.mipayhce.xposed.core.port.SystemAdapter`:

```kotlin
package com.akinachan.mipayhce.xposed.adapter.example

import com.akinachan.mipayhce.xposed.core.port.NfcInjectionPort
import com.akinachan.mipayhce.xposed.core.port.SystemAdapter
import com.akinachan.mipayhce.xposed.core.port.WalletInjectionPort
import io.github.libxposed.api.XposedModule

class ExampleSystemAdapter : SystemAdapter {
    override val id: String = "example"
    override val displayName: String = "ExampleOS"
    override val priority: Int = 20

    override val nfcPackages: Set<String> = setOf("com.android.nfc")
    override val walletPackages: Set<String> = setOf("com.vendor.wallet")

    override fun matches(): Boolean {
        // Check vendor system properties or classes; return false on other ROMs
        return false
    }

    override fun createNfcPort(module: XposedModule): NfcInjectionPort {
        return ExampleNfcInjector(module)
    }

    override fun createWalletPort(module: XposedModule): WalletInjectionPort {
        return ExampleWalletInjector(module)
    }
}
```

`SystemAdapterRegistry.resolve()` sorts registered adapters by descending `priority` and returns the first one where `matches()` returns `true`.

Keep `matches()` strict (for example, checking vendor `ro.*` properties) so it returns `false` on unrelated devices. Give more specific adapters a higher `priority`. `nfcPackages` and `walletPackages` drive process filtering, `MiPayHceModule` dispatch, dynamic scope requests, and `KitWalletBridgeServer` caller UID verification.

## 2. Implement `NfcInjectionPort`

Implement `NfcInjectionPort` and forward hooked NFC events to `NfcEventListener`:

```kotlin
interface NfcInjectionPort {
    fun install(classLoader: ClassLoader, listener: NfcEventListener)
    fun isSystemWalletSelected(): Boolean
    fun reapplyRouting(action: RoutingAction, reason: String)
    fun sendApduResponse(data: ByteArray)

    fun setCustomUid(uidBytes: ByteArray?): Int = NciNativeBridge.setUid(uidBytes)
    fun setCustomAts(atsBytes: ByteArray?): Int = NciNativeBridge.setAts(atsBytes)
    fun resetRadioIdentity(reason: String) {}
    fun onDefaultCardRfActivated(target: ActiveHceTarget) {}
}
```

Required methods:

- `install(classLoader, listener)`: Hook the NFC service, call `listener.onNfcServiceReady(context)` once the service instance and `Context` are captured, report default-wallet switches with `listener.onSystemWalletChanged(isSystemWalletSelected)`, and redirect routing/discovery parameters to HOST while `listener.getActiveTarget() != null`.
- `isSystemWalletSelected()`: Return whether the ROM's native wallet is currently selected as the real system default wallet. Make sure internal default-SE spoofing does not distort this reading.
- `reapplyRouting(action, reason)`: Rebuild and commit NFCC routing on a single worker thread for `RoutingAction.APPLY_TARGET` or `RoutingAction.RESTORE_DEFAULT`. When writing or clearing UID/ATS, pause discovery, invoke `setCustomUid` / `setCustomAts`, wait briefly, and resume discovery.
- `sendApduResponse(data)`: Deliver APDU responses from `HostApduService` back to the NFCC (typically via `NfcService.sendData(byte[])` on AOSP-based stacks).

Optional methods with default implementations:

- `setCustomUid` and `setCustomAts` delegate to `NciNativeBridge` (kept under `xposed.common.nfc` to match static JNI symbols). Override them if a device uses a different NFC stack.
- `resetRadioIdentity(reason)` resets modified UID/ATS values without rebuilding the routing table when the user switches away from the system wallet.
- `onDefaultCardRfActivated(target)` runs only in default-only mode when an RF field activates. HyperOS uses it to send `com.miui.nfc.action.RF_ON`; ROMs without a matching prompt can leave it empty.

### Reusing `adapter/aosp/`

Standard AOSP hooks already live under `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/aosp/`:

- `AospAidRoutingInjector` hooks `AidRoutingManager.configureRouting(HashMap, boolean)`, keeping on-host entries and adding the active target's real AIDs routed to HOST.
- `AospHostEmulationInjector` hooks `onHostEmulationActivated`, `onHostEmulationData`, and `onHostEmulationDeactivated` and calls `listener.onRfSessionActivated()`, `listener.onApduReceived(apdu)`, and `listener.onRfSessionDeactivated()`.
- `AospNfcRoutingConstants` defines `ROUTE_HOST`, `ROUTE_ESE`, `POWER_STATE_HOST_ALL`, `HOST_DEFAULT_ROUTE_ENTRY`, and `AID_INFO_*`.

Most adapters can reuse these three classes and implement only the vendor-specific `NfcService` routing and wallet-selection hooks.

## 3. Implement `WalletInjectionPort`

All wallet hooks, cleanup, and Kit UI actions live directly on `WalletInjectionPort`, with default no-op or `false` implementations for optional capabilities:

```kotlin
interface WalletInjectionPort {
    fun install(classLoader: ClassLoader, listener: WalletEventListener)

    fun onVirtualCardActivated(cardId: String, mode: ActivationMode) {}
    fun cleanupOrphanCards(
        context: Context,
        isDeleted: (cardId: String) -> Boolean,
        isDisabledOrDeleted: (cardId: String) -> Boolean
    ) {}
    fun updateCardBalanceUi(cardId: String, overlay: BalanceOverlayData?) {}
    fun syncBalanceOverlaysUi(overlays: Map<String, BalanceOverlayData>) {}
    fun showTransactionResultUi(result: TransactionResultData): Boolean = false
}
```

You can bring up a new ROM incrementally. Start with `install()` handling card-list injection, write barriers, cover rendering, and activation/deactivation. Once tapping works reliably, add orphan cleanup, balance overlays, and transaction result UI.

Inside wallet hooks, interact with the feature layer through `WalletEventListener`:

- Context capture: call `listener.onWalletContextReady(context)` once a valid `Context` is available so the core layer can register the MiPayHCEKit bridge.
- Card lookup and guards: `isVirtualCard(cardId)`, `hasVirtualCards()`, `getInjectedCards(context)`, `findVirtualCard(context, cardId)`, and `getRealAids(cardId)`. Append injected cards to a copy of the wallet's returned list so internal caches stay clean, and guard database/cloud/eSE write methods with `isVirtualCard`.
- Biometric checks: `shouldRequireAuth(context, cardId)` returns `true`/`false` for virtual cards or `null` to defer to the wallet's original logic.
- Activation and state sync: use `ActivationMode.TRANSIENT` for picker switches and `ActivationMode.PERSISTENT` for default/daemon switches. Intercept the wallet's activation method when `listener.onCardActivated(...)` returns `true`; call `listener.onCardDeactivated(...)` before letting real cards proceed. Report boot, NFC toggle, and default-card resync events through `listener.onSystemStateSynced(context, activeCardId, alreadyActivatedInSync)`.
- Covers and Kit UI: `loadCardCover(context, cardId)` returns the raw `Bitmap`, `getBalanceOverlay(cardId)` reads volatile balance state, and `listener.onRechargeButtonClicked(context, cardId)` forwards recharge button taps.

Plain data models in `PortModels.kt`:

- `VirtualCardDescriptor`: `cardId`, `displayName`, `category` (`CardCategory.ACCESS`, `TRANSIT`, `PAYMENT`, `GENERIC`), `realAids`, `requireAuth`, `isEnhanced`.
- `BalanceOverlayData`: `balanceFen`, `showRechargeButton`.
- `TransactionResultData`: `cardId`, `success`, `hasAmount`, `amountFen`, `message`, optional `currentBalanceFen`.

## 4. Register the adapter and dynamic scope

1. Add the adapter instance to `registeredAdapters` in `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/SystemAdapterRegistry.kt`.
2. `app/src/main/resources/META-INF/xposed/module.prop` uses `staticScope=false`, and `scope.list` is empty.
3. When `XposedServiceBridge` binds to libxposed, it resolves the active adapter, intersects `nfcPackages + walletPackages` with installed packages via `PackageManager`, and calls `XposedService.requestScope()` (API 102) for any missing package. Users can also inspect the matched adapter and per-package scope status in Settings.
4. `app/src/main/AndroidManifest.xml` already declares `QUERY_ALL_PACKAGES`. If you ever drop that permission, add the new wallet package name to `<queries>`.

## 5. Reference implementation and checklist

Use `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/` as the reference:

- `HyperOsSystemAdapter.kt` and `HyperOsSymbols.kt`: supports both HyperOS 3 and HyperOS 4 through a single symbol table.
- `nfc/`: `HyperOsNfcInjector.kt`, `HyperOsNfcServiceHooks.kt`, `HyperOsNfcRoutingExecutor.kt`.
- `wallet/`: card manager, daemon, quick-swipe, slide-view renderer, synthetic card factory, orphan cleaner, and the split Kit UI controllers under `wallet/kit/`.

Before opening a pull request for a new adapter, verify:

- `xposed/core/` contains no ROM class names, obfuscated symbols, or hardcoded package names.
- Adapters do not import from each other.
- `matches()` returns `false` on unrelated ROMs.
- Synthetic cards never reach the wallet database, cloud endpoints, or eSE write APIs.
- `./gradlew :app:assembleDebug` succeeds with no new errors.
