# MiPayHCE Enhance Protocol (v1)

English | [简体中文](ENHANCE_PROTOCOL_ZH.md)

MiPayHCE supports a platform extension protocol that allows third-party Android `HostApduService` apps to expose multiple virtual cards dynamically inside Xiaomi MiPay's double-press power button card picker.

APDU routing hijack, NFC UID application (or reset to random UID), and APDU forwarding remain fully handled by MiPayHCE. Your `HostApduService` continues processing APDUs using the standard Android HCE contract.

---

## 1. Overview & Runtime Flow

```text
Third-Party Enhanced HCE App                    MiPayHCE Module
┌──────────────────────────────┐
│ HostApduService              │◄──── APDU forwarding (unchanged) ────┐
│  ├─ host_apdu_service        │                                      │
│  └─ enhance_host_apdu_...    │                                      │
├──────────────────────────────┤                                      │
│ Enhance ContentProvider      │◄── (1) Scan & preview ── MiPayHCE UI │
│  ├─ get_protocol_version     │                                      │
│  ├─ get_cards                │◄── (2) Discover cards ── TsmClientHook
│  ├─ on_card_selected         │◄── (3) Switch callback ─ (tsmclient) │
│  ├─ on_card_deselected (opt) │                                      │
│  └─ openFile (content://)    │◄── Cover image stream ───────────────┤
└──────────────────────────────┘                     NfcServiceHook ──┘
                                                  (UID + routing hijack)
```

1. **Discovery**: MiPayHCE scans installed `HostApduService` components. Any service declaring `com.akinachan.mipayhce.enhance_host_apdu_service` is queried via `get_protocol_version`, tagged as **Extended / 扩展** with its protocol version in the scanner list, and offers both **Add (Standard)** and **Add (Extended)** actions.
2. **Dynamic Injection**: When a user enables a service in Extended mode, `TsmClientHook` (running inside `com.miui.tsmclient`) checks protocol compatibility via `get_protocol_version` and fetches the card list via `get_cards` (with a 1.5s debounce window and previous-cache fallback on transient errors).
3. **Cover Rendering**: Both the MiPayHCE app (preview) and `com.miui.tsmclient` (MiPay card picker) read each card's `cover_uri` directly via `ContentResolver.openInputStream(uri)`.
4. **Biometric Verification**: Cards with `auth_requirement = 1` trigger MiPay's native fingerprint verification before NFC routing is activated. Services added to MiPayHCE's "Always require fingerprint" list override this setting.
5. **Card Switch & UID**: When a user selects an extended card in MiPay, MiPayHCE:
   - Asynchronously calls `on_card_deselected` on the previously active extended card (if any).
   - Asynchronously calls `on_card_selected` on the newly selected card.
   - Applies the card's `card_uid` via `NfcServiceHook` / NCI `LA_NFCID1` (or explicitly resets to a random UID per Android spec when `card_uid` is empty/null/invalid).
   - Routes the service's static AIDs to Host and forwards incoming APDUs to your `HostApduService`.

> **Why `ContentProvider` (`ContentResolver.call`)?**
> `HostApduService.onBind(Intent)` is `final` in the Android SDK, so services cannot expose a custom AIDL Binder directly. `ContentResolver.call()` provides lightweight synchronous Binder IPC for queries, avoids `ServiceConnection` deadlocks inside MiPay, and reuses the same provider's `openFile()` to serve `content://` cover images to both MiPayHCE and `com.miui.tsmclient`.

---

## 2. Manifest & HCE XML Declaration

Add `com.akinachan.mipayhce.enhance_host_apdu_service` alongside the standard `android.nfc.cardemulation.host_apdu_service` `<meta-data>`, and declare an exported `ContentProvider` in the same package.

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android">

    <application>
        <service
            android:name=".MyHceService"
            android:exported="true"
            android:permission="android.permission.BIND_NFC_SERVICE">
            <intent-filter>
                <action android:name="android.nfc.cardemulation.action.HOST_APDU_SERVICE" />
            </intent-filter>

            <meta-data
                android:name="android.nfc.cardemulation.host_apdu_service"
                android:resource="@xml/apduservice" />

            <!-- Points to the ContentProvider authority implementing this protocol -->
            <meta-data
                android:name="com.akinachan.mipayhce.enhance_host_apdu_service"
                android:value="com.example.app.mipayhce.enhance" />
        </service>

        <provider
            android:name=".MyEnhanceProvider"
            android:authorities="com.example.app.mipayhce.enhance"
            android:exported="true" />
    </application>

</manifest>
```

- If `android:value` is omitted, blank, or `"true"`, MiPayHCE falls back to `${packageName}.mipayhce.enhance` as the authority.
- **No `aids` field in card objects**: Per Android HCE specifications, AIDs are statically declared on the `HostApduService` itself. MiPayHCE automatically parses and reuses the AIDs from `@xml/apduservice`.

Example `res/xml/apduservice.xml`:

```xml
<?xml version="1.0" encoding="utf-8"?>
<host-apdu-service xmlns:android="http://schemas.android.com/apk/res/android"
    android:description="@string/hce_service_desc"
    android:requireDeviceUnlock="false">

    <aid-group
        android:category="other"
        android:description="@string/hce_group_desc">
        <aid-filter android:name="F0010203040506" />
        <aid-prefix-filter android:name="A000000647" />
    </aid-group>
</host-apdu-service>
```

---

## 3. Protocol Specification (v1)

MiPayHCE invokes your provider via:

```kotlin
contentResolver.call(Uri.parse("content://<authority>"), method, arg, extras)
```

### Protocol Constants

| Constant | Value |
| :--- | :--- |
| Meta-data name | `com.akinachan.mipayhce.enhance_host_apdu_service` |
| Current protocol version | `1` (`MIN_SUPPORTED_VERSION = 1`, `MAX_SUPPORTED_VERSION = 1`) |
| Query timeout | `1500 ms` |
| Runtime refresh debounce | `1500 ms` |
| Recommended cover size | `1012 × 638` px (aspect ratio `~1.586:1`) |

### Methods

| `method` | Required | `arg` | `extras` Bundle | Return `Bundle` | Description |
| :--- | :---: | :--- | :--- | :--- | :--- |
| `get_protocol_version` | **Yes** | `null` | `service_name` (`String`) | `protocol_version` (`Int`) | Returns the supported MiPayHCE enhance protocol version (`1`). |
| `get_cards` | **Yes** | `null` | `service_name` (`String`) | `cards` (`ArrayList<Bundle>`) | Returns the list of virtual cards that can be injected into MiPay. |
| `on_card_selected` | **Yes** | `card_id` (`String`) | `card_id` (`String`)<br>`service_name` (`String`)<br>`timestamp` (`Long`) | Optional (`Bundle.EMPTY` or `null`) | Called when the user switches to a card in MiPay. |
| `on_card_deselected` | No | `card_id` (`String`) | `card_id` (`String`)<br>`service_name` (`String`)<br>`timestamp` (`Long`) | Optional (`Bundle.EMPTY` or `null`) | Called when switching away from this card or closing MiPay picker. Errors are ignored if unimplemented. |

> **Ordering guarantee**: Selection and deselection callbacks are dispatched sequentially on a single background daemon thread (`on_card_deselected` for the previous card executes before `on_card_selected` for the new card).

> **Multi-service apps**: If your APK declares more than one enhanced `HostApduService`, use `extras?.getString("service_name")` (the full service class name) to differentiate callers.

---

## 4. Card Object `Bundle` Schema (`get_cards`)

Each element inside the returned `cards` `ArrayList<Bundle>` represents one virtual card:

| Key | Type | Required | Description |
| :--- | :--- | :---: | :--- |
| `card_id` | `String` | **Yes** | Unique card identifier within the target HCE service. Passed back in `on_card_selected` / `on_card_deselected`. Entries with blank `card_id` are ignored; duplicate IDs are deduplicated keeping the first occurrence. |
| `card_name` | `String` | No | Display title shown on the card face in MiPay and MiPayHCE UI. Falls back to `card_id` if blank or omitted. |
| `card_uid` | `String?` | No | Hex UID string supporting **4, 7, or 10 bytes** (8, 14, or 20 hex chars; spaces, colons, or dashes are stripped automatically). When empty, null, or invalid, MiPayHCE resets `LA_NFCID1` to use a **random UID** per Android spec. |
| `cover_uri` | `String?` | No | `content://` URI for the card cover image. Must be readable by both `com.akinachan.mipayhce` and `com.miui.tsmclient`. If omitted, non-`content://`, or decoding fails, a gradient fallback cover is rendered. |
| `auth_requirement` | `Int` | No | Authentication requirement:<br>• `0` — None (default)<br>• `1` — Biometric required (triggers MiPay's native fingerprint verification before activation) |
| `accent_color` | `Int` | No | Optional ARGB color int used for the fallback gradient cover when `cover_uri` is absent or unreadable. |

---

## 5. Cover Image Serving (`content://`)

- Only URIs with the `content` scheme are loaded.
- Images are sampled and center-cropped to `1012 × 638` px (`aspectRatio ≈ 1.586:1`).
- Implement `openFile(uri: Uri, mode: String)` on your `ContentProvider` and return a read-only `ParcelFileDescriptor`.
- Both `com.akinachan.mipayhce` (for UI preview) and `com.miui.tsmclient` (for MiPay picker rendering) open the URI directly via `ContentResolver.openInputStream(uri)`.

---

## 6. Complete Kotlin Reference Implementation

### 6.1 Shared State (`ActiveCardStore.kt`)

```kotlin
package com.example.app.hce

import java.util.concurrent.atomic.AtomicReference

/**
 * Simple in-memory holder shared between MyEnhanceProvider and MyHceService.
 * If your app uses multiple processes, replace this with SharedPreferences / DB / IPC.
 */
object ActiveCardStore {
    private val activeCardId = AtomicReference<String?>(null)

    fun select(cardId: String?) {
        activeCardId.set(cardId)
    }

    fun deselect(cardId: String?) {
        if (cardId == null) {
            activeCardId.set(null)
        } else {
            activeCardId.compareAndSet(cardId, null)
        }
    }

    fun current(): String? = activeCardId.get()
}
```

### 6.2 Extension Provider (`MyEnhanceProvider.kt`)

```kotlin
package com.example.app.hce

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.FileNotFoundException

class MyEnhanceProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val serviceName = extras?.getString(KEY_SERVICE_NAME)
        return when (method) {
            METHOD_GET_PROTOCOL_VERSION -> Bundle().apply {
                putInt(KEY_PROTOCOL_VERSION, PROTOCOL_VERSION)
            }

            METHOD_GET_CARDS -> Bundle().apply {
                val cards = ArrayList<Bundle>()

                // Card 1: fixed 4-byte UID, custom cover URI, no biometric prompt
                cards.add(
                    Bundle().apply {
                        putString(KEY_CARD_ID, "campus_01")
                        putString(KEY_CARD_NAME, "Campus Card")
                        putString(KEY_CARD_UID, "04 A1 B2 C3")
                        putString(KEY_COVER_URI, "content://$AUTHORITY/covers/campus_01.jpg")
                        putInt(KEY_AUTH_REQUIREMENT, AUTH_NONE)
                        putInt(KEY_ACCENT_COLOR, Color.parseColor("#1A73E8"))
                    }
                )

                // Card 2: random UID (card_uid omitted), biometric required, gradient fallback
                cards.add(
                    Bundle().apply {
                        putString(KEY_CARD_ID, "badge_02")
                        putString(KEY_CARD_NAME, "Office Badge")
                        // Omit KEY_CARD_UID or pass null/"" to use Android random UID
                        putInt(KEY_AUTH_REQUIREMENT, AUTH_BIOMETRIC)
                        putInt(KEY_ACCENT_COLOR, Color.parseColor("#006A6A"))
                    }
                )

                Log.d(TAG, "get_cards(service=$serviceName) -> ${cards.size} card(s)")
                putParcelableArrayList(KEY_CARDS, cards)
            }

            METHOD_ON_CARD_SELECTED -> {
                val cardId = arg?.takeIf { it.isNotBlank() } ?: extras?.getString(KEY_CARD_ID)
                val timestamp = extras?.getLong(KEY_TIMESTAMP) ?: System.currentTimeMillis()
                ActiveCardStore.select(cardId)
                Log.i(TAG, "on_card_selected(service=$serviceName, cardId=$cardId, ts=$timestamp)")
                Bundle.EMPTY
            }

            METHOD_ON_CARD_DESELECTED -> {
                val cardId = arg?.takeIf { it.isNotBlank() } ?: extras?.getString(KEY_CARD_ID)
                ActiveCardStore.deselect(cardId)
                Log.i(TAG, "on_card_deselected(service=$serviceName, cardId=$cardId)")
                Bundle.EMPTY
            }

            else -> super.call(method, arg, extras)
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (!mode.startsWith("r")) {
            throw SecurityException("Read-only access only")
        }
        val segments = uri.pathSegments
        // Expect content://<authority>/covers/<fileName>
        if (segments.size != 2 || segments[0] != "covers") {
            throw FileNotFoundException("Unsupported URI: $uri")
        }
        val safeName = File(segments[1]).name
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val file = File(ctx.filesDir, "covers/$safeName")
        if (!file.isFile) {
            throw FileNotFoundException("Cover not found: $safeName")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = when {
        uri.lastPathSegment?.endsWith(".png", ignoreCase = true) == true -> "image/png"
        else -> "image/jpeg"
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        private const val TAG = "MyEnhanceProvider"
        const val AUTHORITY = "com.example.app.mipayhce.enhance"
        const val PROTOCOL_VERSION = 1

        const val METHOD_GET_PROTOCOL_VERSION = "get_protocol_version"
        const val METHOD_GET_CARDS = "get_cards"
        const val METHOD_ON_CARD_SELECTED = "on_card_selected"
        const val METHOD_ON_CARD_DESELECTED = "on_card_deselected"

        const val KEY_PROTOCOL_VERSION = "protocol_version"
        const val KEY_CARDS = "cards"
        const val KEY_SERVICE_NAME = "service_name"
        const val KEY_TIMESTAMP = "timestamp"

        const val KEY_CARD_ID = "card_id"
        const val KEY_CARD_NAME = "card_name"
        const val KEY_CARD_UID = "card_uid"
        const val KEY_COVER_URI = "cover_uri"
        const val KEY_AUTH_REQUIREMENT = "auth_requirement"
        const val KEY_ACCENT_COLOR = "accent_color"

        const val AUTH_NONE = 0
        const val AUTH_BIOMETRIC = 1
    }
}
```

### 6.3 HCE Service (`MyHceService.kt`)

```kotlin
package com.example.app.hce

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.util.Log

class MyHceService : HostApduService() {

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        val apdu = commandApdu ?: return SW_UNKNOWN
        val cardId = ActiveCardStore.current()
        Log.d(TAG, "APDU received for active cardId=$cardId, len=${apdu.size}")

        return when (cardId) {
            "campus_01" -> handleCampusApdu(apdu)
            "badge_02" -> handleBadgeApdu(apdu)
            else -> handleDefaultApdu(apdu)
        }
    }

    override fun onDeactivated(reason: Int) {
        Log.d(TAG, "Deactivated, reason=$reason")
    }

    private fun handleCampusApdu(apdu: ByteArray): ByteArray = SW_OK
    private fun handleBadgeApdu(apdu: ByteArray): ByteArray = SW_OK
    private fun handleDefaultApdu(apdu: ByteArray): ByteArray = SW_OK

    companion object {
        private const val TAG = "MyHceService"
        private val SW_OK = byteArrayOf(0x90.toByte(), 0x00.toByte())
        private val SW_UNKNOWN = byteArrayOf(0x6F.toByte(), 0x00.toByte())
    }
}
```

---

## 7. Best Practices & Troubleshooting

- **Keep `get_protocol_version` and `get_cards` fast**: MiPayHCE enforces a **1500 ms timeout** per call. Avoid blocking network requests or heavy disk I/O inside `call()`.
- **Do not include `android:readPermission` that blocks `com.miui.tsmclient` or `com.akinachan.mipayhce`**: Both processes need to call your provider and read `cover_uri` streams.
- **Avoid path traversal in `openFile()`**: Always sanitize the requested filename (e.g. `File(name).name`) and verify it resolves inside your intended cover directory.
- **UID format**: Pass 4-byte (`8` hex chars), 7-byte (`14` hex chars), or 10-byte (`20` hex chars) strings. Non-hex separators like spaces or colons are stripped automatically. Invalid lengths fall back to random UID.
- **Version compatibility**: Scanner shows one of:
  - `Extended · v1` — compatible and ready to add in extended mode.
  - `Extended · Unsupported (vX)` (red) — returned version is outside `MIN_SUPPORTED_VERSION..MAX_SUPPORTED_VERSION` (`1..1`); `Add (Extended)` is greyed out and disabled.
  - `Extended · Unsupported` (red) — provider authority could not be reached, returned no positive version, or timed out; `Add (Extended)` is greyed out and disabled.
- **Multi-process note**: If your `ContentProvider` and `HostApduService` run in separate processes, persist the active `card_id` safely (e.g. disk/IPC) rather than using an in-memory singleton.
