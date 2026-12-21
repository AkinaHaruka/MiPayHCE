# MiPay HCE

[![Build](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml)
[![Release](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml)

[English](README.md) | 简体中文

基于 **libxposed API 102** 和 **Google Material 3 (Jetpack Compose)** 构建的 LSPosed 模块。支持扫描手机中所有支持 HCE（`HostApduService`）的应用，自定义卡面并注入小米 MiPay 双击电源键选卡页面（`com.miui.tsmclient`）；选中注入卡时动态接管 NFCC 硬件路由，将 APDU 转发至对应 HCE 服务。

## 功能特性

- **HCE 服务扫描**：通过 `android.nfc.cardemulation.action.HOST_APDU_SERVICE` 扫描设备内全部 HCE 服务，解析 XML 中的 `description`、`category`、`requireDeviceUnlock` 与 AID 列表，支持实时搜索过滤。
- **自定义卡面**：支持从相册选择图片（自动居中裁剪为 `1012×638` JPEG）或选择 Material 3 渐变主题色，提供 `1.586:1` 实时预览。
- **MiPay 选卡页注入**：将已启用的卡片注入 `com.miui.tsmclient` 双击电源键页面（`DoubleClickActivity` / `SwipingCardList` / `SlideView`）；即使真实 MiPay 卡包为空也可正常显示。
- **NFCC 硬件路由动态接管与恢复**：选中注入卡时临时将 NFCC 的 `defaultRoute`、`defaultIsoDepRoute` 和目标 AID 表项切换至 HOST（`0x00`、`powerState = 0x11` 亮屏解锁 + 锁屏）；切回真卡、展开卡包、退出页面或超过 65 秒超时后自动恢复 eSE 路由。
- **底层 APDU 转发**：在接管期间拦截 `HostEmulationManager.onHostEmulationData(byte[])`，通过 `Messenger` 转发至目标 `HostApduService`，并由 `NfcService.sendData(byte[])` 回传响应；未选中注入卡时直接放行，零干扰。
- **原生锁屏指纹验证**：内置 **设置** 页面，默认启用对标记为 `requireDeviceUnlock="true"` 的 HCE 服务在锁屏使用时复用小米 `com.miui.tsmclient` 原生指纹验证界面与动效。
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
4. 打开 **MiPay HCE**，切换到 **HCE 服务扫描**，选择目标服务并设置卡面名称/图片，点击 **添加到 MiPay**。
5. 双击电源键打开 MiPay 选卡页面，切换到你添加的 HCE 卡面即可刷卡。

## 技术说明与安全性

- **对 NFCC / eSE 硬件无害**：路由修改仅作用于 NFCC 控制器的易失性 **RAM** 监听模式路由表，调用序列与小米官方 `MiNfcAdapterService.setSeRouting()` 完全一致，不写固件、不擦写 Flash、不触碰 eSE 内已有卡片数据。
- **不修改系统持久化设置**：跳过 `setDefaultWallet()`，不改写系统默认钱包配置。即使发生异常，开关一次手机 NFC 即可完整恢复原生 eSE 路由。
- **能力边界**：仅适用于 **ISO 14443-4 (ISO-DEP / APDU)** 协议的 HCE 服务；MIFARE Classic 扇区/UID 模拟不在 Android HCE 支持范围内。
- **版本适配说明**：相关 Hook 基于 `Smart cards 26.09.21.3.f` 与 `Nfc Service 15` 反编译确认；不同 HyperOS/MIUI 版本的混淆类/方法名可能存在差异。

## 本地构建

需要 JDK 17+（CI 使用 JDK 21）和 Android SDK（`compileSdk 37`、`build-tools 36.0.0`）。

```bash
git clone https://github.com/AkinaHaruka/MiPayHCE.git
cd MiPayHCE
./gradlew :app:assembleDebug
```

产物路径：`app/build/outputs/apk/debug/app-debug.apk`
