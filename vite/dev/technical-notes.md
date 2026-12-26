# 技术说明与构建

## 硬件安全性与路由机制

- 路由修改只作用于 NFCC 控制器的易失性 RAM 监听模式路由表，默认路由项设置为 `HOST_DEFAULT_ROUTE_ENTRY = 0x0039`（HOST `0x00`，`powerState = 0x39`，覆盖亮屏/息屏与锁屏/解锁四种状态），并将 Protocol ISO-DEP（`2, 1`）、Tech A/B/F（`1, 7`）及目标 AID 表项切到 HOST `0x00`（NCI 1.0 下同时设置 `2, 32` 与 `2, 4`）。模块不写固件、不擦写 Flash，也不触碰 eSE 内已有卡片数据。
- 模块不调用 `setDefaultWallet()`，不会修改系统默认钱包配置。`NfcService$*.getSeRouting()` 通过 `ThreadLocal` 旁路 `getDefaultSeSetting()` 伪装，让小米钱包等外部调用方仍读取真实的默认钱包设置。异常情况下开关一次手机 NFC 即可恢复原生 eSE 路由。
- `com.android.nfc` 内维护双槽位状态机（`NfcTargetStateManager`）：常驻槽位 `defaultTarget` 对应默认卡、智能选卡、定时与地理围栏激活，临时槽位 `transientTarget` 对应双击选卡页选择（65 秒 TTL）。新目标与当前已激活路由配置一致时跳过 NFCC 重置，避免打断正在进行的刷卡。
- `com.miui.tsmclient` 侧采用三道隔离防线：在 `CardInfoManager.getAll()` 返回副本中做只读注入（不修改内部 `mList`），在 `CardInfoManager.put()` / `Editor.put()` 过滤合成 AID 防止落盘，并在 `updateCards`、`update`、`deleteCard`、`processCard`、`issue`、`transferOut`、`returnCard` 中短路拦截虚拟卡，阻断 eSE 与云端接口调用。
- 接管期间拦截 `HostEmulationManager.onHostEmulationData(byte[])`，通过 `Messenger` 转发至目标 `HostApduService`，并由 `NfcService.sendData(byte[])` 回传响应；未激活 HCE 卡时直接放行。
- 退出双击选卡页、展开卡包、切回真卡或临时槽位 65 秒超时后，存在默认 HCE 卡时回退到默认卡，否则恢复 eSE 路由。

完整的 Hook 签名表、NCI 参数列表与目录结构见 [Hook 参考](/dev/hook-reference)。

## 能力边界与兼容性

- 仅适用于 ISO 14443-4（ISO-DEP / APDU）协议的 HCE 服务；MIFARE Classic 扇区/UID 模拟不在 Android HCE 支持范围内。
- 打开 MiPay 时只遍历已添加且启用的扩展服务，带 `1500 ms` 防抖与单次 `1500 ms` 超时保护；异常或超时时保留上一次缓存卡片。
- Hook 适配按功能层（`xposed/core/`）与注入层（`xposed/adapter/`）解耦，由 `SystemAdapterRegistry` 按当前设备选择适配器并配合动态作用域（`staticScope=false`）申请目标进程权限。HyperOS 3 和 HyperOS 4 共用统一的 `adapter/hyperos/` 实现，差异集中在 `HyperOsSymbols`。不同 HyperOS / MIUI 小版本的混淆类或方法名可能会有差异，适配新系统请见[系统适配器接入指南](/dev/adapter-guide)。
- MiPayHCEKit 接入说明见 [MiPayHCEKit（v1）](/dev/mipayhce-kit)。余额覆盖仅保存在易失内存中，重启进程或卸载模块后清空。

## 本地构建

构建环境要求：

- JDK 17+（CI 使用 JDK 21）
- Android SDK：`compileSdk 37`、`build-tools 36.0.0`
- Android NDK：`27.2.12479018`（用于编译 `mipayhce_nci` 原生库）

模块支持的 Extend 扩展协议与 MiPayHCEKit 版本范围配置在 `app/build.gradle.kts` 中：

```kotlin
buildConfigField("int", "EXTEND_PROTOCOL_MIN_VERSION", "2")
buildConfigField("int", "EXTEND_PROTOCOL_MAX_VERSION", "2")
buildConfigField("int", "KIT_PROTOCOL_MIN_VERSION", "1")
buildConfigField("int", "KIT_PROTOCOL_MAX_VERSION", "1")
```

克隆仓库并编译 SDK 与 Debug APK：

```bash
git clone https://github.com/AkinaHaruka/MiPayHCE.git
cd MiPayHCE
./gradlew :MiPayHCEKit:assembleDebug :MiPayHCEKit:assembleRelease :app:assembleDebug
```

产物路径：`app/build/outputs/apk/debug/app-debug.apk`、`MiPayHCEKit/build/outputs/aar/`

### 打包与发布 MiPayHCEKit SDK

本地生成符合 Sonatype Central Portal 规范的发布 bundle zip：

```bash
./gradlew :MiPayHCEKit:zipCentralPortalBundle -Pmipayhcekit.version=1.0.0
```

推送 `kit-v*` 标签（例如 `git tag kit-v1.0.0 && git push origin kit-v1.0.0`）会触发 `.github/workflows/publish-sdk.yml`，自动完成 GPG 签名、bundle 校验并发布 `com.akinachan:mipayhcekit` 到 Maven Central。
