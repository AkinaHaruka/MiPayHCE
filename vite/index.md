---
layout: home

hero:
  name: MiPay HCE
  text: 小米 MiPay HCE 卡面注入与扩展平台
  tagline: 基于 libxposed API 102 与 Material 3 构建，扫描手机内 HCE 服务并注入双击电源键选卡页面，动态接管 NFCC 路由与 UID。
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
    details: 自动扫描设备内全部 HostApduService，解析 description、category、requireDeviceUnlock 与 AID 列表，支持扩展服务置顶与实时搜索。
  - title: 扩展 HCE 平台协议 (v1)
    details: 允许第三方 HCE 应用通过 ContentProvider 运行时动态提供多张卡片、content:// 卡面图、单卡 UID、生物识别要求与切卡回调。
  - title: 自定义卡面与 UID
    details: 支持从相册裁剪 1012×638 卡面或使用渐变主题色，并可通过底层 NCI 控制配置 4 / 7 / 10 字节十六进制 UID。
  - title: NFCC 硬件路由动态接管
    details: 选中注入卡时临时切换易失性 RAM 路由表至 HOST 并转发 APDU，切回真卡、退出页面或超时后自动恢复 eSE 路由。
  - title: 原生指纹验证门禁
    details: 复用小米原生指纹验证，支持 requireDeviceUnlock 服务锁屏验密与按服务强制启用指纹验证。
  - title: 无条件 APDU 转发
    details: 突破 Android HCE 必须先发 SELECT AID 才能路由的限制，选中卡期间直接转发全部 ISO-DEP APDU，兼容不使用 AID 选择的智能卡系统。
---
