# MiPay HCE

[![Build](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml)
[![Release](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml)

[English](README.md) | 简体中文

基于 **libxposed API 102** 和 **Google Material 3 (Jetpack Compose)** 构建的 LSPosed 模块。支持扫描手机中所有支持 HCE（`HostApduService`）的应用，将其注入小米 MiPay 双击电源键选卡页面（`com.miui.tsmclient`）；选中注入卡时动态接管 NFCC 硬件路由与 UID（`LA_NFCID1`），并将 APDU 转发至对应 HCE 服务。

同时，MiPayHCE 提供 **扩展 HCE 平台协议（Protocol v1）**，允许第三方 HCE 应用在运行时动态提供多张卡片、`content://` 卡面图片、单卡 UID、生物识别要求以及切卡回调。

## 功能特性

- **HCE 服务扫描**：通过 `android.nfc.cardemulation.action.HOST_APDU_SERVICE` 扫描设备内全部 HCE 服务，解析 XML 中的 `description`、`category`、`requireDeviceUnlock` 与 AID 列表，自动将支持扩展能力的服务置顶展示，并支持实时搜索过滤。
- **扩展 HCE 服务平台（Protocol v1）**：
  - 自动识别声明 `<meta-data android:name="com.akinachan.mipayhce.enhance_host_apdu_service" ... />` 的 HCE 服务，在列表中标注 **扩展 · vX**；若目标服务协议版本不在模块支持范围内或接口不可用，则标注红色 **Unsupported** 并置灰禁用扩展添加按钮。
  - 在扫描列表中同时提供 **标准添加** 与 **添加 (扩展能力)** 两个选项，由用户按需选择。
  - 运行时通过 `ContentResolver.call()`（`get_protocol_version`、`get_cards`）动态发现卡片，支持读取 `content://` 卡面图、应用单卡 UID（留空则按 Android 规范使用随机 UID）、按卡片要求触发生物识别验证，并在切卡时发送 `on_card_selected`（及可选的 `on_card_deselected`）回调。
- **自定义卡面**：标准添加模式下支持从相册选择图片（自动居中裁剪为 `1012×638` JPEG）或选择 Material 3 渐变主题色，提供 `1.586:1` 实时预览。
- **自定义 UID 配置**：支持通过底层 NCI 控制（`mipayhce_nci`）为卡片配置并切换 4 / 7 / 10 字节十六进制 UID（`LA_NFCID1`）；默认不覆盖时显式重置为 Android 随机 UID。
- **MiPay 选卡页注入**：将手动添加与扩展服务动态发现的卡片注入 `com.miui.tsmclient` 双击电源键页面（`DoubleClickActivity` / `SwipingCardList` / `SlideView`）；即使真实 MiPay 卡包为空也可正常显示。
- **NFCC 硬件路由动态接管与恢复**：选中注入卡时临时将 NFCC 的 `defaultRoute`、`defaultIsoDepRoute` 和目标 AID 表项切换至 HOST（`0x00`、`powerState = 0x11` 亮屏解锁 + 锁屏）；切回真卡、展开卡包、退出页面或超过 65 秒超时后自动恢复 eSE 路由。
- **底层 APDU 转发**：在接管期间拦截 `HostEmulationManager.onHostEmulationData(byte[])`，通过 `Messenger` 转发至目标 `HostApduService`，并由 `NfcService.sendData(byte[])` 回传响应；未选中注入卡时直接放行，零干扰。
- **原生指纹验证门禁**：内置 **设置** 页面，包含：
  - 对标记为 `requireDeviceUnlock="true"` 的 HCE 服务在锁屏使用时复用小米原生指纹验证。
  - **指定必须验证指纹的 HCE 服务**（同时支持标准卡片与扩展服务）。
  - 展示模块当前支持的 **Extend 扩展协议版本范围**（当前为 `v1`，最小 `1`，最大 `1`）。
- **Material 3 与多语言**：支持 Android 12+ 动态取色、浅色/深色主题，以及简体中文 / 英文 XML 字符串资源。

## 环境要求

- 小米 HyperOS / MIUI 设备，包含：
  - 智能卡 / TSM 服务（`com.miui.tsmclient`）
  - NFC 服务（`com.android.nfc`）
- Android 10+（API 29+）
- 支持 **libxposed API 102** 的 LSPosed 框架

## 使用说明

1. 前往 [Releases](https://github.com/AkinaHaruka/MiPayHCE/releases) 或 [Xposed Modules Repo](https://github.com/Xposed-Modules-Repo/com.akinachan.mipayhce) 下载安装 APK（或自行编译）。
2. 在 LSPosed 管理器中启用 **MiPay HCE**，确认勾选作用域：
   - `com.miui.tsmclient`
   - `com.android.nfc`
3. 重启作用域进程（或重启手机）。
4. 打开 **MiPay HCE**，切换到 **HCE 服务扫描**：
   - 对于标准 HCE 服务，点击 **添加到 MiPay** 设置卡面名称/图片（可在 **已添加卡面** 页面管理自定义 UID）。
   - 对于标注 **扩展 · v1** 的服务，可自由选择 **标准添加** 或 **添加 (扩展能力)**。扩展服务会显示在 **已添加卡面** 的「扩展 HCE 服务」分区下，支持卡片预览、手动刷新、启用/停用开关与移除。
5. 双击电源键打开 MiPay 选卡页面，切换到你添加的 HCE 卡面即可刷卡。

## 扩展 HCE 平台协议（Protocol v1）

第三方 `HostApduService` 应用只需在 `<service>` 中额外声明以下 `<meta-data>`，并导出对应的 `ContentProvider` 即可接入扩展能力：

```xml
<meta-data
    android:name="com.akinachan.mipayhce.enhance_host_apdu_service"
    android:value="com.example.app.mipayhce.enhance" />
```

目标 `ContentProvider` 需通过 `ContentResolver.call()` 实现三个必选接口（另有一个可选回调）：

| 方法名 | 必选 | 说明 |
| :--- | :---: | :--- |
| `get_protocol_version` | 是 | 返回 `protocol_version`（`Int`），模块会按 `EXTEND_PROTOCOL_MIN_VERSION..EXTEND_PROTOCOL_MAX_VERSION`（当前 `1..1`）校验兼容性。 |
| `get_cards` | 是 | 返回 `cards`（`ArrayList<Bundle>`），包含 `card_id`、`card_name`、`card_uid`（可为空，为空时使用随机 UID）、`cover_uri`（`content://` 图片地址）、`auth_requirement`（`0` = 无，`1` = 需要生物识别）及可选的 `accent_color`。AID 直接复用服务 `@xml/apduservice` 的静态声明。 |
| `on_card_selected` | 是 | 通过回调通知目标 HCE 服务当前在 MiPay 中切到了哪张 `card_id`。 |
| `on_card_deselected` | 否 | 可选回调，在切走卡片或关闭 MiPay 选卡页时通知目标服务。 |

> 完整协议规范、`openFile()` 卡面读取要求及可直接参考的 Kotlin 示例代码请参阅：
> - 简体中文：[docs/ENHANCE_PROTOCOL_ZH.md](docs/ENHANCE_PROTOCOL_ZH.md)
> - English：[docs/ENHANCE_PROTOCOL.md](docs/ENHANCE_PROTOCOL.md)

## 技术说明与安全性

- **对 NFCC / eSE 硬件无害**：路由修改仅作用于 NFCC 控制器的易失性 **RAM** 监听模式路由表，调用序列与小米官方 `MiNfcAdapterService.setSeRouting()` 完全一致，不写固件、不擦写 Flash、不触碰 eSE 内已有卡片数据。
- **不修改系统持久化设置**：跳过 `setDefaultWallet()`，不改写系统默认钱包配置。即使发生异常，开关一次手机 NFC 即可完整恢复原生 eSE 路由。
- **能力边界**：仅适用于 **ISO 14443-4 (ISO-DEP / APDU)** 协议的 HCE 服务；MIFARE Classic 扇区/UID 模拟不在 Android HCE 支持范围内。
- **扩展服务查询策略**：打开 MiPay 时仅遍历**已添加且启用**的扩展服务（带 `1500 ms` 防抖与单次 `1500 ms` 超时保护；调用异常或超时时保留该服务上一次的缓存卡片）。
- **版本适配说明**：相关 Hook 基于 `Smart cards 26.09.21.3.f` 与 `Nfc Service 15` 反编译确认；不同 HyperOS/MIUI 版本的混淆类/方法名可能存在差异。

## 本地构建

需要 JDK 17+（CI 使用 JDK 21）、Android SDK（`compileSdk 37`、`build-tools 36.0.0`）以及用于编译 `mipayhce_nci` 原生库的 NDK（`27.2.12479018`）。

模块支持的 Extend 扩展协议版本范围在 `app/build.gradle.kts` 中配置：

```kotlin
buildConfigField("int", "EXTEND_PROTOCOL_MIN_VERSION", "1")
buildConfigField("int", "EXTEND_PROTOCOL_MAX_VERSION", "1")
```

```bash
git clone https://github.com/AkinaHaruka/MiPayHCE.git
cd MiPayHCE
./gradlew :app:assembleDebug
```

产物路径：`app/build/outputs/apk/debug/app-debug.apk`
