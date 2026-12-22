# 开发者总则

## 按标准 Android HCE 规范开发

要让你的应用接入 MiPayHCE，只需按照 [Android 官方 HCE 文档](https://developer.android.com/develop/connectivity/nfc/hce) 开发标准的 `HostApduService` 即可（声明 `HOST_APDU_SERVICE` intent-filter 与 `@xml/apduservice` AID 列表，实现 `processCommandApdu` 处理 ISO 14443-4 APDU）。

- 无需引入任何 MiPayHCE SDK，也无需自行处理 MiPay 注入或 NFCC 路由切换。
- 选卡页注入、路由劫持/恢复、锁屏指纹门禁与 APDU 转发均由 MiPayHCE 统一接管。

## 随机 UID 问题与固定 UID 功能

按 Android HCE 规范，系统出于隐私保护默认在每次 NFC 会话生成**随机 4 字节 UID**。如果读卡器校验或绑定固定卡号（UID），普通 HCE 服务将无法直接通过验证。

为此，MiPayHCE 在底层通过 NCI `LA_NFCID1` 提供了 **4 / 7 / 10 字节固定 UID 覆盖能力**：

- **标准模式**：用户可在 MiPayHCE App 的「已添加卡面」页面为卡片手动添加和切换固定 UID 配置；未配置或切回默认时，显式重置为 Android 随机 UID。
- **扩展模式**：第三方应用接入[扩展 HCE 协议（v1）](/dev/enhance-protocol)后，可在 `get_cards` 返回的卡对象中直接携带 `card_uid` 字段按卡下发固定 UID；留空、`null` 或格式非法时同样重置为随机 UID。

::: warning 能力边界
固定 UID 仅作用于 ISO 14443-3A 抗冲突 UID，不包含 MIFARE Classic 扇区模拟能力。
:::

## 无条件 APDU 转发（突破 `SELECT AID` 限制）

按照 Android 原生 HCE 规范，读卡器必须先发送标准的 `SELECT AID` 命令，系统才能根据静态声明的 AID 匹配并路由到对应的 `HostApduService`。这意味着原生 Android HCE 默认无法兼容那些**不使用 AID 进行应用选择**的智能卡系统。

**MiPayHCE 解决了这一限制**：在 MiPay 中选中目标卡片期间，模块会接管底层的 `HostEmulationManager` 与 NFCC 默认路由，将读卡器发来的**所有 ISO-DEP APDU 无条件直接转发**给当前选中的 `HostApduService`，不再要求读卡器预先发送或命中 `SELECT AID`。

## 进阶阅读

- [扩展 HCE 协议（v1）](/dev/enhance-protocol)：动态多卡、`content://` 卡面、单卡 UID、生物识别与切卡回调。
- [技术说明与构建](/dev/technical-notes)：硬件安全性、路由与 APDU 转发机制、版本范围配置及本地构建。
