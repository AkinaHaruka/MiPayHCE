# Hook 参考

适用目标进程：`com.miui.tsmclient`（小米智能卡/TSM）、`com.android.nfc` / `com.google.android.nfc`  
API 框架：libxposed API 102

## 跨进程架构

```text
MiPayHCE App (RemotePreferences / 封面文件)
  │
  ▼
com.miui.tsmclient
  ├── TsmCardStore + TsmSyntheticCardFactory
  ├── TsmCardManagerHook (CardInfoManager / CardInfo)
  ├── TsmDaemonHook (InternalDaemonService / NfcEventMonitorService) ── persistent=true ──┐
  ├── TsmQuickSwipeHook (SlideView / Preference / k7.n0 / DoubleClickActivity) ── persistent=false ──┤
  └── TsmActivationNotifier ◄──────────────────────────────────────────────────────────────────────┘
        │
        │ ACTION_SET_ACTIVE_HCE
        ▼
com.android.nfc / com.google.android.nfc
  ├── NfcTargetStateManager (双槽位: default / transient)
  ├── NfcRoutingController (HOST 路由 + Native NCI)
  ├── NfcServiceHook (NfcService / AidRoutingManager / HostEmulationManager)
  │     │
  │     ├── RF_ON (仅默认卡模式) ──► TsmDaemonHook / NfcEventMonitorService
  │     └── APDU
  ▼
HceApduForwarder ◄──► 目标 HostApduService
```

## `com.miui.tsmclient` Hook 清单

### 卡片管理与安全防线

对应文件：`app/src/main/java/com/akinachan/mipayhce/xposed/tsm/hook/TsmCardManagerHook.kt`

| 目标类 | 方法签名 | 拦截行为 | 用途 |
| :--- | :--- | :--- | :--- |
| `com.miui.tsmclient.entity.CardInfoManager` | `hasCard()` | 存在启用的标准或增强 HCE 卡时直接返回 `true` | 无实体 eSE 卡时仍可进入刷卡功能 |
| `com.miui.tsmclient.entity.CardInfoManager` | `getAll(CacheLauncher)` | 在原返回副本末尾按 `mAid` 去重追加虚拟 `MifareCardInfo`，不修改 `mList` | 单点只读注入，覆盖默认卡设置页、智能选卡页、地理围栏与双击刷卡页 |
| `com.miui.tsmclient.entity.CardInfo` | `getAids()` | `mAid` 为合成 AID（`MIPAY_HCE:` 前缀）时返回真实 AID 列表（大写、去除 `*`/`#` 后缀并去重） | 供小米智能选卡引擎 `i5.h` 的 `matchAid()` 匹配读卡器特征 |
| `com.miui.tsmclient.entity.CardInfoManager$Editor` | `put(CardInfo)` | 若参数 `mAid` 为合成 AID，跳过 `proceed()` 直接返回 `this` | 防止 `convert()` 等路径将虚拟卡写入 `mList` 或落盘 |
| `com.miui.tsmclient.entity.CardInfoManager$Editor` | `put(List)` | 过滤掉合成 AID 卡片；过滤后为空时直接返回 `this` | 阻止批量写盘污染本地数据库 |
| `com.miui.tsmclient.entity.CardInfoManager` | `put(CardInfo)` / `put(List)` | 与 `Editor.put` 相同的合成 AID 过滤逻辑（为空时返回 `null`） | 拦截直接调用管理器的写入口 |
| `com.miui.tsmclient.entity.CardInfoManager` | `updateCards(CardInfo, Bundle)`、`updateCards(CardInfo)`、`update(CardInfo, Bundle)`、`deleteCard(CardInfo, Bundle)`、`processCard(CardInfo)`、`issue(CardInfo, Bundle)`、`transferOut(CardInfo, Bundle)`、`returnCard(CardInfo, Bundle)` | 首个 `CardInfo` 参数为合成 AID 时短路返回 `com.miui.tsmclient.model.h(-2, [])` | 阻断虚拟卡触发 eSE `IScTerminal` 访问或小米云端同步、删卡接口 |

虚拟卡由 `xposed/tsm/store/TsmSyntheticCardFactory.kt` 构造：`mCardType = "MIFARE_ENTRANCE"`、`mCardGroupId = 3`、`mMifareCardType = 7`（`CARD_TYPE_ONLINE_CPU`，满足 `isMiFareCard() == true` 且 `isM1Card() == false`，同时避开 `convert()` 中的车钥匙转换）、`mApplyStatus = "ISSUED"`、`mHasIssue = true`、`mTechType = 7`、`mCardArt = syntheticAid`，并关闭 `isSupportBackup`、`isBackedUp`、`isDeletable`、`isSupportDownload`、`isSupportQueryTransRecord`、`isSupportRecharge`、`isCustomizable`、`mIsSupportPersonalArt` 标志位。

### 后台守护与 `RF_ON` 联动

对应文件：`app/src/main/java/com/akinachan/mipayhce/xposed/tsm/hook/TsmDaemonHook.kt`

| 目标类 | 方法签名 | 拦截行为 | 用途 |
| :--- | :--- | :--- | :--- |
| `com.miui.tsmclient.service.InternalDaemonService$b` | `e4(CardInfo, long, boolean)` | 目标为合成 AID 时拦截 eSE 激活，发送 `persistent=true` 广播并写入 `ActivateRecord`，返回 `true`；目标为真实 eSE 卡时先调用 `deactivateDefault()` 再放行 | 接管默认卡、自定义时间段切卡与地理围栏切卡 |
| `com.miui.tsmclient.service.InternalDaemonService$b` | `h3(Intent)` | `card_info` 为合成 AID 时，若旧 `ActivateRecord` 为真实 eSE 卡则先调用 `k4(ctx, false)` 停用 eSE，再常驻激活 HCE 并更新 `ActivateRecord`；否则先清除常驻 HCE 再放行 | 接管 AIDL `CARD_ACTIVATE` 请求 |
| `com.miui.tsmclient.service.InternalDaemonService$b` | `A3(Intent)` | 原方法返回后检查 `ActivateRecord`：若为合成 AID 且本次 `A3` 内 `e4` 未激活同一 AID，则重新广播常驻 HCE；否则调用 `deactivateDefault()` | 解决开关 NFC 或重启后 `A3` 跳过 `e4` 导致默认 HCE 路由丢失的问题 |
| `com.miui.tsmclient.service.InternalDaemonService$b` | `k4(Context, boolean)` | 当前 `ActivateRecord` 为合成 AID 时清除常驻 HCE 与 `ActivateRecord`，返回 `true` | 拦截停用当前卡时的 eSE 操作 |
| `com.miui.tsmclient.service.InternalDaemonService$b` | `j4(Context, String)` | 指定 AID 为合成 AID 时清除常驻 HCE（若与 `ActivateRecord` 一致则一并清空），返回 `true` | 拦截按 AID 停用时的 eSE 操作 |
| `com.miui.tsmclient.service.NfcEventMonitorService` | `q()` | 存在启用的标准或增强 HCE 卡时返回 `true` | 无实体 eSE 卡的设备也能响应 `RF_ON` 拉起刷卡页或灵动岛通知 |

`InternalDaemonService$b` 中的 `Context` `WeakReference` 字段在反编译输出中被重命名为 `f12145a`，真机上为混淆名 `a`。实现按 `a`、`f12145a`、`WeakReference` 类型顺序动态解析。

### 刷卡界面、设置页图标与指纹门控

对应文件：`app/src/main/java/com/akinachan/mipayhce/xposed/tsm/hook/TsmQuickSwipeHook.kt`

| 目标类 | 方法签名 | 拦截行为 | 用途 |
| :--- | :--- | :--- | :--- |
| `com.miui.tsmclient.ui.widget.SlideView` | `*(CardInfo)`（单参数 `CardInfo` 方法） | 命中合成 AID 时使用 `TsmSlideViewRenderer` 渲染自定义卡面 | 双击选卡页面展示自定义卡面 |
| `com.miui.tsmclient.ui.widget.ServerIconRadioButtonPreference` | `f1(String, int)` | 参数 0 为合成 AID 时通过 `C0(Drawable)` 或 `setIcon(Drawable)` 设置圆角缩略卡面 | 默认卡设置页显示自定义卡面 |
| `com.miui.tsmclient.ui.widget.ExtendTextPreference` | `f1(String, int)` | 同上 | 智能选卡设置页显示自定义卡面 |
| `com.miui.tsmclient.util.f3` | `c(Context, String, f3$c)` | 参数 1 为合成 AID 时生成圆角卡面 `Icon` 并回调 `f3$c.c(Icon)` | Simple Swipe 与灵动岛通知显示自定义卡面，替代 Glide URL 拉取 |
| `com.miui.tsmclient.util.f3` | `n(Context, CardInfo)` | `mAid` 为合成 AID 时直接跳过 | 阻止 Glide 预加载把合成 AID 当作 URL 请求 |
| `k7.n0` | `E7()` | 命中合成 AID 时根据设置计算 `needFp`，同步写入 `mIsSecure` 与 `mFingerAuthFlag`（`needFp ? 0 : 1`）并返回 `needFp` | 复用原生 MiPay 锁屏指纹验证逻辑，保持 `MifareCardInfo.isSecure()` 一致 |
| `k7.n0` | `Z6(CardInfo)`（回退匹配 `private void *(CardInfo)`） | 命中合成 AID 时发送 `persistent=false` 临时激活广播并 post `ContactLessPayEvent.ENABLE_PAY`；非合成卡时清除临时槽位再放行 | 双击选卡页面切换临时 HCE 卡 |
| `com.miui.tsmclient.ui.quick.CardStackAdapter` | `onCardsPoppedUp()` | 调用 `notifier.deactivate(ctx)`（`persistent=false`） | 卡片收起时清理临时槽位（有默认 HCE 卡则回退） |
| `com.miui.tsmclient.ui.quick.DoubleClickActivity` | `onPause()` / `onDestroy()` | 调用 `notifier.deactivate(activity)`（`persistent=false`） | 退出双击刷卡页时清理临时槽位（有默认 HCE 卡则回退） |

## `com.android.nfc` / `com.google.android.nfc` Hook 清单

对应文件：`app/src/main/java/com/akinachan/mipayhce/xposed/nfc/NfcServiceHook.kt`

| 目标类 | 方法签名 | 拦截行为 | 用途 |
| :--- | :--- | :--- | :--- |
| `com.android.nfc.NfcService` | 所有构造函数 | 捕获 `NfcService` 实例与 `Context`，注册 `ACTION_SET_ACTIVE_HCE` 广播接收器 | 建立控制入口并解析 `sendData`、`commitRouting`、`applyRouting_ext` 等方法句柄 |
| `com.android.nfc.NfcService` | `getDefaultSeSetting()` | 存在有效 HCE 目标且不在 `getSeRouting()` 旁路栈内时返回 `ROUTE_HOST (0)` | 将内部默认路由判定切到 Host (DH) |
| `com.android.nfc.NfcService$*` | `getSeRouting()` | 通过 `ThreadLocal<Boolean>` 开启 `bypassDefaultSeSpoof` 后放行原方法 | 让小米钱包等外部调用方读取真实的默认钱包设置 |
| `com.android.nfc.NfcService` | `GetDefaultRouteEntry()` | 存在有效 HCE 目标时返回 `HOST_DEFAULT_ROUTE_ENTRY (0x0039)` | 默认路由指向 Host，电源位覆盖亮屏/息屏与锁屏/解锁（`0x39`） |
| `com.android.nfc.NfcService` | `getConfiguredDefaultRouteEntry()` | 存在有效 HCE 目标时返回 `HOST_DEFAULT_ROUTE_ENTRY (0x0039)` | 防止 `computeAndSetRoutingParameters()` 写回 eSE |
| `com.android.nfc.NfcService` | `computeAndSetRoutingParameters()` | 存在有效 HCE 目标时改为调用 `applyHostProtocolAndTechRouting()` 并跳过原方法 | 将 Protocol ISO-DEP（`2, 1`）与 Tech A/B/F（`1, 7`）路由到 `HOST (0)`，电源位 `0x39`（NCI 1.0 下同时设置 `2, 32` 与 `2, 4`） |
| `com.android.nfc.NfcService` | `computeDiscoveryParameters(int)` | `screenState >= 2`、存在有效 HCE 目标且非 ReaderMode 时置 `mEnableHostRouting = true` | 息屏或锁屏状态下保持 Host 路由并接收 APDU |
| `com.android.nfc.cardemulation.AidRoutingManager` | `configureRouting(HashMap, boolean)` | 存在有效 HCE 目标时仅保留 `isOnHost == true` 项并强制设 `route = 0, power = 0x39`，追加目标 HCE 服务的真实 AID（精确、`*` 前缀、`#` 子集），以 `force = true` 放行 | 确保目标 HCE 服务的 AID 路由到 Host 且不被 eSE 抢占 |
| `com.android.nfc.cardemulation.HostEmulationManager` | `onHostEmulationActivated()` | 存在有效 HCE 目标时置 `sessionIntercepted = true` 并预绑定目标服务；若处于纯默认卡模式（`defaultTarget != null && transientTarget == null`），带 2 秒防抖向 `com.miui.tsmclient` 发送 `com.miui.nfc.action.RF_ON` | 预热绑定，在选卡页外刷卡时触发小米原生前台或灵动岛响应 |
| `com.android.nfc.cardemulation.HostEmulationManager` | `onHostEmulationData(byte[])` | 存在有效 HCE 目标时调用 `HceApduForwarder.forwardApdu(apdu)` 并返回 `null` | 将读卡器 APDU 转发至目标 `HostApduService`，响应通过 `NfcService.sendData(byte[])` 回传 |
| `com.android.nfc.cardemulation.HostEmulationManager` | `onHostEmulationDeactivated()` | 若 `sessionIntercepted == true`，通知 `forwarder.onDeactivated()`（`MSG_DEACTIVATED` / `DEACTIVATION_LINK_LOSS`）并复位标志 | 保持标准 `HostApduService` 生命周期一致 |

## Native / NCI 底层参数控制

- JNI 入口：`com.akinachan.mipayhce.xposed.nfc.NciNativeBridge`。因为 `app/src/main/native/jni/nci_jni_bridge.cpp` 使用静态 JNI 符号名，该类固定保留在 `xposed.nfc` 包下。
- 符号解析：`app/src/main/native/nci/nci_symbol_resolver.cpp` 通过 `dl_iterate_phdr` 遍历内存中 `PT_DYNAMIC` 的 `DT_GNU_HASH` / `DT_HASH`（要求 `st_shndx != SHN_UNDEF`）定位 `NFA_SetConfig`，兼容 `NQNfcNci-v1.apk` 内非零偏移 `mmap` 加载的 `.so`。
- 更新时机：`NfcRoutingController.reapplyNfccRouting()` 在 `isActivate` 时先发送 `MSG_TECH_AUTO_RECOVERY (1001)`，完成 `commitRouting()` 后暂停 discovery（`applyRouting_ext(false)`），写入 NCI 参数，等待 30ms 再恢复 discovery（`applyRouting_ext(true)`）。

| 参数名 | NCI PMID | 用途与恢复策略 |
| :--- | :--- | :--- |
| `LA_NFCID1` | `0x33` | 自定义 4/7/10 字节 UID；使用默认 UID 或恢复 eSE 时显式传入 `len=0` 复位为随机 UID |
| `LI_A_RATS_TB1` | `0x58` | 自定义 ATS 的 TB1；恢复默认值 `0x41` |
| `LA_HIST_BY` | `0x59` | 自定义 ATS Historical Bytes（最多 15 字节）；恢复时清空 |
| `LI_A_RATS_TC1` | `0x5C` | 自定义 ATS 的 TC1；恢复默认值 `0x00` |

## 双槽位状态机

对应文件：`app/src/main/java/com/akinachan/mipayhce/xposed/nfc/state/NfcTargetStateManager.kt`

| 接收广播 | `transientTarget` 状态 | 行为 |
| :--- | :--- | :--- |
| `active=true, persistent=true` | 为空 | 更新 `defaultTarget`；若当前已劫持且路由配置与目标一致则跳过 NFCC 重置，否则应用常驻路由 |
| `active=true, persistent=true` | 非空 | 仅更新 `defaultTarget`，不打断当前双击选卡临时会话 |
| `active=false, persistent=true` | 为空 | 清空 `defaultTarget` 并恢复 eSE 路由 |
| `active=false, persistent=true` | 非空 | 仅清空 `defaultTarget`，保持当前临时会话 |
| `active=true, persistent=false` | 任意 | 更新 `transientTarget` 并重置 65s TTL；若与当前路由配置一致则跳过 NFCC 重置 |
| `active=false, persistent=false`（或 TTL 到期） | 任意 | 清空 `transientTarget`；若存在 `defaultTarget` 且配置不同则切回默认卡，配置相同则保持当前路由不重置；无 `defaultTarget` 时恢复 eSE |

## `xposed/` 目录结构

```text
app/src/main/java/com/akinachan/mipayhce/xposed/
├── MiPayHceModule.kt                  # libxposed 入口，按进程分派 TSM / NFC Hook
├── common/
│   └── ReflectUtils.kt                # 反射读写字段与 JSON 工具
├── nfc/
│   ├── NciNativeBridge.kt             # JNI 桥接（包名固定以匹配静态 JNI 符号）
│   ├── NfcServiceHook.kt              # NfcService / AidRoutingManager / HostEmulationManager Hook
│   ├── forward/
│   │   └── HceApduForwarder.kt        # 跨用户 bind 目标 HostApduService 并转发 APDU
│   ├── routing/
│   │   └── NfcRoutingController.kt    # Host 协议/技术路由、commitRouting、NCI UID/ATS 下发
│   └── state/
│       ├── ActiveHceTarget.kt         # 目标卡数据模型（含 persistent 与 TTL 判断）
│       └── NfcTargetStateManager.kt   # 双槽位状态机与同配置免重置判定
└── tsm/
    ├── TsmClientHook.kt               # TSM Hook 总装配入口
    ├── bridge/
    │   └── TsmActivationNotifier.kt   # ACTION_SET_ACTIVE_HCE 广播与 EventBus 通知
    ├── hook/
    │   ├── TsmCardManagerHook.kt      # CardInfoManager 只读注入、真实 AID 与写/云端拦截
    │   ├── TsmDaemonHook.kt           # InternalDaemonService 与 NfcEventMonitorService.q() Hook
    │   └── TsmQuickSwipeHook.kt       # SlideView、设置页图标、指纹门控与双击生命周期
    ├── render/
    │   └── TsmSlideViewRenderer.kt    # 封面缓存、SlideView 渲染与设置页缩略图标生成
    └── store/
        ├── TsmCardStore.kt            # 远程配置监听、标准/增强卡缓存与 AID 反查
        └── TsmSyntheticCardFactory.kt # MifareCardInfo (CPU 门禁卡) 安全工厂
```
