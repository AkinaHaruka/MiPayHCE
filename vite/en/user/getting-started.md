# Getting started

MiPay HCE is an LSPosed module built on libxposed API 102 and Material 3. It injects installed Android HCE (`HostApduService`) apps into Xiaomi MiPay's double-press power button card picker (`com.miui.tsmclient`).

## Requirements

- Xiaomi HyperOS / MIUI device with `com.miui.tsmclient` and `com.android.nfc` (or `com.google.android.nfc`)
- Android 10+ (API 29+)
- An LSPosed fork supporting libxposed API 102

## Installation and activation

1. Install the APK from [GitHub Releases](https://github.com/AkinaHaruka/MiPayHCE/releases) or [Xposed Modules Repo](https://github.com/Xposed-Modules-Repo/com.akinachan.mipayhce), or build it from source via [Technical notes and building](/en/dev/technical-notes).
2. Enable MiPay HCE in LSPosed. The module uses dynamic scope (`staticScope=false`): opening MiPay HCE detects the active system adapter and requests missing installed scope packages (`com.miui.tsmclient` and `com.android.nfc` / `com.google.android.nfc`). You can also trigger or inspect scope status from Settings, or select the packages manually in LSPosed.
3. Restart those processes or reboot the device.

## Adding HCE cards

Open MiPay HCE and go to HCE Scanner:

### Standard mode

For any standard `HostApduService`:

1. Pick the target service and tap Add to MiPay.
2. Set a card name and pick an image (auto-cropped to `1012×638` JPEG) or a gradient color.
3. Optionally set a 4-, 7-, or 10-byte hex UID override on the Cards tab (leaving it unset resets to Android's random UID).

### Extended mode

Services labeled `Extended · v2` offer both Add (Standard) and Add (Extended):

- Extended services appear under Extended HCE Services on the Cards tab with dynamic card previews, manual refresh, enable/disable toggle, and removal.
- Incompatible or unreachable services show a red `Unsupported` badge and disable Add (Extended).

## Modules (MiPayHCEKit)

Open the Modules tab to enable or disable installed MiPayHCEKit modules and pick which HCE services (standard or extended) each module applies to:

- Modules with a static scope only let you pick services declared in their manifest. `com.android.nfc` intersects the selection against that declaration again at runtime.
- Modules with a recommended scope pin matching services to the top with a Recommended badge, and still let you pick any HCE service.
- Modules without a scope declaration let you pick any HCE service freely.

MiPayHCE stores only the enabled flag and selected scope for each module; it does not store module business data.

## Usage and settings

- Double-press the power button and swipe to your HCE card. Injected cards still show up when the wallet has no real cards.
- In Xiaomi Smart cards settings, you can set an injected HCE card as your Default Card or use it with Smart Card Selection, scheduled time-slot switching, and geofencing. Both settings pages show your custom card thumbnails.
- With a default HCE card configured, screen-off and lockscreen tapping are supported and can trigger MiPay's native swipe prompt or Dynamic Island notification.
- Leaving the double-press picker, expanding the wallet, switching to a real card, or hitting the 65s timeout falls back to the default HCE card if one is set, or restores eSE routing otherwise. Toggling NFC or rebooting re-syncs the default HCE card automatically.
- In MiPay HCE Settings, you can view the active system adapter and dynamic scope status (including per-package status and a button to request missing scope), enable lockscreen fingerprint verification (`requireDeviceUnlock="true"`), require fingerprint verification per service (for both standard and extended services), and view the supported Extend and MiPayHCEKit protocol version ranges.
