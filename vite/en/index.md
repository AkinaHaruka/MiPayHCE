---
layout: home

hero:
  name: MiPay HCE
  text: Inject Android HCE into Xiaomi MiPay
  tagline: Built on libxposed API 102 and Material 3. Scan installed HCE services, inject them into MiPay's double-press power button picker, and hijack NFCC routing & UID dynamically.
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
    details: Scans installed HostApduService components, parses XML metadata and AID filters, prioritizes enhanced services, and supports real-time search.
  - title: Extended HCE Protocol (v1)
    details: Lets third-party HCE apps dynamically provide multiple cards, content:// covers, per-card UIDs, biometric requirements, and switch callbacks via ContentProvider.
  - title: Custom Covers & UIDs
    details: Pick and auto-crop 1012×638 covers or Material 3 gradients, and configure 4-, 7-, or 10-byte hex UID overrides via native NCI control.
  - title: Dynamic NFCC Routing
    details: Temporarily switches volatile RAM routing to HOST and forwards APDUs while selected, cleanly restoring eSE routing on deselect, exit, or timeout.
  - title: Native Fingerprint Gate
    details: Reuses Xiaomi's native fingerprint prompt for requireDeviceUnlock services and per-service mandatory verification overrides.
  - title: Unconditional APDU Forwarding
    details: Bypasses Android HCE's SELECT AID requirement while active, forwarding all ISO-DEP APDUs directly to support non-AID smart card systems.
---
