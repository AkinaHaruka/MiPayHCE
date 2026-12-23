# MiPay HCE

[![Build](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml)
[![Release](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/releases)

English | [简体中文](README_ZH.md)

MiPay HCE is an LSPosed module that lets you add Android HCE apps to Xiaomi MiPay's double-press power button card picker.

## What it can do

- Scan installed HCE apps on your phone and inject them into MiPay's double-press power button card picker, even when your MiPay wallet has no real cards.
- Customize card names and covers using images from your gallery or Material 3 gradient colors.
- Set a custom 4-, 7-, or 10-byte hex UID per card, or use Android's default random UID.
- Support apps built with the Extended HCE Protocol to show multiple dynamic cards, custom covers, per-card UIDs, and custom ATS automatically.
- Reuse Xiaomi's native fingerprint prompt for lockscreen use or per-service mandatory verification.
- Forward ISO-DEP APDUs directly while a card is selected, including smart card systems that do not send `SELECT AID` first.
- Restore normal MiPay / eSE card behavior automatically when you switch back to a real card, close MiPay, or hit the timeout, without modifying system default wallet settings or eSE data.
- Support Android 12+ dynamic color, light/dark themes, and English / Simplified Chinese.

## Requirements

- Xiaomi HyperOS / MIUI device with `com.miui.tsmclient` and `com.android.nfc`
- Android 10+ (API 29+)
- An LSPosed fork supporting libxposed API 102

## How to use

1. Download and install the APK from [Releases](https://github.com/AkinaHaruka/MiPayHCE/releases) or [Xposed Modules Repo](https://github.com/Xposed-Modules-Repo/com.akinachan.mipayhce).
2. Enable MiPay HCE in your LSPosed manager and select `com.miui.tsmclient` and `com.android.nfc` in the module scope.
3. Restart those two processes or reboot your phone.
4. Open MiPay HCE and go to HCE Scanner:
   - For standard HCE apps, tap Add to MiPay to set a card name and cover. Custom UID profiles can be configured on the Cards tab.
   - For apps labeled `Extended · v2`, choose Add (Standard) or Add (Extended). Extended apps appear under Extended HCE Services on the Cards tab with card previews, refresh, enable/disable toggle, and removal.
5. Double-press the power button to open MiPay and swipe to your HCE card.

## Documentation and developer reference

For the Extended HCE Protocol, technical internals, and building from source, see the [documentation site](https://mipayhce.akinachan.com/en/):

- User guide: [mipayhce.akinachan.com/en/user/getting-started](https://mipayhce.akinachan.com/en/user/getting-started)
- Developer overview: [mipayhce.akinachan.com/en/dev/overview](https://mipayhce.akinachan.com/en/dev/overview)
- Enhance Protocol (v2): [mipayhce.akinachan.com/en/dev/enhance-protocol](https://mipayhce.akinachan.com/en/dev/enhance-protocol)
- Technical notes and building: [mipayhce.akinachan.com/en/dev/technical-notes](https://mipayhce.akinachan.com/en/dev/technical-notes)
- Reference sample project: [AkinaHaruka/HCE-Emulator](https://github.com/AkinaHaruka/HCE-Emulator)
