# 技术说明与构建

## 硬件安全性与路由机制

- **对 NFCC / eSE 硬件无害**：路由修改仅作用于 NFCC 控制器的易失性 **RAM** 监听模式路由表（`defaultRoute`、`defaultIsoDepRoute` 和目标 AID 表项切换至 HOST `0x00`，`powerState = 0x11`），调用序列与小米官方 `MiNfcAdapterService.setSeRouting()` 一致。不写固件、不擦写 Flash、不触碰 eSE 内已有卡片数据。
- **不修改系统持久化设置**：跳过 `setDefaultWallet()`，不改写系统默认钱包配置。即使发生异常，开关一次手机 NFC 即可完整恢复原生 eSE 路由。
- **APDU 转发**：接管期间拦截 `HostEmulationManager.onHostEmulationData(byte[])`，通过 `Messenger` 转发至目标 `HostApduService`，并由 `NfcService.sendData(byte[])` 回传响应；未选中注入卡时直接放行。
- **自动恢复策略**：切回真卡、展开卡包、退出页面或超过 65 秒超时后自动恢复 eSE 路由。

## 能力边界与兼容性

- **协议限制**：仅适用于 **ISO 14443-4 (ISO-DEP / APDU)** 协议的 HCE 服务；MIFARE Classic 扇区/UID 模拟不在 Android HCE 支持范围内。
- **扩展服务查询策略**：打开 MiPay 时仅遍历已添加且启用的扩展服务（带 `1500 ms` 防抖与单次 `1500 ms` 超时保护；异常或超时时保留上一次缓存卡片）。
- **版本适配说明**：相关 Hook 基于 `Smart cards 26.09.21.3.f` 与 `Nfc Service 15` 反编译确认；不同 HyperOS / MIUI 版本的混淆类或方法名可能存在差异。

## 本地构建

构建环境要求：

- JDK 17+（CI 使用 JDK 21）
- Android SDK：`compileSdk 37`、`build-tools 36.0.0`
- Android NDK：`27.2.12479018`（用于编译 `mipayhce_nci` 原生库）

模块支持的 Extend 扩展协议版本范围在 `app/build.gradle.kts` 中配置：

```kotlin
buildConfigField("int", "EXTEND_PROTOCOL_MIN_VERSION", "1")
buildConfigField("int", "EXTEND_PROTOCOL_MAX_VERSION", "1")
```

克隆仓库并编译 Debug APK：

```bash
git clone https://github.com/AkinaHaruka/MiPayHCE.git
cd MiPayHCE
./gradlew :app:assembleDebug
```

产物路径：`app/build/outputs/apk/debug/app-debug.apk`
