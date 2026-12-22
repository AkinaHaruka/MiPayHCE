# 快速开始

MiPay HCE 是一个基于 **libxposed API 102** 和 **Material 3** 构建的 LSPosed 模块，把手机里的 Android HCE（`HostApduService`）服务注入小米 MiPay 双击电源键选卡页（`com.miui.tsmclient`）。

## 环境要求

- 小米 HyperOS / MIUI 设备（含 `com.miui.tsmclient` 与 `com.android.nfc`）
- Android 10+（API 29+）
- 支持 **libxposed API 102** 的 LSPosed 框架

## 安装与启用

1. 从 [GitHub Releases](https://github.com/AkinaHaruka/MiPayHCE/releases) 或 [Xposed Modules Repo](https://github.com/Xposed-Modules-Repo/com.akinachan.mipayhce) 安装 APK（自行编译见[技术说明与构建](/dev/technical-notes)）。
2. 在 LSPosed 中启用 **MiPay HCE**，勾选作用域：
   - `com.miui.tsmclient`
   - `com.android.nfc`
3. 重启作用域进程（或重启手机）。

## 添加 HCE 卡面

打开 **MiPay HCE** → **HCE 服务扫描**：

### 标准添加

适用于所有标准 `HostApduService` 应用：

1. 找到目标服务，点击 **添加到 MiPay**。
2. 设置卡片名称，选择图片（自动裁剪为 `1012×638` JPEG）或渐变主题色。
3. 如需覆盖 UID，在 **已添加卡面** 页面配置 4 / 7 / 10 字节十六进制 UID（留空则使用 Android 随机 UID）。

### 扩展模式添加

标注 **扩展 · v1** 的服务支持 **标准添加** 或 **添加 (扩展能力)**：

- 扩展服务显示在 **已添加卡面** 的「扩展 HCE 服务」分区，支持动态卡片预览、手动刷新、启停与移除。
- 版本不兼容或接口不可用时，列表显示红色 **Unsupported** 并置灰禁用扩展添加按钮。

## 使用与设置

- 双击电源键打开 MiPay，切到对应 HCE 卡面即可刷卡（卡包为空也能显示）。
- 切回真卡、展开卡包、退出页面或超过 65 秒超时后自动恢复 eSE 路由。
- 在 **设置** 页可开启锁屏指纹验证（针对 `requireDeviceUnlock="true"` 服务）、指定必须验证指纹的服务（支持标准与扩展服务），以及查看模块支持的 Extend 协议版本范围。
