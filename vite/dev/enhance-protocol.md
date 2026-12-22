# 扩展 HCE 协议（v1）

第三方 `HostApduService` 应用通过导出一个 `ContentProvider` 即可接入 MiPayHCE 扩展能力。APDU 路由改写、UID 应用与 APDU 转发仍由 MiPayHCE 接管，服务本身的 APDU 处理无需改动。

## 扩展能力能带来什么

相比标准 HCE 服务只能作为单张静态卡面手动添加，扩展能力提供：

- **一 HCE 多卡**：一个 `HostApduService` 可在 MiPay 选卡页中动态展开为多张独立卡面，无需拆分多个服务或让用户逐张手动添加。
- **动态 UID 切换**：每张卡可独立指定 4 / 7 / 10 字节固定 UID；用户切到哪张卡就自动应用对应 UID，未指定时自动重置为 Android 随机 UID。
- **切卡回调联动**：通过 `on_card_selected`（及可选 `on_card_deselected`）实时获知当前激活的卡编号，`processCommandApdu` 据此分发对应卡片逻辑。
- **自定义卡面与按卡验证**：通过 `content://` 直接提供卡面图片（支持渐变主题色兜底），并可按卡声明是否需要 MiPay 原生指纹验证。
- **运行时同步**：应用内增删改卡片后，打开 MiPay 时自动拉取最新列表（带 `1500 ms` 防抖与异常缓存回退），无需用户重复配置。

## 1. Manifest 声明

在原有 `host_apdu_service` `<meta-data>` 外额外声明 `com.akinachan.mipayhce.enhance_host_apdu_service`，并导出对应 `ContentProvider`：

```xml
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

    <meta-data
        android:name="com.akinachan.mipayhce.enhance_host_apdu_service"
        android:value="com.example.app.mipayhce.enhance" />
</service>

<provider
    android:name=".MyEnhanceProvider"
    android:authorities="com.example.app.mipayhce.enhance"
    android:exported="true" />
```

- `android:value` 留空或填 `"true"` 时，默认使用 `${packageName}.mipayhce.enhance` 作为 authority。
- 卡对象不包含 `aids` 字段：AID 直接复用服务 `@xml/apduservice` 的静态声明。

## 2. 协议常量

| 项目 | 值 |
| :--- | :--- |
| Meta-data 名称 | `com.akinachan.mipayhce.enhance_host_apdu_service` |
| 支持版本范围 | `MIN_SUPPORTED_VERSION = 1`，`MAX_SUPPORTED_VERSION = 1` |
| 单次查询超时 / 防抖 | `1500 ms` / `1500 ms` |
| 推荐卡面尺寸 | `1012 × 638` px（约 `1.586:1`） |

## 3. 接口定义（`ContentResolver.call`）

MiPayHCE 调用 `contentResolver.call(Uri.parse("content://<authority>"), method, arg, extras)`：

| `method` | 必选 | `arg` | `extras` Bundle | 返回 `Bundle` | 说明 |
| :--- | :---: | :--- | :--- | :--- | :--- |
| `get_protocol_version` | 是 | `null` | `service_name` (`String`) | `protocol_version` (`Int`) | 返回当前支持的扩展协议版本（`1`） |
| `get_cards` | 是 | `null` | `service_name` (`String`) | `cards` (`ArrayList<Bundle>`) | 返回可注入 MiPay 的卡对象列表 |
| `on_card_selected` | 是 | `card_id` | `card_id`, `service_name`, `timestamp` | 可选 | 切到某张卡时异步通知目标服务 |
| `on_card_deselected` | 否 | `card_id` | `card_id`, `service_name`, `timestamp` | 可选 | 切走或关闭 MiPay 时通知；未实现时忽略异常 |

## 4. 卡对象字段（`get_cards`）

| Key | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `card_id` | `String` | 是 | 服务内唯一卡编号（空条目忽略，重复 ID 保留首条） |
| `card_name` | `String` | 否 | 卡面名称，为空时回退使用 `card_id` |
| `card_uid` | `String?` | 否 | 4 / 7 / 10 字节十六进制 UID（自动过滤分隔符）；为空或非法时重置为随机 UID |
| `cover_uri` | `String?` | 否 | `content://` 卡面 URI，需同时允许 `com.akinachan.mipayhce` 和 `com.miui.tsmclient` 读取 |
| `auth_requirement` | `Int` | 否 | `0` = 无（默认），`1` = 需生物识别（复用 MiPay 原生指纹） |
| `accent_color` | `Int` | 否 | ARGB 整型颜色，无卡面图或读取失败时用于渐变兜底 |

## 5. Kotlin 参考实现

### 状态共享（`ActiveCardStore.kt`）

```kotlin
package com.example.app.hce

import java.util.concurrent.atomic.AtomicReference

object ActiveCardStore {
    private val activeCardId = AtomicReference<String?>(null)

    fun select(cardId: String?) {
        activeCardId.set(cardId)
    }

    fun deselect(cardId: String?) {
        if (cardId == null) activeCardId.set(null)
        else activeCardId.compareAndSet(cardId, null)
    }

    fun current(): String? = activeCardId.get()
}
```

### Provider 实现（`MyEnhanceProvider.kt`）

```kotlin
package com.example.app.hce

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

class MyEnhanceProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        return when (method) {
            METHOD_GET_PROTOCOL_VERSION -> Bundle().apply {
                putInt(KEY_PROTOCOL_VERSION, PROTOCOL_VERSION)
            }

            METHOD_GET_CARDS -> Bundle().apply {
                val cards = arrayListOf(
                    Bundle().apply {
                        putString(KEY_CARD_ID, "campus_01")
                        putString(KEY_CARD_NAME, "校园卡")
                        putString(KEY_CARD_UID, "04 A1 B2 C3")
                        putString(KEY_COVER_URI, "content://$AUTHORITY/covers/campus_01.jpg")
                        putInt(KEY_AUTH_REQUIREMENT, AUTH_NONE)
                        putInt(KEY_ACCENT_COLOR, Color.parseColor("#1A73E8"))
                    },
                    Bundle().apply {
                        putString(KEY_CARD_ID, "badge_02")
                        putString(KEY_CARD_NAME, "门禁工牌")
                        // 不传 KEY_CARD_UID 即使用 Android 随机 UID
                        putInt(KEY_AUTH_REQUIREMENT, AUTH_BIOMETRIC)
                        putInt(KEY_ACCENT_COLOR, Color.parseColor("#006A6A"))
                    }
                )
                putParcelableArrayList(KEY_CARDS, cards)
            }

            METHOD_ON_CARD_SELECTED -> {
                val cardId = arg?.takeIf { it.isNotBlank() } ?: extras?.getString(KEY_CARD_ID)
                ActiveCardStore.select(cardId)
                Bundle.EMPTY
            }

            METHOD_ON_CARD_DESELECTED -> {
                val cardId = arg?.takeIf { it.isNotBlank() } ?: extras?.getString(KEY_CARD_ID)
                ActiveCardStore.deselect(cardId)
                Bundle.EMPTY
            }

            else -> super.call(method, arg, extras)
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (!mode.startsWith("r")) throw SecurityException("Read-only access only")
        val segments = uri.pathSegments
        if (segments.size != 2 || segments[0] != "covers") {
            throw FileNotFoundException("Unsupported URI: $uri")
        }
        val safeName = File(segments[1]).name
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val file = File(ctx.filesDir, "covers/$safeName")
        if (!file.isFile) throw FileNotFoundException("Cover not found: $safeName")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? =
        if (uri.lastPathSegment?.endsWith(".png", ignoreCase = true) == true) "image/png" else "image/jpeg"

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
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

### HCE 服务（`MyHceService.kt`）

```kotlin
package com.example.app.hce

import android.nfc.cardemulation.HostApduService
import android.os.Bundle

class MyHceService : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        val apdu = commandApdu ?: return SW_UNKNOWN
        return when (ActiveCardStore.current()) {
            "campus_01" -> handleCampusApdu(apdu)
            "badge_02" -> handleBadgeApdu(apdu)
            else -> handleDefaultApdu(apdu)
        }
    }

    override fun onDeactivated(reason: Int) {}

    private fun handleCampusApdu(apdu: ByteArray): ByteArray = SW_OK
    private fun handleBadgeApdu(apdu: ByteArray): ByteArray = SW_OK
    private fun handleDefaultApdu(apdu: ByteArray): ByteArray = SW_OK

    companion object {
        private val SW_OK = byteArrayOf(0x90.toByte(), 0x00.toByte())
        private val SW_UNKNOWN = byteArrayOf(0x6F.toByte(), 0x00.toByte())
    }
}
```

## 6. 关键约束

- **超时限制**：`get_protocol_version` 与 `get_cards` 单次超时 `1500 ms`，不要在 `call()` 中做网络请求或重 IO。
- **权限**：勿设置拦截 `com.miui.tsmclient` 或 `com.akinachan.mipayhce` 的 `android:readPermission`。
- **路径安全**：`openFile()` 中净化文件名（如 `File(name).name`），避免路径穿越。
- **回调顺序与多进程**：回调在单线程队列按序执行（先 `on_card_deselected`，后 `on_card_selected`）。多进程应用请通过持久化或 IPC 共享激活状态，勿仅用内存单例。
- **版本状态**：返回版本不在 `MIN..MAX`（当前 `1..1`）内或调用失败时，扫描页会显示红色 **Unsupported** 并禁用扩展添加按钮。
