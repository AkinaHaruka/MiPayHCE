---
layout: home

hero:
  name: MiPay HCE
  text: 小米 MiPay HCE 卡面注入与扩展平台
  tagline: 基于 libxposed API 102 与 Material 3，把手机里的 HCE 服务注入双击电源键选卡页，并在刷卡时接管 NFCC 路由和 UID。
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
  - title: 扩展 HCE 平台协议 (v2)
    details: 第三方 HCE 应用通过 ContentProvider 在运行时提供多张卡片、content:// 卡面图、单卡 UID / ATS、生物识别要求和切卡回调。
  - title: 自定义卡面与 UID
    details: 可从相册裁剪 1012×638 卡面或选择渐变主题色，并通过底层 NCI 控制配置 4 / 7 / 10 字节十六进制 UID。
  - title: NFCC 硬件路由接管
    details: 选中注入卡时临时把易失性 RAM 路由表切到 HOST 并转发 APDU，切回真卡、退出页面或超时后恢复 eSE 路由。
  - title: 原生指纹验证
    details: 复用小米原生指纹弹窗，支持 requireDeviceUnlock 服务锁屏验密和按服务强制要求指纹。
  - title: 无条件 APDU 转发
    details: 选中卡片期间直接转发全部 ISO-DEP APDU，不要求读卡器先发 SELECT AID，兼容不使用 AID 选择的智能卡系统。
---
