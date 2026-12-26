# 开发者总则

## 按标准 Android HCE 规范开发

要让应用接入 MiPayHCE，按照 [Android 官方 HCE 文档](https://developer.android.com/develop/connectivity/nfc/hce) 开发标准的 `HostApduService` 即可（声明 `HOST_APDU_SERVICE` intent-filter 与 `@xml/apduservice` AID 列表，并在 `processCommandApdu` 中处理 ISO 14443-4 APDU）。

应用不需要引入 MiPayHCE SDK，也不需要自己处理 MiPay 注入或 NFCC 路由切换。选卡页与默认卡注入、路由劫持与恢复、锁屏指纹门禁以及 APDU 转发都由 MiPayHCE 处理。对于你在 `@xml/apduservice` 中声明的静态 AID（以及扩展协议卡片声明的 AID），MiPayHCE 会通过 `CardInfo.getAids()` 暴露给小米智能选卡引擎，方便系统按读卡器特征自动匹配。

## 随机 UID 限制与固定 UID

按 Android HCE 规范，系统出于隐私考虑，默认在每次 NFC 会话生成随机 4 字节 UID。如果读卡器校验或绑定了固定卡号（UID），普通 HCE 服务无法直接通过验证。

为此，MiPayHCE 在底层通过 NCI `LA_NFCID1` 提供了 4 / 7 / 10 字节固定 UID 覆盖能力：

- 标准模式下，用户可以在 MiPayHCE App 的「已添加卡面」页面为卡片手动添加和切换固定 UID 配置；未配置或切回默认时，显式重置为 Android 随机 UID。
- 扩展模式下，第三方应用接入[扩展 HCE 协议（v2）](/dev/enhance-protocol)后，可以在 `get_cards` 返回的卡对象中携带 `card_uid` 设置单卡固定 UID，并用 `card_ats`（从 `T0` 开始，不含 `TL`）自定义 ISO 14443-4 ATS。留空或非法时回退默认；只替换历史字节时（适配 Android `IsoDep.getHistoricalBytes()`）必须用定长 4 字节 `00 00 00 00` 占位开头，不接受更短的 `00` 前缀；传入完整 ATS（`T0 != 0`）则按全文写入。

::: warning 能力边界
固定 UID 仅作用于 ISO 14443-3A 抗冲突 UID，不包含 MIFARE Classic 扇区模拟能力。
:::

## 无条件 APDU 转发（突破 `SELECT AID` 限制）

按 Android 原生 HCE 规范，读卡器必须先发送标准的 `SELECT AID` 命令，系统才能根据静态声明的 AID 匹配并路由到对应的 `HostApduService`。因此原生 Android HCE 默认无法兼容那些不使用 AID 进行应用选择的智能卡系统。

在 MiPay 中选中目标卡片期间，或者将目标卡片设为默认 HCE 卡期间，MiPayHCE 会接管底层的 `HostEmulationManager` 与 NFCC 默认路由，将读卡器发来的所有 ISO-DEP APDU 直接转发给当前激活的 `HostApduService`，不要求读卡器预先发送或命中 `SELECT AID`。

## Extend HCE（v2）与 MiPayHCEKit（v1）的区别

MiPayHCE 提供两套面向开发者的接入方式，解决不同的问题，同一个 APK 可以同时实现两者。

- Extend HCE（扩展协议 v2）面向 HCE 服务自身的应用。应用通过导出 `ContentProvider`，在运行时向 MiPay 提供多张虚拟卡、封面图、单卡 UID / ATS、生物识别要求和切卡通知。
- MiPayHCEKit（v1）面向第三方增强模块。模块通过 Maven Central 依赖 `com.akinachan:mipayhcekit`（或本地模块 `:MiPayHCEKit`）并继承 `MiPayHCEKitService`，通过双向 AIDL 连接到 `com.android.nfc`，可以为任意已有的标准或扩展 HCE 服务（包括其他开发者的应用）接收选卡、射频进出场、APDU 收发和充值按钮事件，并调用 MiPay 原生交易结果、余额栏与充值按钮界面，或借用 `com.android.nfc` 身份拉起自身及作用域内服务的组件。

| 对比项 | Extend HCE（v2） | MiPayHCEKit（v1） |
| :--- | :--- | :--- |
| 面向角色 | `HostApduService` 自身开发者 | 增强已有 HCE 服务的第三方模块开发者 |
| 通信机制 | `ContentProvider` (`ContentResolver.call`) | 双向 AIDL（`oneway IMiPayHCEKitModule` + 同步 `IMiPayHCEKitHost`） |
| SDK 依赖 | 无需引入 SDK，按协议实现 Provider | 引入 `com.akinachan:mipayhcekit`（Maven Central）或 `:MiPayHCEKit`，继承 `MiPayHCEKitService` |
| 作用范围 | 仅作用于声明它的那个 `HostApduService` | 在「模块」页按静态、推荐或自由作用域选择任意标准或扩展 HCE 服务 |
| 核心能力 | 动态多卡、`content://` 卡面、单卡 UID / ATS、生物识别、切卡回调 | 9 项异步事件通知、特权拉起组件、原生交易结果弹窗/灵动岛、余额与充值按钮覆盖 |
| 数据保存 | MiPayHCE 缓存卡片快照与封面以便离线唤醒前显示 | MiPayHCE 不替模块保存业务数据，仅保存启用状态与作用域 |
| 共存关系 | 可与 MiPayHCEKit 同时存在于同一 APK | 可与 Extend HCE 同时存在于同一 APK（例如扩展 HCE 应用自带模块来显示余额与消费结果） |

## 进阶阅读

- [扩展 HCE 协议（v2）](/dev/enhance-protocol)：动态多卡、`content://` 卡面、单卡 UID / ATS、生物识别与切卡回调。
- [MiPayHCEKit（v1）](/dev/mipayhce-kit)：双向 AIDL SDK、作用域模式、9 项异步事件、特权组件拉起与原生余额/交易结果接口。
- [技术说明与构建](/dev/technical-notes)：硬件安全性、路由与 APDU 转发机制、版本范围配置及本地构建。
- [Hook 参考](/dev/hook-reference)：`com.miui.tsmclient` 与 `com.android.nfc` Hook 清单、NCI 参数、双槽位状态机和 `xposed/` 目录结构。
- [系统适配器接入指南](/dev/adapter-guide)：功能层与注入层接口契约、新 ROM 适配步骤及动态作用域说明。
- [AkinaHaruka/HCE-Emulator](https://github.com/AkinaHaruka/HCE-Emulator)：接入扩展协议的样板项目。
