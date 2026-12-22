# MiPay HCE

[![Build](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml)
[![Release](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml)

English | [简体中文](README_ZH.md)

An LSPosed module built on **libxposed API 102** with a **Google Material 3 (Jetpack Compose)** UI. It lets you scan installed Android HCE (`HostApduService`) apps, inject them into Xiaomi MiPay's double-press power button card picker (`com.miui.tsmclient`), dynamically hijack NFCC routing and UID (`LA_NFCID1`), and forward APDUs to the selected HCE service.

MiPayHCE also provides an **Extended HCE Platform Protocol (v1)** so third-party HCE apps can dynamically expose multiple cards, custom `content://` cover images, per-card UIDs, biometric requirements, and card-switch callbacks at runtime.

## Features

- **HCE Service Scanner**: Scans installed apps declaring `android.nfc.cardemulation.action.HOST_APDU_SERVICE`, parses their XML metadata (`description`, `category`, `requireDeviceUnlock`, and AID filters), prioritizes services supporting the MiPayHCE Enhance Protocol, and supports real-time search.
- **Extended HCE Service Support (Protocol v1)**:
  - Recognizes services declaring `<meta-data android:name="com.akinachan.mipayhce.enhance_host_apdu_service" ... />` and displays an **Extended · vX** badge (or a red **Unsupported** badge with a disabled button if the protocol version is outside the module's supported range `min..max`).
  - Lets users choose between **Add (Standard)** and **Add (Extended)** right from the scanner.
  - Dynamically discovers cards at runtime via `ContentResolver.call()` (`get_protocol_version`, `get_cards`), renders `content://` cover images, applies each card's UID (or resets to random UID when omitted), enforces per-card biometric authentication, and dispatches `on_card_selected` (and optional `on_card_deselected`) callbacks on card switch.
- **Custom Card Covers**: For standard HCE cards, pick any image from your device (auto center-cropped to `1012×638` JPEG) or choose a Material 3 gradient accent color, with live `1.586:1` card preview.
- **Custom UID Profiles**: Configure and switch 4-, 7-, or 10-byte hex UID overrides (`LA_NFCID1`) per card via native NCI control (`mipayhce_nci`). Leaving UID unset explicitly resets to Android's random UID.
- **MiPay Card Picker Injection**: Injects both manual and extended dynamic cards into `com.miui.tsmclient`'s double-press power button UI (`DoubleClickActivity` / `SwipingCardList` / `SlideView`), even when the real MiPay wallet has zero cards.
- **Dynamic NFCC Routing Hijack & Restore**: Temporarily switches NFCC hardware routing (`defaultRoute`, `defaultIsoDepRoute`, and AID entries) from eSE to HOST (`0x00`) with screen-on unlocked + lockscreen power state (`0x11`) when an injected card is selected, then cleanly restores eSE routing on deselect, switching to a real card, leaving MiPay, or after a 65s safety timeout.
- **Direct APDU Forwarding**: Intercepts `HostEmulationManager.onHostEmulationData(byte[])` while active and forwards APDUs directly to the target `HostApduService` via `Messenger`, returning responses with `NfcService.sendData(byte[])`.
- **Native Fingerprint Verification Gate**: Includes a **Settings** tab with:
  - Lockscreen fingerprint verification for services declaring `requireDeviceUnlock="true"`.
  - Per-service **Always require fingerprint** override (applies to both standard and extended HCE services).
  - Display of the module's supported **Extend Protocol Version** range (currently `v1`, `min=1, max=1`).
- **Material 3 UI & Localization**: Supports Android 12+ dynamic color, light/dark themes, and English / Simplified Chinese XML string resources.

## Requirements

- Xiaomi HyperOS / MIUI device with:
  - Smart Cards / TSM (`com.miui.tsmclient`)
  - NFC Service (`com.android.nfc`)
- Android 10+ (API 29+)
- LSPosed fork supporting **libxposed API 102**

## Usage

1. Download and install the APK from [Releases](https://github.com/AkinaHaruka/MiPayHCE/releases) or [Xposed Modules Repo](https://github.com/Xposed-Modules-Repo/com.akinachan.mipayhce) (or build from source).
2. Enable **MiPay HCE** in your LSPosed manager and confirm the scope includes:
   - `com.miui.tsmclient`
   - `com.android.nfc`
3. Force-stop / reboot the scoped processes (or reboot the device).
4. Open **MiPay HCE**, go to **HCE Scanner**:
   - For standard HCE services, customize the name/cover and tap **Add to MiPay** (you can also manage custom UID profiles on the **Cards** tab).
   - For services labeled **Extended · v1**, choose either **Add (Standard)** or **Add (Extended)**. Extended services appear under **Extended HCE Services** on the **Cards** tab with dynamic card previews, refresh, enable/disable toggle, and removal controls.
5. Double-press the power button to open MiPay and swipe to your injected HCE card.

## Extended HCE Platform Protocol (v1)

Third-party `HostApduService` apps can declare support for MiPayHCE's extension capabilities by adding the following `<meta-data>` to their `<service>` and exposing an exported `ContentProvider`:

```xml
<meta-data
    android:name="com.akinachan.mipayhce.enhance_host_apdu_service"
    android:value="com.example.app.mipayhce.enhance" />
```

The `ContentProvider` implements three required `ContentResolver.call()` methods (plus one optional callback):

| Method | Required | Purpose |
| :--- | :---: | :--- |
| `get_protocol_version` | Yes | Returns `protocol_version` (`Int`), checked against `EXTEND_PROTOCOL_MIN_VERSION..EXTEND_PROTOCOL_MAX_VERSION` (`1..1`). |
| `get_cards` | Yes | Returns `cards` (`ArrayList<Bundle>`) containing `card_id`, `card_name`, `card_uid` (optional; random UID if omitted), `cover_uri` (`content://`), `auth_requirement` (`0` = none, `1` = biometric), and optional `accent_color`. AIDs are inherited statically from the service's `@xml/apduservice`. |
| `on_card_selected` | Yes | Notifies the target service which `card_id` is currently active in MiPay. |
| `on_card_deselected` | No | Optional notification when switching away from the card or closing MiPay picker. |

> For the full specification, `openFile()` cover serving requirements, and complete Kotlin reference code, see:
> - English: [docs/ENHANCE_PROTOCOL.md](docs/ENHANCE_PROTOCOL.md)
> - 简体中文: [docs/ENHANCE_PROTOCOL_ZH.md](docs/ENHANCE_PROTOCOL_ZH.md)

## Technical Notes & Hardware Safety

- **Safe for NFCC & eSE hardware**: Routing updates only modify the NFCC's volatile **RAM** Listen Mode Routing Table using the same NCI sequence Xiaomi's own `MiNfcAdapterService.setSeRouting()` uses. No firmware, flash/EEPROM, or eSE card data is written.
- **Non-persistent override**: `setDefaultWallet()` is never invoked, so your system default wallet preference remains unchanged. If anything unexpected leaves routing on Host, toggling NFC off and on restores eSE routing completely.
- **Scope limitation**: Works for **ISO 14443-4 (ISO-DEP / APDU)** HCE services. MIFARE Classic sector/UID emulation is outside Android HCE's capabilities.
- **Extended service query behavior**: When MiPay opens, MiPayHCE queries only the **enabled** Extended services (with a 1500 ms debounce and 1500 ms per-call timeout, keeping previous cached cards on transient errors).
- **Version compatibility**: TSM (`com.miui.tsmclient`) and NFC (`com.android.nfc`) hooks were reversed from `Smart cards 26.09.21.3.f` and `Nfc Service 15`; obfuscated class/method names in other HyperOS/MIUI builds may vary.

## Building

Requires JDK 17+ (CI uses JDK 21), Android SDK (`compileSdk 37`, `build-tools 36.0.0`), and NDK (`27.2.12479018`) for the native `mipayhce_nci` library.

The supported Extend protocol version range is configured in `app/build.gradle.kts` via:

```kotlin
buildConfigField("int", "EXTEND_PROTOCOL_MIN_VERSION", "1")
buildConfigField("int", "EXTEND_PROTOCOL_MAX_VERSION", "1")
```

```bash
git clone https://github.com/AkinaHaruka/MiPayHCE.git
cd MiPayHCE
./gradlew :app:assembleDebug
```

Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`
