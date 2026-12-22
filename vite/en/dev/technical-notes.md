# Technical notes and building

## Hardware safety and routing

- Routing updates write only to the NFCC's volatile RAM Listen Mode Routing Table (`defaultRoute`, `defaultIsoDepRoute`, and AID entries switched to HOST `0x00`, `powerState = 0x11`), using the same NCI sequence as Xiaomi's `MiNfcAdapterService.setSeRouting()`. The module never touches firmware, flash/EEPROM, or eSE card data.
- `setDefaultWallet()` is never called, so your system default wallet stays unchanged. Toggling NFC off and back on restores native eSE routing.
- While active, `HostEmulationManager.onHostEmulationData(byte[])` is intercepted and forwarded to the target `HostApduService` via `Messenger`, returning responses with `NfcService.sendData(byte[])`.
- eSE routing is restored on deselect, switching to a real card, leaving MiPay, or after the 65s safety timeout.

## Scope and compatibility

- Only ISO 14443-4 (ISO-DEP / APDU) HCE services work here. MIFARE Classic sector/UID emulation is outside Android HCE's capabilities.
- MiPayHCE queries only enabled Extended services when MiPay opens (`1500 ms` debounce, `1500 ms` per-call timeout, keeping cached cards on transient errors).
- The hooks target `Smart cards 26.09.21.3.f` and `Nfc Service 15`; obfuscated class/method names in other HyperOS or MIUI builds may vary.

## Building from source

Prerequisites:

- JDK 17+ (CI uses JDK 21)
- Android SDK: `compileSdk 37`, `build-tools 36.0.0`
- Android NDK: `27.2.12479018` (for the native `mipayhce_nci` library)

The supported Extend protocol version range is configured in `app/build.gradle.kts`:

```kotlin
buildConfigField("int", "EXTEND_PROTOCOL_MIN_VERSION", "1")
buildConfigField("int", "EXTEND_PROTOCOL_MAX_VERSION", "1")
```

Clone and build the debug APK:

```bash
git clone https://github.com/AkinaHaruka/MiPayHCE.git
cd MiPayHCE
./gradlew :app:assembleDebug
```

Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`
