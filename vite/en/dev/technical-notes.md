# Technical notes and building

## Hardware safety and routing

- Routing updates write only to the NFCC's volatile RAM Listen Mode Routing Table. The default route entry is set to `HOST_DEFAULT_ROUTE_ENTRY = 0x0039` (HOST `0x00`, `powerState = 0x39`, covering screen-on/off and locked/unlocked states), with Protocol ISO-DEP (`2, 1`), Tech A/B/F (`1, 7`), and target AID entries routed to HOST `0x00` (plus `2, 32` and `2, 4` on NCI 1.0). The module never touches firmware, flash/EEPROM, or eSE card data.
- `setDefaultWallet()` is never called, so your system default wallet stays unchanged. `NfcService$*.getSeRouting()` uses a `ThreadLocal` bypass around the `getDefaultSeSetting()` override so external callers such as Xiaomi Wallet still read the real default wallet setting. Toggling NFC off and back on restores native eSE routing.
- `NfcTargetStateManager` maintains two target slots in `com.android.nfc`: `defaultTarget` (persistent, driven by Default Card, Smart Card Selection, scheduled time slots, and geofencing) and `transientTarget` (65s TTL, driven by the double-press picker). When a new broadcast matches the active routing configuration, the NFCC reset is skipped to avoid interrupting an active tap.
- `com.miui.tsmclient` uses three safety barriers: read-only injection on a copy returned by `CardInfoManager.getAll()` (leaving `mList` untouched), synthetic AID filtering in `CardInfoManager.put()` and `Editor.put()` to prevent database persistence, and interception of `updateCards`, `update`, `deleteCard`, `processCard`, `issue`, `transferOut`, and `returnCard` to block eSE and cloud calls.
- While active, `HostEmulationManager.onHostEmulationData(byte[])` is intercepted and forwarded to the target `HostApduService` via `Messenger`, returning responses with `NfcService.sendData(byte[])`.
- Leaving the double-press picker, expanding the wallet, switching to a real card, or hitting the 65s transient timeout falls back to `defaultTarget` if one is set, or restores eSE routing otherwise.

For complete hook tables, NCI PMIDs, and the `xposed/` directory layout, see [Hook reference](/en/dev/hook-reference).

## Scope and compatibility

- Only ISO 14443-4 (ISO-DEP / APDU) HCE services work here. MIFARE Classic sector/UID emulation is outside Android HCE's capabilities.
- MiPayHCE queries only enabled Extended services when MiPay opens (`1500 ms` debounce, `1500 ms` per-call timeout, keeping cached cards on transient errors).
- Hooks are separated into a feature layer (`xposed/core/`) and an injection layer (`xposed/adapter/`). `SystemAdapterRegistry` picks the matching adapter at runtime and pairs with dynamic scope (`staticScope=false`). HyperOS 3 and HyperOS 4 share the unified `adapter/hyperos/` package, with obfuscation differences kept in `HyperOsSymbols`. Obfuscated names in other HyperOS or MIUI builds may vary; see the [System Adapter Guide](/en/dev/adapter-guide) when adding a new ROM.
- For third-party enhancement modules, see [MiPayHCEKit (v1)](/en/dev/mipayhce-kit). Balance overlays live strictly in volatile memory and clear on module unload or process restart.

## Building from source

Prerequisites:

- JDK 17+ (CI uses JDK 21)
- Android SDK: `compileSdk 37`, `build-tools 36.0.0`
- Android NDK: `27.2.12479018` (for the native `mipayhce_nci` library)

The supported Extend protocol and MiPayHCEKit version ranges are configured in `app/build.gradle.kts`:

```kotlin
buildConfigField("int", "EXTEND_PROTOCOL_MIN_VERSION", "2")
buildConfigField("int", "EXTEND_PROTOCOL_MAX_VERSION", "2")
buildConfigField("int", "KIT_PROTOCOL_MIN_VERSION", "1")
buildConfigField("int", "KIT_PROTOCOL_MAX_VERSION", "1")
```

Clone and build the SDK and debug APK:

```bash
git clone https://github.com/AkinaHaruka/MiPayHCE.git
cd MiPayHCE
./gradlew :MiPayHCEKit:assembleDebug :MiPayHCEKit:assembleRelease :app:assembleDebug
```

Outputs: `app/build/outputs/apk/debug/app-debug.apk`, `MiPayHCEKit/build/outputs/aar/`

### Packaging and publishing MiPayHCEKit

Build a Sonatype Central Portal-compatible bundle zip locally:

```bash
./gradlew :MiPayHCEKit:zipCentralPortalBundle -Pmipayhcekit.version=1.0.0
```

Pushing a `kit-v*` tag (for example, `git tag kit-v1.0.0 && git push origin kit-v1.0.0`) triggers `.github/workflows/publish-sdk.yml`, which signs the artifacts with GPG, verifies the bundle contents, and publishes `com.akinachan:mipayhcekit` to Maven Central.
