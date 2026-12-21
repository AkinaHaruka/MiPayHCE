# MiPay HCE

[![Build](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml)
[![Release](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml)

English | [简体中文](README_ZH.md)

An LSPosed module built on **libxposed API 102** with a **Google Material 3 (Jetpack Compose)** UI. It lets you scan installed Android HCE (`HostApduService`) apps, customize card covers, inject them into Xiaomi MiPay's double-press power button card picker (`com.miui.tsmclient`), and dynamically hijack NFCC routing to forward APDUs to the selected HCE service.

## Features

- **HCE Service Scanner**: Scans installed apps declaring `android.nfc.cardemulation.action.HOST_APDU_SERVICE`, parses their XML metadata (`description`, `category`, `requireDeviceUnlock`, and AID filters), and supports real-time search.
- **Custom Card Covers**: Pick any image from your device (auto center-cropped to `1012×638` JPEG) or choose a Material 3 gradient accent color, with live `1.586:1` card preview.
- **MiPay Card Picker Injection**: Injects enabled cards into `com.miui.tsmclient`'s double-press power button UI (`DoubleClickActivity` / `SwipingCardList` / `SlideView`), even when the real MiPay wallet has zero cards.
- **Dynamic NFCC Routing Hijack & Restore**: Temporarily switches NFCC hardware routing (`defaultRoute`, `defaultIsoDepRoute`, and AID entries) from eSE to HOST (`0x00`) with screen-on unlocked + lockscreen power state (`0x11`) when an injected card is selected, then cleanly restores eSE routing on deselect, switching to a real card, leaving MiPay, or after a 65s safety timeout.
- **Direct APDU Forwarding**: Intercepts `HostEmulationManager.onHostEmulationData(byte[])` while active and forwards APDUs directly to the target `HostApduService` via `Messenger`, returning responses with `NfcService.sendData(byte[])`.
- **Native Lockscreen Fingerprint Gate**: Includes a **Settings** tab with a default-enabled option requiring MiPay's native fingerprint verification (`CardInfo.mIsSecure` / `SwitchCardFragment`) when using an HCE service marked `requireDeviceUnlock="true"` on the lock screen.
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
4. Open **MiPay HCE**, go to **HCE Scanner**, pick an HCE service, customize its name/cover, and tap **Add to MiPay**.
5. Double-press the power button to open MiPay and swipe to your injected HCE card.

## Technical Notes & Hardware Safety

- **Safe for NFCC & eSE hardware**: Routing updates only modify the NFCC's volatile **RAM** Listen Mode Routing Table using the same NCI sequence Xiaomi's own `MiNfcAdapterService.setSeRouting()` uses. No firmware, flash/EEPROM, or eSE card data is written.
- **Non-persistent override**: `setDefaultWallet()` is never invoked, so your system default wallet preference remains unchanged. If anything unexpected leaves routing on Host, toggling NFC off and on restores eSE routing completely.
- **Scope limitation**: Works for **ISO 14443-4 (ISO-DEP / APDU)** HCE services. MIFARE Classic sector/UID emulation is outside Android HCE's capabilities.
- **Version compatibility**: TSM (`com.miui.tsmclient`) and NFC (`com.android.nfc`) hooks were reversed from `Smart cards 26.09.21.3.f` and `Nfc Service 15`; obfuscated class/method names in other HyperOS/MIUI builds may vary.

## Building

Requires JDK 17+ (CI uses JDK 21) and Android SDK (`compileSdk 37`, `build-tools 36.0.0`).

```bash
git clone https://github.com/AkinaHaruka/MiPayHCE.git
cd MiPayHCE
./gradlew :app:assembleDebug
```

Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`
