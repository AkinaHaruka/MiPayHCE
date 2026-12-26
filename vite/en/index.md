---
layout: home

hero:
  name: MiPay HCE
  text: Inject Android HCE into Xiaomi MiPay
  tagline: Built on libxposed API 102 and Material 3. Inject Android HCE services into MiPay's double-press picker, Default Card, and Smart Card Selection with dynamic NFCC routing and UIDs.
  actions:
    - theme: brand
      text: User Guide
      link: /en/user/getting-started
    - theme: alt
      text: Developer Guide
      link: /en/dev/overview
    - theme: alt
      text: GitHub Releases
      link: https://github.com/AkinaHaruka/MiPayHCE/releases

features:
  - title: HCE Service Scanner
    details: Scans installed HostApduService components, parses XML metadata and AID filters, puts enhanced services first, and filters as you type.
  - title: Extend HCE (v2) & MiPayHCEKit (v1)
    details: Extend HCE lets HCE apps provide multiple cards, covers, UID/ATS, and biometrics via ContentProvider. MiPayHCEKit uses bidirectional AIDL so third-party modules can observe APDUs and drive MiPay's native balance bar, recharge button, and transaction result UI.
  - title: Custom Covers & UIDs
    details: Pick and crop 1012×638 cover images or Material 3 gradients, and set 4-, 7-, or 10-byte hex UIDs through native NCI control.
  - title: Default Card & Smart Selection
    details: Use injected cards as MiPay's Default Card or in Smart Card Selection, scheduled time slots, and geofencing, with screen-off and lockscreen tapping plus native swipe or Dynamic Island prompts.
  - title: Dual-Slot NFCC Routing
    details: Separates the persistent default slot from the 65s double-press slot, falling back to the default HCE card or restoring eSE routing on deselect, exit, or timeout.
  - title: Fingerprint Gate & Read-Only Safety
    details: Reuses Xiaomi's native fingerprint prompt with per-service mandatory checks. Virtual cards stay read-only and never write to MiPay's database, Xiaomi Cloud, or eSE.
---
