# MiPayHCE 扩展协议规范（v1）

[English](ENHANCE_PROTOCOL.md) | 简体中文

MiPayHCE 支持将声明了扩展能力的第三方 Android `HostApduService` 作为可扩展卡片平台接入小米 MiPay 双击电源键选卡页。第三方应用可在运行时动态返回卡片列表、卡面图片、UID 以及生物识别要求，并在用户切卡时接收回调。

APDU 路由改写、NFC UID 应用（及空 UID 重置为随机 UID）和 APDU 转发逻辑仍由 MiPayHCE 统一接管，目标 `HostApduService` 无需修改原有的 APDU 处理方式。

---

## 1. 整体架构与运行流程

```text
第三方扩展 HCE 应用                              MiPayHCE 模块
┌──────────────────────────────┐
│ HostApduService              │◄──── APDU 转发（保持不变）──────────┐
│  ├─ host_apdu_service        │                                    │
│  └─ enhance_host_apdu_...    │                                    │
├──────────────────────────────┤                                    │
│ Enhance ContentProvider      │◄── (1) 扫描与预览 ── MiPayHCE App   │
│  ├─ get_protocol_version     │                                    │
│  ├─ get_cards                │◄── (2) 运行时发现 ── TsmClientHook  │
│  ├─ on_card_selected         │◄── (3) 切卡回调 ─── (tsmclient)     │
│  ├─ on_card_deselected (可选) │                                    │
│  └─ openFile (content://)    │◄── 卡面图片流 ──────────────────────┤
└──────────────────────────────┘                     NfcServiceHook ─┘
                                                  (UID 应用 + 路由劫持)
```

1. **服务扫描与识别**：MiPayHCE 扫描系统已安装的 `HostApduService`。若声明了 `com.akinachan.mipayhce.enhance_host_apdu_service`，模块会调用 `get_protocol_version` 校验兼容性，在列表中以 **扩展 / Extended** 标签与协议版本置顶标注，同时提供 **「标准添加」** 和 **「添加 (扩展能力)」** 两个按钮供用户选择。
2. **运行时动态注入**：用户以扩展模式添加并启用该服务后，`TsmClientHook`（运行于 `com.miui.tsmclient` 进程）会调用 `get_protocol_version` 与 `get_cards` 获取最新卡片列表并注入 MiPay 选卡页（带 `1500 ms` 防抖；若临时超时或出错，保留该服务上一次的缓存卡片）。
3. **卡面渲染**：MiPayHCE App（预览）与 `com.miui.tsmclient`（MiPay 选卡页渲染）均直接通过 `ContentResolver.openInputStream(uri)` 读取卡片的 `cover_uri`。
4. **身份验证**：当 `auth_requirement = 1` 时，切卡激活前会触发 MiPay 原生指纹验证。若用户在 MiPayHCE 设置中将该服务加入「必须验证指纹」列表，则强制覆盖为需要指纹。
5. **切卡回调与 UID 应用**：用户在 MiPay 中切到某张扩展卡片时：
   - 若上一张也是扩展卡片，先异步调用 `on_card_deselected`。
   - 再异步调用当前卡片的 `on_card_selected`。
   - 通过 `NfcServiceHook` / NCI `LA_NFCID1` 应用该卡片的 `card_uid`；若 `card_uid` 为空、`null` 或格式非法，则按 Android 规范显式重置为随机 UID。
   - 按该 HCE 服务原本声明的 AID 劫持路由并转发 APDU。

> **为什么使用 `ContentProvider`（`ContentResolver.call`）作为载体？**
> Android SDK 中 `HostApduService.onBind(Intent)` 为 `final` 方法，无法覆写返回自定义 AIDL Binder。使用 `ContentResolver.call()` 可提供轻量的同步 Binder 调用，避免在 MiPay 选卡页加载时出现 `ServiceConnection` 异步绑定死锁，同时直接复用同一个 `ContentProvider.openFile()` 向 `com.akinachan.mipayhce` 和 `com.miui.tsmclient` 提供 `content://` 卡面图片流。

---

## 2. Manifest 与 HCE XML 声明

在原有 `android.nfc.cardemulation.host_apdu_service` 的 `<meta-data>` 基础上，额外声明 `com.akinachan.mipayhce.enhance_host_apdu_service`，并在同一应用内导出对应的 `ContentProvider`：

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

            <!-- 指向实现本扩展协议的 ContentProvider authority -->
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

- 若 `android:value` 留空、未填写或填 `"true"`，MiPayHCE 默认使用 `${packageName}.mipayhce.enhance` 作为 authority。
- **卡对象不包含 `aids` 字段**：按 Android HCE 规范，AID 属于 `HostApduService` 的编译期静态声明，MiPayHCE 会自动解析并复用该服务 `@xml/apduservice` 中的 AID 列表。

`res/xml/apduservice.xml` 示例：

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

## 3. 接口规范（Protocol v1）

MiPayHCE 通过以下调用访问目标 Provider：

```kotlin
contentResolver.call(Uri.parse("content://<authority>"), method, arg, extras)
```

### 协议常量

| 项目 | 值 |
| :--- | :--- |
| Meta-data 名称 | `com.akinachan.mipayhce.enhance_host_apdu_service` |
| 当前支持协议版本 | `1`（`MIN_SUPPORTED_VERSION = 1`，`MAX_SUPPORTED_VERSION = 1`） |
| 查询调用超时 | `1500 ms` |
| 运行时刷新防抖 | `1500 ms` |
| 推荐卡面尺寸 | `1012 × 638` px（宽高比约 `1.586:1`） |

### 接口列表

| `method` | 是否必选 | `arg` | `extras` Bundle | 返回 `Bundle` | 说明 |
| :--- | :---: | :--- | :--- | :--- | :--- |
| `get_protocol_version` | **必选** | `null` | `service_name` (`String`) | `protocol_version` (`Int`) | 返回当前支持的 MiPayHCE 扩展能力版本（当前为 `1`） |
| `get_cards` | **必选** | `null` | `service_name` (`String`) | `cards` (`ArrayList<Bundle>`) | 返回可注入 MiPay 的卡对象列表 |
| `on_card_selected` | **必选** | `card_id` (`String`) | `card_id` (`String`)<br>`service_name` (`String`)<br>`timestamp` (`Long`) | 可选（可返回 `Bundle.EMPTY` 或 `null`） | 通知目标 HCE 服务当前切到了哪张卡 |
| `on_card_deselected` | 可选 | `card_id` (`String`) | `card_id` (`String`)<br>`service_name` (`String`)<br>`timestamp` (`Long`) | 可选（不强制实现） | 用户切走卡片或关闭 MiPay 选卡页时通知；未实现时模块会静默忽略异常 |

> **调用顺序保证**：切卡与取消选中回调通过单线程后台队列顺序执行（先投递上一张卡的 `on_card_deselected`，再投递新卡的 `on_card_selected`）。

> **多服务区分**：若同一个 APK 内声明了多个支持扩展能力的 `HostApduService`，可通过 `extras?.getString("service_name")`（完整服务类名）区分来源服务。

---

## 4. 卡对象 `Bundle` 字段定义（`get_cards`）

`get_cards` 返回的 `cards`（`ArrayList<Bundle>`）中每个元素代表一张卡片：

| Key | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `card_id` | `String` | **是** | 卡编号（在目标服务内唯一，切卡回调时原样传回）。为空的条目会被忽略；重复的 `card_id` 仅保留第一条。 |
| `card_name` | `String` | 否 | 卡面显示名称。为空或未传时回退使用 `card_id`。 |
| `card_uid` | `String?` | 否 | 十六进制 UID（支持 **4 / 7 / 10 字节**，即 8 / 14 / 20 个十六进制字符，自动忽略空格、冒号等分隔符）。为空、`null` 或非法时，按 Android 规范使用随机 UID。 |
| `cover_uri` | `String?` | 否 | 卡面 `content://` 图片地址。必须同时允许 `com.akinachan.mipayhce` 和 `com.miui.tsmclient` 读取。为空、非 `content://` 或解码失败时使用渐变卡面兜底。 |
| `auth_requirement` | `Int` | 否 | 身份验证要求：<br>• `0` — 无（默认）<br>• `1` — 需要生物识别（复用 MiPay 原生指纹验证） |
| `accent_color` | `Int` | 否 | 可选，ARGB 整型颜色值；无卡面图片或读取失败时用于生成默认渐变卡面。 |

---

## 5. 卡面图片 `content://` 提供方式

- 仅支持 `content://` scheme 的 URI。
- 模块会按 `1012 × 638` px（宽高比约 `1.586:1`）进行采样与居中裁剪。
- 请在 `ContentProvider` 中实现 `openFile(uri: Uri, mode: String)` 并返回只读 `ParcelFileDescriptor`。
- `com.akinachan.mipayhce`（模块内预览）和 `com.miui.tsmclient`（MiPay 刷卡页渲染）都会直接通过 `ContentResolver.openInputStream(uri)` 读取图片。

---

## 6. 完整 Kotlin 参考实现

### 6.1 激活状态共享（`ActiveCardStore.kt`）

```kotlin
package com.example.app.hce

import java.util.concurrent.atomic.AtomicReference

/**
 * 供 MyEnhanceProvider 与 MyHceService 共享当前激活卡编号的内存状态。
 * 若应用采用多进程架构，请改为文件 / 数据库 / IPC 同步。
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

### 6.2 扩展接口 Provider（`MyEnhanceProvider.kt`）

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

                // 示例卡片 1：固定 4 字节 UID + content:// 卡面 + 无需验证
                cards.add(
                    Bundle().apply {
                        putString(KEY_CARD_ID, "campus_01")
                        putString(KEY_CARD_NAME, "校园卡")
                        putString(KEY_CARD_UID, "04 A1 B2 C3")
                        putString(KEY_COVER_URI, "content://$AUTHORITY/covers/campus_01.jpg")
                        putInt(KEY_AUTH_REQUIREMENT, AUTH_NONE)
                        putInt(KEY_ACCENT_COLOR, Color.parseColor("#1A73E8"))
                    }
                )

                // 示例卡片 2：不传 UID（使用 Android 随机 UID）+ 需要生物识别 + 默认渐变卡面
                cards.add(
                    Bundle().apply {
                        putString(KEY_CARD_ID, "badge_02")
                        putString(KEY_CARD_NAME, "门禁工牌")
                        // 不传 KEY_CARD_UID 或传 null/"" 即按 Android 规范使用随机 UID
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
        // 仅允许 content://<authority>/covers/<fileName>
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

### 6.3 HCE 服务（`MyHceService.kt`）

```kotlin
package com.example.app.hce

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.util.Log

class MyHceService : HostApduService() {

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        val apdu = commandApdu ?: return SW_UNKNOWN
        val cardId = ActiveCardStore.current()
        Log.d(TAG, "收到 APDU：activeCardId=$cardId, len=${apdu.size}")

        return when (cardId) {
            "campus_01" -> handleCampusApdu(apdu)
            "badge_02" -> handleBadgeApdu(apdu)
            else -> handleDefaultApdu(apdu)
        }
    }

    override fun onDeactivated(reason: Int) {
        Log.d(TAG, "NFC 会话已断开，reason=$reason")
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

## 7. 接入建议与排查

- **保持查询接口轻量快速**：`get_protocol_version` 与 `get_cards` 的单次调用超时为 **1500 ms**，请勿在 `call()` 内执行网络请求或耗时 IO。
- **权限配置**：请勿在 `<provider>` 上添加会拦截 `com.miui.tsmclient` 或 `com.akinachan.mipayhce` 的 `android:readPermission`，否则两者将无法调用接口或读取卡面图片。
- **防止路径穿越**：在 `openFile()` 中务必校验并净化文件名（例如使用 `File(name).name`），确保仅访问指定目录内的图片文件。
- **UID 格式校验**：仅接受 4 字节（8 位）、7 字节（14 位）或 10 字节（20 位）的十六进制字符串（允许包含空格、冒号或短横线分隔符）；格式非法时会自动回退为随机 UID。
- **列表状态说明**：
  - `扩展 · v1`：协议兼容，可点击「添加 (扩展能力)」接入。
  - `扩展 · Unsupported (vX)`（红色）：返回的版本号不在模块当前支持范围内（`MIN_SUPPORTED_VERSION..MAX_SUPPORTED_VERSION`，当前为 `1..1`），「添加 (扩展能力)」按钮置灰不可点击。
  - `扩展 · Unsupported`（红色）：未找到对应 `authority`、调用异常超时或未返回合法正整数版本号，「添加 (扩展能力)」按钮置灰不可点击。
- **多进程说明**：若 `ContentProvider` 与 `HostApduService` 位于不同进程，请不要仅依赖内存单例，应通过持久化或跨进程通信同步当前激活的 `card_id`。
