# Developer Overview

## Follow the Standard Android HCE Spec

To integrate with MiPayHCE, simply build a standard `HostApduService` following the [official Android HCE guide](https://developer.android.com/develop/connectivity/nfc/hce) (declare the `HOST_APDU_SERVICE` intent-filter, static AIDs in `@xml/apduservice`, and handle ISO 14443-4 APDUs in `processCommandApdu`).

- No MiPayHCE SDK is required, and you do not need to manage MiPay injection or NFCC routing yourself.
- Card picker injection, routing hijack/restore, native fingerprint gating, and APDU forwarding are handled transparently by MiPayHCE.

## Random UID Limitation & Fixed UID Support

Per Android HCE specifications, the OS generates a **random 4-byte UID** on every NFC session for privacy. Readers that check or bind a fixed UID will reject standard HCE emulation out of the box.

To solve this, MiPayHCE provides **4-, 7-, or 10-byte fixed UID overrides** via native NCI (`LA_NFCID1`):

- **Standard mode**: Users can manually create and switch fixed UID profiles per card inside the MiPayHCE app's **Cards** tab. Leaving it unset explicitly resets to Android's random UID.
- **Extended mode**: Apps implementing the [Enhance Protocol (v1)](/en/dev/enhance-protocol) can supply `card_uid` per card directly in `get_cards`. Omitting it, passing `null`/empty, or providing an invalid value resets to random UID.

::: warning Scope Note
Fixed UID only configures the ISO 14443-3A anti-collision UID; it does not provide MIFARE Classic sector emulation.
:::

## Unconditional APDU Forwarding (No `SELECT AID` Required)

Under standard Android HCE rules, a reader must first send a standard `SELECT AID` command so Android can match the declared AID and route subsequent APDUs to the target `HostApduService`. As a result, stock Android HCE cannot work with smart card systems that **do not use AID-based application selection**.

**MiPayHCE removes this limitation**: while an injected card is active in MiPay, the module hijacks `HostEmulationManager` and NFCC default routing to **unconditionally forward every incoming ISO-DEP APDU** directly to the selected `HostApduService`, without requiring a prior `SELECT AID` match.

## Next Steps

- [Enhance Protocol (v1)](/en/dev/enhance-protocol): Dynamic multi-card discovery, `content://` covers, per-card UIDs, biometrics, and switch callbacks.
- [Technical Notes & Building](/en/dev/technical-notes): Hardware safety, routing/forwarding internals, protocol version configuration, and building from source.
