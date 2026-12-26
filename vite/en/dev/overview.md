# Developer overview

## Follow the standard Android HCE spec

To work with MiPayHCE, build a standard `HostApduService` following the [official Android HCE guide](https://developer.android.com/develop/connectivity/nfc/hce): declare the `HOST_APDU_SERVICE` intent-filter, list static AIDs in `@xml/apduservice`, and handle ISO 14443-4 APDUs in `processCommandApdu`.

You do not need a MiPayHCE SDK, and your app does not have to deal with MiPay injection or NFCC routing. MiPayHCE handles picker and default card injection, routing takeover and restore, lockscreen fingerprint checks, and APDU forwarding. Static AIDs declared in `@xml/apduservice` (and AIDs provided by extended cards) are exposed through `CardInfo.getAids()` so Xiaomi's Smart Card Selection engine can match readers automatically.

## Random UID limitation and fixed UID support

Per Android HCE rules, the OS generates a random 4-byte UID on every NFC session for privacy. Readers that check or bind a fixed UID reject standard HCE emulation out of the box.

MiPayHCE works around this with 4-, 7-, or 10-byte fixed UID overrides via native NCI (`LA_NFCID1`):

- In standard mode, users can create and switch fixed UID profiles per card on the Cards tab in the MiPayHCE app. Leaving it unset resets to Android's random UID.
- In extended mode, apps using the [Enhance Protocol (v2)](/en/dev/enhance-protocol) can set `card_uid` and `card_ats` (starting at `T0`, without `TL`) per card in `get_cards`. Blank or invalid values fall back to Android defaults. To override only historical bytes (matching Android's `IsoDep.getHistoricalBytes()`), use the fixed 4-byte `00 00 00 00` prefix; shorter `00` prefixes are rejected. Passing a full ATS (`T0 != 0`) writes both the header parameters and historical bytes.

::: warning Scope note
Fixed UID only configures the ISO 14443-3A anti-collision UID; it does not emulate MIFARE Classic sectors.
:::

## Unconditional APDU forwarding (no `SELECT AID` required)

Under standard Android HCE rules, a reader must first send a `SELECT AID` command so Android can match a declared AID and route APDUs to the target `HostApduService`. Because of that, stock Android HCE cannot talk to smart card systems that skip AID selection.

While an injected card is selected in MiPay or active as the default HCE card, MiPayHCE hooks `HostEmulationManager` and NFCC default routing to forward every incoming ISO-DEP APDU directly to the active `HostApduService`, without requiring a prior `SELECT AID` match.

## Extend HCE (v2) vs. MiPayHCEKit (v1)

MiPayHCE offers two developer interfaces for different jobs. One APK can implement both at the same time.

- Extend HCE (v2) is for an HCE service's own app. It exports a `ContentProvider` so MiPay can pull multiple cards, cover images, per-card UIDs and ATS values, biometric flags, and card-switch callbacks at runtime.
- MiPayHCEKit (v1) is for third-party enhancement modules. A module depends on `com.akinachan:mipayhcekit` from Maven Central (or the local `:MiPayHCEKit` module), subclasses `MiPayHCEKitService`, and connects to `com.android.nfc` over bidirectional AIDL. It can target any existing standard or extended HCE service, including apps written by someone else, to receive selection, RF field, APDU, and recharge button events, display native MiPay transaction results and balance bars, or launch components in itself and its scoped HCE apps using `com.android.nfc`'s identity.

| Aspect | Extend HCE (v2) | MiPayHCEKit (v1) |
| :--- | :--- | :--- |
| Intended developer | Author of the `HostApduService` | Author of a module that adds features to existing HCE services |
| Transport | `ContentProvider` (`ContentResolver.call`) | Bidirectional AIDL (`oneway IMiPayHCEKitModule` + sync `IMiPayHCEKitHost`) |
| SDK dependency | None; implement the provider contract | `com.akinachan:mipayhcekit` (Maven Central) or `:MiPayHCEKit`; subclass `MiPayHCEKitService` |
| Scope | Only the `HostApduService` that declares it | Any standard or extended HCE services chosen in the Modules tab (static, recommended, or unrestricted) |
| Capabilities | Multi-card discovery, `content://` covers, per-card UID / ATS, biometrics, switch callbacks | 9 async event callbacks, privileged component launch, native transaction result UI/Island, balance bar and recharge button overlay |
| Data storage | MiPayHCE caches card snapshots and covers for display before waking the app | MiPayHCE stores no business data for modules, only enabled state and scope |
| Coexistence | Can coexist with MiPayHCEKit in the same APK | Can coexist with Extend HCE in the same APK (for example, an extended HCE app bundling a module to show balances and payment results) |

## Next steps

- [Enhance Protocol (v2)](/en/dev/enhance-protocol): dynamic multi-card discovery, `content://` covers, per-card UIDs / ATS, biometrics, and switch callbacks.
- [MiPayHCEKit (v1)](/en/dev/mipayhce-kit): bidirectional AIDL SDK, scope modes, 9 async events, privileged launch, and native balance / transaction result APIs.
- [Technical notes and building](/en/dev/technical-notes): hardware safety, routing and forwarding internals, protocol version config, and building from source.
- [Hook reference](/en/dev/hook-reference): `com.miui.tsmclient` and `com.android.nfc` hook tables, NCI parameters, dual-slot state machine, and `xposed/` layout.
- [System Adapter Guide](/en/dev/adapter-guide): core/adapter port contracts, steps for adding a new ROM, and dynamic scope handling.
- [AkinaHaruka/HCE-Emulator](https://github.com/AkinaHaruka/HCE-Emulator): sample project implementing the extended protocol.
