# Getting Started

MiPay HCE is an LSPosed module built on **libxposed API 102** and **Material 3** that injects installed Android HCE (`HostApduService`) apps into Xiaomi MiPay's double-press power button card picker (`com.miui.tsmclient`).

## Requirements

- Xiaomi HyperOS / MIUI device with `com.miui.tsmclient` and `com.android.nfc`
- Android 10+ (API 29+)
- LSPosed fork supporting **libxposed API 102**

## Installation & Activation

1. Install the APK from [GitHub Releases](https://github.com/AkinaHaruka/MiPayHCE/releases) or [Xposed Modules Repo](https://github.com/Xposed-Modules-Repo/com.akinachan.mipayhce) (or build from source via [Technical Notes & Building](/en/dev/technical-notes)).
2. Enable **MiPay HCE** in LSPosed with scope:
   - `com.miui.tsmclient`
   - `com.android.nfc`
3. Restart those processes (or reboot the device).

## Adding HCE Cards

Open **MiPay HCE** → **HCE Scanner**:

### Standard Mode

For any standard `HostApduService`:

1. Pick the target service and tap **Add to MiPay**.
2. Set a card name and pick an image (auto-cropped to `1012×638` JPEG) or gradient accent color.
3. Optionally configure 4-, 7-, or 10-byte hex UID overrides on the **Cards** tab (unset resets to Android's random UID).

### Extended Mode

Services labeled **Extended · v1** offer both **Add (Standard)** and **Add (Extended)**:

- Extended services appear under **Extended HCE Services** on the **Cards** tab with dynamic card previews, manual refresh, enable/disable toggle, and removal.
- Incompatible or unreachable services show a red **Unsupported** badge and disable **Add (Extended)**.

## Usage & Settings

- Double-press the power button and swipe to your HCE card (works even when the wallet is empty).
- Switching back to a real card, expanding the wallet, leaving the picker, or exceeding the 65s timeout automatically restores eSE routing.
- In **Settings**, you can enable lockscreen fingerprint verification (`requireDeviceUnlock="true"`), force fingerprint verification per service (both standard and extended), and view the module's supported Extend protocol version range.
