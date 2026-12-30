# MiPayHCEKit (v1)

MiPayHCEKit is a standalone Kotlin SDK module in `MiPayHCEKit/` at the repository root. Third-party developers add this dependency and subclass `MiPayHCEKitService` to add features to existing standard or extended HCE services over bidirectional AIDL.

The persistent `com.android.nfc` (or `com.google.android.nfc`) process hosts module bindings and permission checks, and talks to `com.miui.tsmclient` over a UID-verified internal Binder bridge. MiPayHCE does not store business data for third-party modules; it stores only each module's enabled flag and selected scope.

## 1. Module layout and dependency

AIDL interfaces live in their own `src/main/aidl/` folder, separate from the Kotlin wrapper classes under `src/main/java/`:

```text
MiPayHCEKit/
├── build.gradle.kts
├── consumer-rules.pro
└── src/main/
    ├── AndroidManifest.xml
    ├── aidl/com/akinachan/mipayhce/kit/
    │   ├── IMiPayHCEKitModule.aidl         # oneway: host -> module async events
    │   └── IMiPayHCEKitHost.aidl           # sync: module -> host capability calls
    └── java/com/akinachan/mipayhce/kit/
        ├── MiPayHCEKitConstants.kt         # Action, meta-data keys, API version, result codes
        ├── MiPayHCEKitCardId.kt            # Parser/builder for syntheticAid card IDs
        ├── MiPayHCEKitCardInfo.kt          # Card info model returned by getScopedCards()
        ├── MiPayHCEKitHost.kt              # Kotlin wrapper around IMiPayHCEKitHost
        └── MiPayHCEKitService.kt           # Abstract Service base class for developers
```

### Depend from Maven Central (recommended)

Make sure `mavenCentral()` is enabled in your project (typically under `dependencyResolutionManagement.repositories` in `settings.gradle.kts`):

```kotlin
// build.gradle.kts (Kotlin DSL)
dependencies {
    implementation("com.akinachan:mipayhcekit:1.1.0")
}
```

```groovy
// build.gradle (Groovy)
dependencies {
    implementation 'com.akinachan:mipayhcekit:1.1.0'
}
```

- Requires `minSdk >= 29` in your app module.
- The current version is `1.1.0`; versions match the repository's `kit-v*` release tags (for example, `kit-v1.1.0`).

### Local module or AAR

For local source debugging, you can also include `:MiPayHCEKit` directly or drop a locally built AAR into `libs/`. `consumer-rules.pro` keeps the AIDL stubs and every subclass of `MiPayHCEKitService` intact under R8.

## 2. Manifest declaration and scope modes

Export a `<service>` extending `MiPayHCEKitService` with the `com.akinachan.mipayhce.kit.ACTION_MODULE_SERVICE` intent-filter and version meta-data:

```xml
<service
    android:name=".MyKitModuleService"
    android:exported="true">
    <intent-filter>
        <action android:name="com.akinachan.mipayhce.kit.ACTION_MODULE_SERVICE" />
    </intent-filter>

    <!-- Required: supported MiPayHCEKit version (currently v1) -->
    <meta-data
        android:name="com.akinachan.mipayhce.kit.version"
        android:value="1" />

    <!-- Optional: display name and description -->
    <meta-data
        android:name="com.akinachan.mipayhce.kit.name"
        android:value="Campus Card Helper" />
    <meta-data
        android:name="com.akinachan.mipayhce.kit.description"
        android:value="Shows card balance and handles quick top-ups" />

    <!-- Optional: scope declaration (choose static_scope or recommended_scope) -->
    <meta-data
        android:name="com.akinachan.mipayhce.kit.static_scope"
        android:resource="@array/kit_static_scope" />
    <!-- Or:
    <meta-data
        android:name="com.akinachan.mipayhce.kit.recommended_scope"
        android:value="com.example.hce/.CampusHceService,com.example.other" />
    -->
</service>
```

| Meta-data key | Required | Format | Notes |
| :--- | :---: | :--- | :--- |
| `com.akinachan.mipayhce.kit.version` | Yes | `Int` or numeric string | Currently `1`. If missing or outside `KIT_PROTOCOL_MIN_VERSION..KIT_PROTOCOL_MAX_VERSION`, the Modules tab disables the toggle and `com.android.nfc` refuses to bind |
| `com.akinachan.mipayhce.kit.name` | No | String or `@string/...` | Falls back to the service label, then the app name |
| `com.akinachan.mipayhce.kit.description` | No | String or `@string/...` | Shown on the module card in the Modules tab |
| `com.akinachan.mipayhce.kit.static_scope` | No | `@array/...`, `@string/...`, or `,`/`;`/newline-separated string | Static scope. Users can pick only declared HCE services, and `com.android.nfc` intersects the stored selection with the manifest declaration at runtime |
| `com.akinachan.mipayhce.kit.recommended_scope` | No | Same as above | Recommended scope. Matching services are pinned to the top with a Recommended badge, and users can still select any HCE service |

- If both `static_scope` and `recommended_scope` are declared, `static_scope` takes precedence.
- Omitting both allows free selection of any HCE service on the Modules tab.
- Scope entries accept either an exact service (`pkg/.MyHceService` or `pkg/pkg.MyHceService`) or a bare package name (`pkg`, matching every HCE service in that package).

### Declaring multiple modules in one APK

MiPayHCE discovers modules with `PackageManager.queryIntentServices()` and identifies them by `Service` component (`packageName/serviceClassName`) rather than by package name. A single APK can declare multiple `<service>` entries subclassing `MiPayHCEKitService` in `AndroidManifest.xml`. As long as each `<service>` declares `com.akinachan.mipayhce.kit.ACTION_MODULE_SERVICE` with its own `version`, `name`, `description`, and scope meta-data, MiPayHCE lists them as separate modules on the Modules tab.

The host stores the enabled flag and scope per service component. `com.android.nfc` binds each enabled `<service>` separately with `bindService()`, with its own `IMiPayHCEKitHost` session and event dispatcher queue, so their lifecycles and balance overlays stay independent.

By default, multiple `MiPayHCEKitService` components in the same APK share one process and app data directory. The SDK base class keeps `kitHost` and the callback queue per service instance, while any in-process caches or local storage (such as `SharedPreferences`) you add should be separated per module so they do not overwrite each other's settings.

## 3. Card ID format (`MiPayHCEKitCardId`)

Callbacks and host APIs reuse MiPayHCE's `syntheticAid` as the unique `cardId`:

- Standard HCE card: `MIPAY_HCE:<id>`
- Extended HCE card: `MIPAY_HCE:ENH:<packageName>/<serviceClassName>:<rawCardId>`

`MiPayHCEKitCardId` provides these helpers:

- `isStandardCard(cardId)` / `isExtendedCard(cardId)`
- `extractStandardCardId(cardId): String?`
- `extractExtendedServiceKey(cardId): String?`
- `extractExtendedRawCardId(cardId): String?`
- `buildStandardCardId(id)` / `buildExtendedCardId(serviceKey, rawCardId)`

## 4. Asynchronous event callbacks (`IMiPayHCEKitModule`)

`IMiPayHCEKitModule.aidl` is declared as a `oneway interface`. `com.android.nfc` assigns each enabled module its own single-thread daemon executor (`MiPayHCEKit-Disp-<shortName>`), delivering events in order with defensive `ByteArray` copies so APDU forwarding and NFC threads never block.

Inside the module process, `MiPayHCEKitService` dispatches incoming callbacks sequentially on a daemon `MiPayHCEKit-Callback` thread and catches unhandled exceptions so developer code cannot crash the binder thread.

| Callback | When it fires |
| :--- | :--- |
| `onModuleLoaded()` | Module is enabled, bound, and has received `IMiPayHCEKitHost`. If a scoped card is already active, `onCardSelected(cardId)` follows immediately |
| `onModuleUnloaded()` | Module is disabled, removed, unbound, or destroyed (fires at most once). The host clears balance overlays owned by that module |
| `onCardSelected(cardId: String)` | The active effective card enters scope (double-press picker, default card/smart selection, or switching back to Mi Wallet) |
| `onCardDeselected(cardId: String)` | The active card leaves scope, is cleared, hits the 65s timeout, or the user switches away from Mi Wallet |
| `onCardActived(cardId: String)` | A scoped card is active and the phone enters the reader's RF field |
| `onCardDeactived(cardId: String)` | The phone leaves the RF field or the session ends |
| `onPhoneReceivedApdu(cardId: String, apdu: ByteArray)` | An APDU from the reader arrives for the active scoped card |
| `onPhoneSentApdu(cardId: String, apdu: ByteArray)` | A response APDU from the active scoped card has been sent back to the NFCC |
| `onChargeButtonPressed(cardId: String)` | The user taps the recharge button on a scoped card in MiPay |

> If `onHostEmulationData` arrives without a preceding `onHostEmulationActivated`, or if the active card changes mid-session, the host emits `onCardActived` (and `onCardDeactived` for the previous card) so activation and deactivation stay paired.

## 5. Host capabilities (`IMiPayHCEKitHost`)

`MiPayHCEKitService` exposes matching `protected` helper methods (returning `RESULT_ERR_NOT_CONNECTED` when unbound), or you can call `kitHost: MiPayHCEKitHost?` directly.

### Privileged Activity / Service launch

- `launchActivity(intent: Intent): Int`
- `launchService(intent: Intent, foreground: Boolean = false): Int`

After validation, `com.android.nfc` calls `Binder.clearCallingIdentity()` and launches via `startActivityAsUser`, `startForegroundServiceAsUser`, or `startServiceAsUser` for the current user. Enforcement rules:

- `intent` must be non-null and `intent.selector` must be `null`.
- `intent.component` must be non-null with non-blank `packageName` and `className`.
- The target package must be either the module's own package or a package belonging to the module's currently active scoped HCE services.
- All four URI grant flags (`FLAG_GRANT_READ_URI_PERMISSION`, `FLAG_GRANT_WRITE_URI_PERMISSION`, `FLAG_GRANT_PERSISTABLE_URI_PERMISSION`, `FLAG_GRANT_PREFIX_URI_PERMISSION`) are stripped when cloning the `Intent`.
- `Intent.FLAG_ACTIVITY_NEW_TASK` is added for activities.

### Native transaction result UI

- `showTransactionResult(cardId: String, success: Boolean, amountFen: Long? = null, message: String? = null): Int`
- `showTransactionSuccess(cardId: String, amountFen: Long? = null, message: String? = null): Int`
- `showTransactionFailure(cardId: String, amountFen: Long? = null, message: String? = null): Int`

`amountFen` is in fen/cents (for example, `1250L` renders `12.50`). Passing `null` hides the amount views. Once `cardId` passes the scope check, `com.android.nfc` forwards the request to `com.miui.tsmclient`:

- When `SwitchCardFragment` is resumed and its card stack contains the card, MiPay displays a `NonTransaction` `HciEventInfo` footer with the native animation plus optional amount and message.
- Otherwise, if Dynamic Island simple swipe is available, MiPay calls `SimpleCardSwipingNotificationUtils` with success/failure icons, amount, and balance. If Island is unavailable, it tries launching `DoubleClickActivity` with the result, falling back to the notification.
- Synthetic cards are blocked from `UploadHciEventWorker` cloud uploads.

### Balance bar and recharge button overlay

- `updateCardBalance(cardId: String, balanceFen: Long, showRechargeButton: Boolean = false): Int`
- `clearCardBalance(cardId: String): Int`

`balanceFen` is in fen/cents and bypasses Xiaomi's native `-100` to `1000` yuan clamp. Overlays are stored strictly in volatile memory inside `com.android.nfc` and pushed to `com.miui.tsmclient` for flicker-free in-place updates. If `com.miui.tsmclient` is not running yet, the call still returns `RESULT_OK` and syncs automatically when TSM connects.

### Query scoped cards

- `getScopedCards(): List<MiPayHCEKitCardInfo>`

Returns **only** the standard and extended HCE cards added to MiPayHCE that fall within the module's currently active scope (cards outside the scope are never returned; unbound, invalidated, or unauthorized calls return an empty list). Useful for pushing initial balances in `onModuleLoaded()` or letting users pick a card inside your module's settings UI.

`MiPayHCEKitCardInfo` fields:

| Field | Type | Description |
| :--- | :--- | :--- |
| `cardId` | `String` | Globally unique card ID (MiPayHCE's `syntheticAid`) |
| `cardName` | `String` | Display name on the card |
| `packageName` | `String` | Package name of the HCE service |
| `serviceClassName` | `String` | Class name of the `HostApduService` |
| `serviceKey` | `String` | Computed property: `$packageName/$serviceClassName` |
| `isExtended` | `Boolean` | Whether the card comes from an Extended HCE service |
| `rawCardId` | `String` | Internal card ID for standard cards, or the provider's `card_id` for extended cards |
| `enabled` | `Boolean` | Whether the card or its extended service is currently enabled |

> Extended card entries are read from the `RemotePreferences` cache first; if empty and the service is enabled, the host attempts a single short (`400 ms`) non-waking live query.

### Result codes (`MiPayHCEKitConstants`)

| Constant | Value | Meaning |
| :--- | :---: | :--- |
| `RESULT_OK` | `0` | Success |
| `RESULT_ERR_NOT_CONNECTED` | `-1` | Module is unbound or the session was invalidated |
| `RESULT_ERR_INVALID_ARGUMENT` | `-2` | Null intent, non-null `selector`, or blank `cardId` |
| `RESULT_ERR_MISSING_COMPONENT` | `-3` | Missing or blank explicit `ComponentName` |
| `RESULT_ERR_SCOPE_DENIED` | `-4` | Target package or `cardId` is outside the active scope |
| `RESULT_ERR_UNAUTHORIZED` | `-5` | Caller UID does not match the verified module UID |
| `RESULT_ERR_TSM_UNAVAILABLE` | `-6` | Internal `com.miui.tsmclient` bridge is disconnected (affects `showTransactionResult`) |
| `RESULT_ERR_LAUNCH_FAILED` | `-7` | System failed to start the Activity or Service |
| `RESULT_ERR_REMOTE` | `-8` | IPC threw `RemoteException` |

## 6. Kotlin example

```kotlin
package com.example.kitmodule

import android.content.ComponentName
import android.content.Intent
import com.akinachan.mipayhce.kit.MiPayHCEKitCardId
import com.akinachan.mipayhce.kit.MiPayHCEKitService

class MyKitModuleService : MiPayHCEKitService() {

    override fun onCardSelected(cardId: String) {
        if (MiPayHCEKitCardId.isExtendedCard(cardId)) {
            val rawId = MiPayHCEKitCardId.extractExtendedRawCardId(cardId)
            // Read balance from your own storage and push it to MiPay
            updateCardBalance(cardId, balanceFen = 2580L, showRechargeButton = true)
        }
    }

    override fun onPhoneSentApdu(cardId: String, apdu: ByteArray) {
        // Show the native transaction result UI when your app detects a completed charge
        if (apdu.size >= 2 && apdu[apdu.lastIndex - 1] == 0x90.toByte() && apdu.last() == 0x00.toByte()) {
            showTransactionSuccess(cardId, amountFen = 200L, message = "Payment complete")
        }
    }

    override fun onChargeButtonPressed(cardId: String) {
        val intent = Intent().apply {
            component = ComponentName(packageName, "$packageName.RechargeActivity")
            putExtra("card_id", cardId)
        }
        launchActivity(intent)
    }
}
```

## 7. Notes and constraints

- One APK can declare Extended HCE (`ContentProvider` + `HostApduService`) alongside one or more `MiPayHCEKitService` components; scanning and lifecycles are independent per component.
- MiPayHCE does not persist balances or transaction state. Keep state in your own app and call `updateCardBalance` in `onModuleLoaded` or `onCardSelected`.
- Every host call re-checks `Binder.getCallingUid()` and the live scope config. Narrowing a module's scope or disabling it takes effect immediately and invalidates the old `IMiPayHCEKitHost` session.
- If the module process dies while enabled, `com.android.nfc` retries binding with backoff delays of 1s, 2s, 4s, 8s, 15s, and 30s.
