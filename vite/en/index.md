---
layout: home

hero:
  name: MiPay HCE
  text: Inject Android HCE into Xiaomi MiPay
  tagline: Built on libxposed API 102 and Material 3. Scan installed HCE services, inject them into MiPay's double-press power button picker, and switch NFCC routing and UIDs on the fly.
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
  - title: Extended HCE Protocol (v2)
    details: Lets third-party HCE apps provide multiple cards, content:// covers, per-card UIDs and ATS, biometric prompts, and switch callbacks via ContentProvider.
  - title: Custom Covers & UIDs
    details: Pick and crop 1012×638 cover images or Material 3 gradients, and set 4-, 7-, or 10-byte hex UIDs through native NCI control.
  - title: Dynamic NFCC Routing
    details: Temporarily switches volatile RAM routing to HOST while a card is selected, then restores eSE routing on deselect, exit, or timeout.
  - title: Native Fingerprint Gate
    details: Reuses Xiaomi's native fingerprint prompt for requireDeviceUnlock services and per-service mandatory verification.
  - title: Unconditional APDU Forwarding
    details: Forwards all ISO-DEP APDUs while active without requiring a SELECT AID match, supporting smart card systems that skip AID selection.
---
