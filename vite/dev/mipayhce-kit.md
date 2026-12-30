# MiPayHCEKit（v1）

MiPayHCEKit 是放在仓库根目录 `MiPayHCEKit/` 下的独立 Kotlin SDK 模块。第三方开发者引入该模块并派生 `MiPayHCEKitService`，就可以通过双向 AIDL 增强设备上已有的标准或扩展 HCE 服务。

运行时由常驻的 `com.android.nfc`（或 `com.google.android.nfc`）进程托管连接和权限校验，并与 `com.miui.tsmclient` 通过受 UID 校验的内部 Binder 桥联动。MiPayHCE 不替第三方模块保存业务数据，只在本地和 `RemotePreferences` 里记录每个模块的启用开关和用户勾选的作用域。

## 1. 模块结构与接入依赖

`MiPayHCEKit/` 的 AIDL 接口定义独立放在 `src/main/aidl/` 目录，Kotlin 封装代码放在 `src/main/java/`：

```text
MiPayHCEKit/
├── build.gradle.kts
├── consumer-rules.pro
└── src/main/
    ├── AndroidManifest.xml
    ├── aidl/com/akinachan/mipayhce/kit/
    │   ├── IMiPayHCEKitModule.aidl         # oneway：宿主 -> 模块异步事件
    │   └── IMiPayHCEKitHost.aidl           # 同步：模块 -> 宿主能力调用
    └── java/com/akinachan/mipayhce/kit/
        ├── MiPayHCEKitConstants.kt         # Action、meta-data 键、API 版本与返回码
        ├── MiPayHCEKitCardId.kt            # 复用 syntheticAid 的卡片 ID 解析与构建
        ├── MiPayHCEKitCardInfo.kt          # getScopedCards() 返回的卡片信息模型
        ├── MiPayHCEKitHost.kt              # IMiPayHCEKitHost 的 Kotlin 封装
        └── MiPayHCEKitService.kt           # 供第三方派生的抽象 Service 基类
```

### 从 Maven Central 接入（推荐）

确保项目已启用 `mavenCentral()`（通常在 `settings.gradle.kts` 的 `dependencyResolutionManagement.repositories` 中）：

```kotlin
// build.gradle.kts (Kotlin DSL)
dependencies {
    implementation("com.akinachan:mipayhcekit:1.1.0")
}
```

```groovy
// build.gradle (Groovy)
dependencies {
    implementation 'com.akinachan:mipayhcekit:1.1.0'
}
```

- 要求应用模块 `minSdk >= 29`。
- 当前最新版本为 `1.1.0`，版本号对应仓库中以 `kit-v` 开头的发布标签（例如 `kit-v1.1.0`）。

### 本地模块或 AAR 接入

如需本地源码联调，也可以在工程中引入 `:MiPayHCEKit` 模块，或将自行编译的 AAR 放入 `libs/` 目录。`consumer-rules.pro` 会自动保留 AIDL Stub 以及 `MiPayHCEKitService` 的子类，避免 R8 混淆破坏跨进程调用。

## 2. Manifest 声明与作用域模式

在 `AndroidManifest.xml` 中导出一个继承 `MiPayHCEKitService` 的 `<service>`，并声明 `com.akinachan.mipayhce.kit.ACTION_MODULE_SERVICE` 和版本 meta-data：

```xml
<service
    android:name=".MyKitModuleService"
    android:exported="true">
    <intent-filter>
        <action android:name="com.akinachan.mipayhce.kit.ACTION_MODULE_SERVICE" />
    </intent-filter>

    <!-- 必填：声明支持的 MiPayHCEKit 版本（当前 v1） -->
    <meta-data
        android:name="com.akinachan.mipayhce.kit.version"
        android:value="1" />

    <!-- 可选：模块展示名称与简介 -->
    <meta-data
        android:name="com.akinachan.mipayhce.kit.name"
        android:value="校园卡增强模块" />
    <meta-data
        android:name="com.akinachan.mipayhce.kit.description"
        android:value="显示余额并处理快捷充值" />

    <!-- 可选：作用域声明（static_scope 与 recommended_scope 二选一） -->
    <meta-data
        android:name="com.akinachan.mipayhce.kit.static_scope"
        android:resource="@array/kit_static_scope" />
    <!-- 或：
    <meta-data
        android:name="com.akinachan.mipayhce.kit.recommended_scope"
        android:value="com.example.hce/.CampusHceService,com.example.other" />
    -->
</service>
```

| Meta-data 键 | 必填 | 格式 | 说明 |
| :--- | :---: | :--- | :--- |
| `com.akinachan.mipayhce.kit.version` | 是 | `Int` 或数字字符串 | 当前为 `1`。缺失或不在 `KIT_PROTOCOL_MIN_VERSION..KIT_PROTOCOL_MAX_VERSION` 内时，模块页会禁用启用开关，NFC 侧也不会绑定该服务 |
| `com.akinachan.mipayhce.kit.name` | 否 | 字符串或 `@string/...` | 未设置时依次回退到 Service label 与应用名 |
| `com.akinachan.mipayhce.kit.description` | 否 | 字符串或 `@string/...` | 展示在 MiPayHCE「模块」页卡片上 |
| `com.akinachan.mipayhce.kit.static_scope` | 否 | `@array/...`、`@string/...` 或 `,`/`;`/换行分隔字符串 | 静态作用域。用户在「模块」页只能在声明的 HCE 服务里勾选；`com.android.nfc` 运行时也会再和静态声明做交集 |
| `com.akinachan.mipayhce.kit.recommended_scope` | 否 | 同上 | 推荐作用域。匹配的服务在「模块」页置顶并标注「推荐」，用户仍可自由勾选其他 HCE 服务 |

- 同时声明 `static_scope` 和 `recommended_scope` 时，以 `static_scope` 为准。
- 两者都不声明时，用户可以在「模块」页自由勾选任意 HCE 服务。
- 作用域条目支持精确服务名（`pkg/.MyHceService` 或 `pkg/pkg.MyHceService`），也支持裸包名（`pkg`，匹配该包下全部 HCE 服务）。

### 单 APK 声明多个模块

MiPayHCE 通过 `PackageManager.queryIntentServices()` 扫描模块，按 `Service` 组件（`packageName/serviceClassName`）而不是按包名区分条目。同一个 APK 可以在 `AndroidManifest.xml` 中声明多个继承 `MiPayHCEKitService` 的 `<service>`，只要每个 `<service>` 各自声明 `com.akinachan.mipayhce.kit.ACTION_MODULE_SERVICE` 以及自身的 `version`、`name`、`description` 和作用域 meta-data，就会在「模块」页显示为多个独立模块。

宿主侧按组件分别保存启用开关与作用域配置，`com.android.nfc` 也会为每个已启用的 `<service>` 单独调用 `bindService()`，分配各自的 `IMiPayHCEKitHost` 会话和事件派发队列，启停与余额覆盖互不影响。

同一个 APK 内的多个 `MiPayHCEKitService` 默认运行在同一进程并共享应用数据目录。SDK 基类会为每个 Service 实例分别持有 `kitHost` 和回调队列；如果你的应用还维护进程内缓存或本地存储（例如 `SharedPreferences`），应按模块分开保存，避免不同模块互相读写配置。

## 3. 卡片 ID 规则（`MiPayHCEKitCardId`）

事件回调和宿主接口复用 MiPayHCE 现有的合成 AID 作为全局唯一 `cardId`：

- 标准 HCE 卡：`MIPAY_HCE:<id>`
- 扩展 HCE 卡：`MIPAY_HCE:ENH:<packageName>/<serviceClassName>:<rawCardId>`

`MiPayHCEKitCardId` 提供以下辅助方法：

- `isStandardCard(cardId)` / `isExtendedCard(cardId)`
- `extractStandardCardId(cardId): String?`
- `extractExtendedServiceKey(cardId): String?`
- `extractExtendedRawCardId(cardId): String?`
- `buildStandardCardId(id)` / `buildExtendedCardId(serviceKey, rawCardId)`

## 4. 异步事件回调（`IMiPayHCEKitModule`）

`IMiPayHCEKitModule.aidl` 声明为 `oneway interface`。`com.android.nfc` 会给每个已启用模块分配独立的单线程守护执行器（`MiPayHCEKit-Disp-<shortName>`），按顺序发出事件并在派发前拷贝 APDU `ByteArray`，避免阻塞 NFC 线程或 APDU 转发。

在模块进程内，`MiPayHCEKitService` 同样把所有回调投递到单线程守护队列 `MiPayHCEKit-Callback` 顺序执行，并捕获未处理异常防止崩溃影响 Binder 线程。

| 回调方法 | 触发时机 |
| :--- | :--- |
| `onModuleLoaded()` | 模块启用且绑定成功并收到 `IMiPayHCEKitHost` 后触发。若此刻作用域内已有激活卡片，紧接着会再收到 `onCardSelected(cardId)` |
| `onModuleUnloaded()` | 模块被停用、移除、解绑或 Service 销毁时触发（至多执行一次）。宿主同时会清空该模块持有的余额覆盖 |
| `onCardSelected(cardId: String)` | 当前生效卡片进入模块作用域时触发（涵盖双击选卡页切换、默认卡/智能选卡切换及切回小米钱包） |
| `onCardDeselected(cardId: String)` | 当前生效卡片离开模块作用域、退卡、65 秒临时超时或切离小米钱包时触发 |
| `onCardActived(cardId: String)` | 作用域内的卡处于激活态且手机进入读卡器电磁场时触发 |
| `onCardDeactived(cardId: String)` | 手机离开电磁场或射频会话结束时触发 |
| `onPhoneReceivedApdu(cardId: String, apdu: ByteArray)` | 作用域内的卡收到读卡器下发的 APDU 后异步触发 |
| `onPhoneSentApdu(cardId: String, apdu: ByteArray)` | 作用域内的卡返回响应 APDU 并写回 NFCC 之后异步触发 |
| `onChargeButtonPressed(cardId: String)` | 用户点击 MiPay 中该卡片的充值按钮时触发 |

> 若 `onHostEmulationData` 在未经过 `onHostEmulationActivated` 的情况下收到 APDU，或者会话中途目标卡发生变化，宿主会自动补发 `onCardActived`（以及必要的 `onCardDeactived`），保证进出场事件成对出现。

## 5. 宿主能力接口（`IMiPayHCEKitHost`）

`MiPayHCEKitService` 提供同名的 `protected` 便捷方法（未连接时直接返回 `RESULT_ERR_NOT_CONNECTED`），也可以通过 `kitHost: MiPayHCEKitHost?` 直接调用。

### 特权拉起 Activity / Service

- `launchActivity(intent: Intent): Int`
- `launchService(intent: Intent, foreground: Boolean = false): Int`

`com.android.nfc` 在校验通过后通过 `Binder.clearCallingIdentity()` 以当前用户身份执行 `startActivityAsUser`、`startForegroundServiceAsUser` 或 `startServiceAsUser`。强制限制如下：

- `intent` 不能为空，`intent.selector` 必须为 `null`。
- `intent.component` 必须存在，且 `packageName` 与 `className` 均非空。
- 目标包名只能是模块自身包名，或者该模块当前已生效作用域内 HCE 服务的包名。
- 拷贝 `Intent` 时会剥离 `FLAG_GRANT_READ_URI_PERMISSION`、`FLAG_GRANT_WRITE_URI_PERMISSION`、`FLAG_GRANT_PERSISTABLE_URI_PERMISSION` 与 `FLAG_GRANT_PREFIX_URI_PERMISSION` 四个标志位，避免借用 `com.android.nfc` 的 URI 授权。
- 启动 Activity 时自动附加 `Intent.FLAG_ACTIVITY_NEW_TASK`。

### 显示原生交易结果

- `showTransactionResult(cardId: String, success: Boolean, amountFen: Long? = null, message: String? = null): Int`
- `showTransactionSuccess(cardId: String, amountFen: Long? = null, message: String? = null): Int`
- `showTransactionFailure(cardId: String, amountFen: Long? = null, message: String? = null): Int`

金额 `amountFen` 以分为单位（例如 `1250L` 显示为 `12.50`），传 `null` 时隐藏金额区域。校验 `cardId` 属于该模块生效作用域后，经内部 Binder 桥转发给 `com.miui.tsmclient`：

- `SwitchCardFragment` 正在前台可见且卡堆包含该卡时，通过 `HciEventInfo`（类型 `NonTransaction`）复用原生结果页脚动画，并按需显示自定义金额与状态文案。
- 否则在灵动岛通知可用时调用 `SimpleCardSwipingNotificationUtils` 展示成功/失败图标、金额和余额；不可用时尝试拉起 `DoubleClickActivity` 展示结果，失败则回退到通知。
- 合成卡不会触发 `UploadHciEventWorker` 上报云端。

### 更新或清除余额与充值按钮

- `updateCardBalance(cardId: String, balanceFen: Long, showRechargeButton: Boolean = false): Int`
- `clearCardBalance(cardId: String): Int`

余额 `balanceFen` 同样以分为单位，不受小米原生 `-100` 至 `1000` 元区间限制。调用后会把覆盖项保存在 `com.android.nfc` 的易失内存中，并同步给 `com.miui.tsmclient` 原地刷新当前卡片的余额栏与充值按钮显隐。`com.miui.tsmclient` 尚未启动时同样返回 `RESULT_OK`，等它连接后再一次性同步当前内存覆盖表。

### 查询作用域内的卡片

- `getScopedCards(): List<MiPayHCEKitCardInfo>`

仅返回当前模块**已生效作用域内**已添加到 MiPayHCE 的标准卡与扩展卡（不在作用域内的卡片不会返回；未连接、会话失效或越权时返回空列表）。适合在 `onModuleLoaded()` 中预加载余额，或在模块设置页中让用户绑定具体卡片。

`MiPayHCEKitCardInfo` 字段说明：

| 字段 | 类型 | 说明 |
| :--- | :--- | :--- |
| `cardId` | `String` | 全局唯一卡片 ID（复用 MiPayHCE 的 `syntheticAid`） |
| `cardName` | `String` | 卡面展示名称 |
| `packageName` | `String` | 对应 HCE 服务所属包名 |
| `serviceClassName` | `String` | 对应 `HostApduService` 类名 |
| `serviceKey` | `String` | 计算属性：`$packageName/$serviceClassName` |
| `isExtended` | `Boolean` | 是否为扩展 HCE 协议卡片 |
| `rawCardId` | `String` | 标准卡为内部卡片 ID；扩展卡为扩展服务声明的 `card_id` |
| `enabled` | `Boolean` | 该卡片或所属扩展服务当前是否已启用 |

> 扩展卡数据优先从 `RemotePreferences` 缓存读取；若缓存为空且服务已启用，宿主会尝试一次短超时（`400 ms`）、不唤醒应用的实时查询。

### 返回码（`MiPayHCEKitConstants`）

| 常量 | 值 | 含义 |
| :--- | :---: | :--- |
| `RESULT_OK` | `0` | 调用成功 |
| `RESULT_ERR_NOT_CONNECTED` | `-1` | 模块尚未连接或会话已失效 |
| `RESULT_ERR_INVALID_ARGUMENT` | `-2` | 参数为空、`selector != null` 或 `cardId` 为空 |
| `RESULT_ERR_MISSING_COMPONENT` | `-3` | `Intent` 缺少显式非空 `ComponentName` |
| `RESULT_ERR_SCOPE_DENIED` | `-4` | 目标包名或 `cardId` 不在当前生效作用域内 |
| `RESULT_ERR_UNAUTHORIZED` | `-5` | 调用方 UID 与已验证的模块 UID 不一致 |
| `RESULT_ERR_TSM_UNAVAILABLE` | `-6` | `com.miui.tsmclient` 内部桥未连接（主要影响 `showTransactionResult`） |
| `RESULT_ERR_LAUNCH_FAILED` | `-7` | 系统拉起 Activity / Service 失败 |
| `RESULT_ERR_REMOTE` | `-8` | 跨进程调用抛出了 `RemoteException` |

## 6. Kotlin 参考实现

```kotlin
package com.example.kitmodule

import android.content.ComponentName
import android.content.Intent
import com.akinachan.mipayhce.kit.MiPayHCEKitCardId
import com.akinachan.mipayhce.kit.MiPayHCEKitService

class MyKitModuleService : MiPayHCEKitService() {

    override fun onCardSelected(cardId: String) {
        if (MiPayHCEKitCardId.isExtendedCard(cardId)) {
            val rawId = MiPayHCEKitCardId.extractExtendedRawCardId(cardId)
            // 根据自身本地数据查询余额并推送到 MiPay 原生余额栏
            updateCardBalance(cardId, balanceFen = 2580L, showRechargeButton = true)
        }
    }

    override fun onPhoneSentApdu(cardId: String, apdu: ByteArray) {
        // 识别到扣款成功响应时，调用 MiPay 原生交易结果界面
        if (apdu.size >= 2 && apdu[apdu.lastIndex - 1] == 0x90.toByte() && apdu.last() == 0x00.toByte()) {
            showTransactionSuccess(cardId, amountFen = 200L, message = "消费成功")
        }
    }

    override fun onChargeButtonPressed(cardId: String) {
        val intent = Intent().apply {
            component = ComponentName(packageName, "$packageName.RechargeActivity")
            putExtra("card_id", cardId)
        }
        launchActivity(intent)
    }
}
```

## 7. 约束与注意事项

- 同一 APK 可以同时声明 Extended HCE（`ContentProvider` + `HostApduService`）和多个 MiPayHCEKit（`MiPayHCEKitService`），各组件的扫描与生命周期互不干扰。
- MiPayHCE 不持久化余额和交易状态。模块需要自己保存业务数据，并在 `onModuleLoaded` 或 `onCardSelected` 时主动调用 `updateCardBalance` 恢复显示。
- 宿主在每次能力调用时都会校验 `Binder.getCallingUid()` 以及最新生效的作用域配置。用户在「模块」页缩小作用域或关闭模块后，旧会话的 `IMiPayHCEKitHost` 授权会立刻失效。
- `onModuleLoaded` 之后模块进程如果被系统回收，`com.android.nfc` 会按退避间隔（1s、2s、4s、8s、15s、30s）自动重连。
