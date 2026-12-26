# 系统适配器接入指南

MiPayHCE 的 Xposed 模块分为功能层（`xposed/core/`）和注入层（`xposed/adapter/`），中间通过 `xposed/core/port/` 定义的接口通信。适配一个新的手机系统或大版本时，通常只需要在 `xposed/adapter/<rom>/` 下实现一套适配器并注册到 `SystemAdapterRegistry`，不用修改功能层、主 App UI 或 MiPayHCEKit 协议。

## 分层边界

- 功能层（`xposed/core/`）负责状态机、APDU 转发、远程配置读取、增强卡缓存、原始封面图解码、孤儿卡判断规则和 MiPayHCEKit 跨进程运行时。这里不包含任何厂商类名、混淆符号、硬编码钱包包名，也不操作 `View`、`Drawable` 或 `Icon`。
- 接口层（`xposed/core/port/`）定义 `SystemAdapter`、`NfcInjectionPort` / `NfcEventListener`、`WalletInjectionPort` / `WalletEventListener` 以及纯数据模型 `PortModels`。
- 注入层（`xposed/adapter/`）负责识别当前 ROM、Hook 厂商 NFC 服务和系统钱包、合成钱包内部的卡片对象、裁剪渲染封面，以及执行具体的余额条、交易结果和残留数据清理操作。

`WalletEventListener.loadCardCover(context, cardId)` 只返回原始 `Bitmap`。缩放、圆角、`RoundedBitmapDrawable` 或通知栏 `Icon` 由各个适配器按目标钱包的 UI 尺寸自行处理。

## 1. 实现 `SystemAdapter`

在 `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/<rom>/` 下新建入口类，实现 `com.akinachan.mipayhce.xposed.core.port.SystemAdapter`：

```kotlin
package com.akinachan.mipayhce.xposed.adapter.example

import com.akinachan.mipayhce.xposed.core.port.NfcInjectionPort
import com.akinachan.mipayhce.xposed.core.port.SystemAdapter
import com.akinachan.mipayhce.xposed.core.port.WalletInjectionPort
import io.github.libxposed.api.XposedModule

class ExampleSystemAdapter : SystemAdapter {
    override val id: String = "example"
    override val displayName: String = "ExampleOS"
    override val priority: Int = 20

    override val nfcPackages: Set<String> = setOf("com.android.nfc")
    override val walletPackages: Set<String> = setOf("com.vendor.wallet")

    override fun matches(): Boolean {
        // 读取系统属性或特征类，非目标 ROM 必须返回 false
        return false
    }

    override fun createNfcPort(module: XposedModule): NfcInjectionPort {
        return ExampleNfcInjector(module)
    }

    override fun createWalletPort(module: XposedModule): WalletInjectionPort {
        return ExampleWalletInjector(module)
    }
}
```

`SystemAdapterRegistry.resolve()` 会按 `priority` 从高到低遍历已注册的适配器，返回第一个 `matches() == true` 的实现。

几个要注意的地方：

- `matches()` 要严格限定到目标 ROM（例如读取厂商专属 `ro.*` 系统属性）。如果多个适配器存在版本重叠，把更具体的适配器 `priority` 设得更高。
- `nfcPackages` 和 `walletPackages` 会同时用于进程过滤、`MiPayHceModule` 入口分派、动态作用域申请以及 `KitWalletBridgeServer` 的调用方 UID 校验，写准确即可。

## 2. 实现 `NfcInjectionPort`

NFC 侧实现 `NfcInjectionPort`，并在 `install()` 中把钩子事件转发给 `NfcEventListener`：

```kotlin
interface NfcInjectionPort {
    fun install(classLoader: ClassLoader, listener: NfcEventListener)
    fun isSystemWalletSelected(): Boolean
    fun reapplyRouting(action: RoutingAction, reason: String)
    fun sendApduResponse(data: ByteArray)

    fun setCustomUid(uidBytes: ByteArray?): Int = NciNativeBridge.setUid(uidBytes)
    fun setCustomAts(atsBytes: ByteArray?): Int = NciNativeBridge.setAts(atsBytes)
    fun resetRadioIdentity(reason: String) {}
    fun onDefaultCardRfActivated(target: ActiveHceTarget) {}
}
```

需要实现的核心方法：

- `install(classLoader, listener)`：Hook 系统 NFC 服务，在拿到实例和 `Context` 后调用 `listener.onNfcServiceReady(context)`；监听系统默认钱包切换并调用 `listener.onSystemWalletChanged(isSystemWalletSelected)`；Hook 路由参数与发现参数计算，在 `listener.getActiveTarget() != null` 时切向 HOST 路由。
- `isSystemWalletSelected()`：返回系统当前真实默认钱包是否为该 ROM 原生钱包（如果用户切到了其他 HCE 钱包，功能层会据此暂停接管并还原自定义 UID/ATS）。注意避免被自己的路由伪装逻辑重入影响。
- `reapplyRouting(action, reason)`：按 `RoutingAction.APPLY_TARGET` 或 `RoutingAction.RESTORE_DEFAULT` 在单线程中清理并重建 NFCC 路由表，需要更新 UID/ATS 时暂停 discovery、调用 `setCustomUid` / `setCustomAts`、稍作等待后再恢复 discovery。
- `sendApduResponse(data)`：把 `HostApduService` 返回的 APDU 响应发回 NFCC（标准 AOSP 通常反射调用 `NfcService.sendData(byte[])`）。

带有默认实现的方法按需覆写：

- `setCustomUid` / `setCustomAts` 默认调用 `NciNativeBridge`（静态 JNI 符号固定在 `xposed.common.nfc` 包下）。如果目标芯片或 NFC 协议栈有特殊实现，可以覆写。
- `resetRadioIdentity(reason)` 在用户切换走默认钱包时调用，用来单独复位修改过的 UID/ATS，不动路由表。
- `onDefaultCardRfActivated(target)` 只在纯默认卡模式下触发 RF 激活时调用。例如 HyperOS 在这里发 `com.miui.nfc.action.RF_ON` 拉起刷卡界面或灵动岛提示；不需要的 ROM 留空即可。

### 复用 `adapter/aosp/`

标准 AOSP 的 `AidRoutingManager` 和 `HostEmulationManager` 钩子已经抽到 `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/aosp/`：

- `AospAidRoutingInjector`：拦截 `AidRoutingManager.configureRouting(HashMap, boolean)`，保留 on-host 条目并把当前目标卡的真实 AID 强制写入 HOST 路由。
- `AospHostEmulationInjector`：拦截 `onHostEmulationActivated`、`onHostEmulationData` 和 `onHostEmulationDeactivated`，转发给 `listener.onRfSessionActivated()`、`listener.onApduReceived(apdu)`、`listener.onRfSessionDeactivated()`。
- `AospNfcRoutingConstants`：提供 `ROUTE_HOST`、`ROUTE_ESE`、`POWER_STATE_HOST_ALL`、`HOST_DEFAULT_ROUTE_ENTRY` 和 `AID_INFO_*` 常量。

大多数 Android 系统的 NFC 服务都可以直接复用这三个类，只自己补厂商特有的 `NfcService` 路由和默认钱包监听。

## 3. 实现 `WalletInjectionPort`

钱包侧接口把可选 UI 和清理能力直接平铺在 `WalletInjectionPort` 上，并带有默认空实现或返回 `false`：

```kotlin
interface WalletInjectionPort {
    fun install(classLoader: ClassLoader, listener: WalletEventListener)

    fun onVirtualCardActivated(cardId: String, mode: ActivationMode) {}
    fun cleanupOrphanCards(
        context: Context,
        isDeleted: (cardId: String) -> Boolean,
        isDisabledOrDeleted: (cardId: String) -> Boolean
    ) {}
    fun updateCardBalanceUi(cardId: String, overlay: BalanceOverlayData?) {}
    fun syncBalanceOverlaysUi(overlays: Map<String, BalanceOverlayData>) {}
    fun showTransactionResultUi(result: TransactionResultData): Boolean = false
}
```

适配新系统时可以分步推进：第一版先跑通 `install()` 里的卡片列表注入、写保护、封面渲染和选卡/切卡激活；确认刷卡主链路正常后，再按该钱包的实际能力补上孤儿卡清理、余额栏和交易结果展示。

在钱包 Hook 中通过 `WalletEventListener` 与功能层交互：

- 上下文就绪：拿到可用 `Context` 后调用 `listener.onWalletContextReady(context)`，功能层会据此完成 MiPayHCEKit 桥注册等初始化。
- 卡片查询与识别：`isVirtualCard(cardId)`、`hasVirtualCards()`、`getInjectedCards(context)`、`findVirtualCard(context, cardId)`、`getRealAids(cardId)`。注入卡片列表时应复制返回列表再追加，避免污染钱包内存缓存或写入本地数据库；对云端/eSE 写操作同样用 `isVirtualCard` 拦截。
- 鉴权判定：`shouldRequireAuth(context, cardId)` 返回 `true`/`false` 表示由 MiPayHCE 决定是否要求生物识别，返回 `null` 表示非虚拟卡，放行钱包原逻辑。
- 激活、停用与同步：
  - 快捷选卡页临时切卡传入 `ActivationMode.TRANSIENT`，守护进程或默认卡切卡传入 `ActivationMode.PERSISTENT`。
  - 调用 `listener.onCardActivated(context, cardId, mode)` 返回 `true` 时拦截钱包原激活流程；选中真实卡片时调用 `listener.onCardDeactivated(context, cardId, mode)` 再放行。
  - 在开机、开关 NFC、默认卡变更等系统重同步节点调用 `listener.onSystemStateSynced(context, activeCardId, alreadyActivatedInSync)`，功能层会触发孤儿卡对账并在需要时重发常驻广播。
- 封面与 Kit UI：`loadCardCover(context, cardId)` 返回原始 `Bitmap`；`getBalanceOverlay(cardId)` 读取当前内存中的余额与充值按钮状态；用户在钱包 UI 点击充值按钮时调用 `listener.onRechargeButtonClicked(context, cardId)`。

`PortModels.kt` 中的纯数据模型：

- `VirtualCardDescriptor`：包含 `cardId`、`displayName`、`category`（`CardCategory.ACCESS` / `TRANSIT` / `PAYMENT` / `GENERIC`）、`realAids`、`requireAuth`、`isEnhanced`。
- `BalanceOverlayData`：包含 `balanceFen` 与 `showRechargeButton`。
- `TransactionResultData`：包含 `cardId`、`success`、`hasAmount`、`amountFen`、`message` 和可选的 `currentBalanceFen`。

## 4. 注册适配器与动态作用域

1. 打开 `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/SystemAdapterRegistry.kt`，在 `registeredAdapters` 列表中加入新的适配器实例。
2. 当前模块已在 `app/src/main/resources/META-INF/xposed/module.prop` 中设置 `staticScope=false`，并清空了 `scope.list`。
3. `XposedServiceBridge` 在绑定 libxposed 服务后会自动调用 `SystemAdapterRegistry.resolve()`，把 `nfcPackages + walletPackages` 按 `PackageManager` 过滤出已安装的包，并通过 API 102 的 `XposedService.requestScope()` 申请缺失作用域；用户也可以在 App「设置」页查看当前命中的适配器和逐包授权状态。
4. `app/src/main/AndroidManifest.xml` 已声明 `QUERY_ALL_PACKAGES`，可正常检查目标包是否安装。如果需要精简权限清单，记得把新钱包包名加进 `<queries>`。

## 5. 参考实现与检查清单

可以直接对照 `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/` 查阅现有实现：

- `HyperOsSystemAdapter.kt` 与 `HyperOsSymbols.kt`：用一份符号表同时支持 HyperOS 3 和 HyperOS 4。
- `nfc/`：`HyperOsNfcInjector.kt`、`HyperOsNfcServiceHooks.kt`、`HyperOsNfcRoutingExecutor.kt`。
- `wallet/`：卡片管理、守护进程、快捷刷卡、封面渲染、合成卡工厂、孤儿清理，以及拆分在 `wallet/kit/` 下的 Kit UI 控制器。

提交新适配器前建议检查：

- `xposed/core/` 下没有引入任何新 ROM 的类名、混淆符号或包名。
- 不同适配器之间没有交叉 import。
- `matches()` 在非目标 ROM 上返回 `false`。
- 虚拟卡不会写入钱包本地数据库，也不会触发云端或 eSE 写接口。
- 运行 `./gradlew :app:assembleDebug` 编译通过且无新增错误。
