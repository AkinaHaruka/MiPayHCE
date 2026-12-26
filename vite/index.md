---
layout: home

hero:
  name: MiPay HCE
  text: 小米 MiPay HCE 卡面注入与扩展平台
  tagline: 基于 libxposed API 102 与 Material 3，把手机里的 HCE 服务注入小米 MiPay 双击选卡页、默认卡与智能选卡，并动态接管 NFCC 路由和 UID。
  actions:
    - theme: brand
      text: 用户手册
      link: /user/getting-started
    - theme: alt
      text: 开发者手册
      link: /dev/overview
    - theme: alt
      text: GitHub Releases
      link: https://github.com/AkinaHaruka/MiPayHCE/releases

features:
  - title: HCE 服务扫描
    details: 扫描设备里全部 HostApduService，解析 description、category、requireDeviceUnlock 和 AID 列表，置顶扩展服务并支持实时搜索。
  - title: 扩展协议 (v2) 与 MiPayHCEKit (v1)
    details: 扩展协议让 HCE 应用通过 ContentProvider 提供多卡、卡面图、UID / ATS 与生物识别；MiPayHCEKit SDK 通过双向 AIDL 让第三方模块监听 APDU 并调用原生余额、充值按钮与交易结果界面。
  - title: 自定义卡面与 UID
    details: 可从相册裁剪 1012×638 卡面或选择渐变主题色，并通过底层 NCI 控制配置 4 / 7 / 10 字节十六进制 UID。
  - title: 默认卡与智能选卡
    details: 注入卡片可直接设为 MiPay 默认卡，或接入智能选卡、定时切卡与地理围栏，支持息屏与锁屏贴卡刷卡并拉起原生通知或灵动岛提示。
  - title: 双槽位 NFCC 路由
    details: 分离常驻默认卡与 65 秒临时选卡槽位，退出选卡页、切回真卡或超时后自动回退默认 HCE 卡或恢复 eSE 路由。
  - title: 原生指纹验证与安全隔离
    details: 复用小米原生指纹弹窗并支持按服务强制验密；虚拟卡仅以只读方式注入列表，不写入 MiPay 数据库、云端或 eSE。
---
