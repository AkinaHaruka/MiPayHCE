# MiPay HCE

[![Build](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml)
[![Release](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml)

English | [简体中文](README_ZH.md)

Xiaomi MiPay's double-press power button card picker only shows eSE cards and keeps NFC routing on eSE, so Android HCE apps cannot be picked or used directly from it. **MiPay HCE** is an LSPosed module (libxposed API 102) that bridges installed HCE services into MiPay.

## What It Does

- **Inject HCE services into MiPay**: Scan installed `HostApduService` apps, customize card covers, and add them to MiPay's double-press power button picker (even if your wallet is empty).
- **Dynamic routing & APDU forwarding**: Temporarily routes NFC to Host when an injected card is selected, forwards APDUs to the target HCE service, and restores eSE routing automatically when you switch back or exit. Only modifies volatile NFCC RAM routing; safe for hardware and eSE data.
- **Custom UID & fingerprint gate**: Supports per-card 4/7/10-byte UID overrides (or Android random UID) and reuses MiPay's native fingerprint verification when required.
- **Extended HCE platform**: Supports third-party HCE apps that expose multiple dynamic cards, covers, UIDs, auth flags, and switch callbacks. See the [Enhance Protocol docs](https://mipayhce.akinachan.com/en/dev/enhance-protocol) (full docs at [mipayhce.akinachan.com](https://mipayhce.akinachan.com/en/)).

> Note: Works for ISO 14443-4 (ISO-DEP / APDU) HCE services only, not MIFARE Classic.

## Requirements

- Xiaomi HyperOS / MIUI with `com.miui.tsmclient` and `com.android.nfc`
- Android 10+ (API 29+)
- LSPosed fork supporting **libxposed API 102**

## Usage

1. Install the APK from [Releases](https://github.com/AkinaHaruka/MiPayHCE/releases) or [Xposed Modules Repo](https://github.com/Xposed-Modules-Repo/com.akinachan.mipayhce).
2. Enable **MiPay HCE** in LSPosed with scope `com.miui.tsmclient` and `com.android.nfc`.
3. Restart those processes (or reboot the device).
4. Open **MiPay HCE** → **HCE Scanner**, pick a service, and add it (choose **Add (Standard)** or **Add (Extended)** for supported services).
5. Double-press the power button and swipe to your HCE card.

## Build

```bash
git clone https://github.com/AkinaHaruka/MiPayHCE.git
cd MiPayHCE
./gradlew :app:assembleDebug
```
