# MiPay HCE

[![Build](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml)
[![Release](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml)

[English](README.md) | 简体中文

小米 MiPay 双击电源键选卡页默认只显示 eSE 卡片，且将 NFC 路由锁定在 eSE，导致普通 Android HCE 应用无法直接在选卡页切换使用。**MiPay HCE** 是一个基于 libxposed API 102 的 LSPosed 模块，用来把手机里的 HCE 服务接入 MiPay。

## 功能

- **注入 HCE 到 MiPay**：扫描已安装的 `HostApduService` 应用，自定义卡面后加入双击电源键选卡页（真实卡包为空也能显示）。
- **动态路由与 APDU 转发**：选中注入卡时临时将 NFC 路由切到 Host 并转发 APDU 给目标服务，切走或退出后自动恢复 eSE 路由；仅修改易失性 RAM 路由表，不影响硬件与 eSE 数据。
- **自定义 UID 与指纹验证**：支持按卡覆盖 4/7/10 字节 UID（默认使用 Android 随机 UID），并可复用 MiPay 原生指纹验证。
- **扩展 HCE 平台**：支持第三方 HCE 应用动态提供多张卡片、卡面、UID、验证要求与切卡回调。接入文档见 [扩展协议文档](https://mipayhce.akinachan.com/dev/enhance-protocol)（完整文档站：[mipayhce.akinachan.com](https://mipayhce.akinachan.com/)）。

> 注：仅适用于 ISO 14443-4（ISO-DEP / APDU）HCE 服务，不支持 MIFARE Classic 模拟。

## 环境要求

- 小米 HyperOS / MIUI 设备（含 `com.miui.tsmclient` 与 `com.android.nfc`）
- Android 10+（API 29+）
- 支持 **libxposed API 102** 的 LSPosed 框架

## 使用方法

1. 从 [Releases](https://github.com/AkinaHaruka/MiPayHCE/releases) 或 [Xposed Modules Repo](https://github.com/Xposed-Modules-Repo/com.akinachan.mipayhce) 安装 APK。
2. 在 LSPosed 中启用 **MiPay HCE**，勾选作用域 `com.miui.tsmclient` 和 `com.android.nfc`。
3. 重启作用域进程（或重启手机）。
4. 打开 **MiPay HCE** → **HCE 服务扫描**，选择目标服务并添加（支持扩展能力的服务可选 **标准添加** 或 **添加 (扩展能力)**）。
5. 双击电源键打开 MiPay，切到对应 HCE 卡面即可刷卡。

## 构建

```bash
git clone https://github.com/AkinaHaruka/MiPayHCE.git
cd MiPayHCE
./gradlew :app:assembleDebug
```
