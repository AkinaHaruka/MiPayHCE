# Hook 参考

适用目标进程：`com.miui.tsmclient`（小米智能卡 / TSM）、`com.android.nfc` / `com.google.android.nfc`  
API 框架：libxposed API 102（动态作用域 `staticScope=false`）

本文档列出 MiPayHCE 当前 HyperOS 适配器安装的全部 Hook 点。每个条目均包含五个要素：**目标类与方法**（含混淆名与参数签名）、**原方法作用**、**Hook 行为**、**影响范围**与**设计目的**。新增其他手机系统的适配器请见[系统适配器接入指南](/dev/adapter-guide)。

## 跨进程架构

```text
MiPayHCE App (RemotePreferences / 封面文件 / 动态作用域 requestScope)
  │
  ├── KEY_CARDS_JSON / KEY_ENHANCED_* ──► com.miui.tsmclient (HyperOsSystemAdapter)
  └── KEY_KIT_MODULES_JSON ─────────────► com.android.nfc (HyperOsSystemAdapter)

com.miui.tsmclient (SystemAdapterRegistry -> HyperOsSystemAdapter + HyperOsSymbols)
  ├── Core: WalletFeatureController (implements WalletEventListener)
  │     ├── WalletCardStore + WalletEnhancedCardRepository + CardCoverLoader (仅返回原图 Bitmap)
  │     ├── OrphanCardPolicy (集合 Diff 对账与 500ms 防抖调度)
  │     ├── ActivationBroadcaster (ACTION_SET_ACTIVE_HCE + 增强卡回调)
  │     └── WalletKitBridgeClient + WalletKitOverlayStore
  └── Adapter: HyperOsWalletInjector (implements WalletInjectionPort)
        ├── HyperOsCardManagerHook + HyperOsSyntheticCardFactory
        ├── HyperOsDaemonHook (InternalDaemonService / NfcEventMonitorService)
        ├── HyperOsQuickSwipeHook + HyperOsSlideViewRenderer
        ├── HyperOsOrphanCleaner (地理围栏 / 自定义时间 / util.r2|w2 / DaemonService)
        └── wallet/kit/ (HyperOsKitUiHook / BalanceController / TransactionController / ReflectHelper)
              │                                       ▲
              │ ACTION_SET_ACTIVE_HCE                 │ 内部 Binder 桥 (ITsmKitBridge / INfcKitBridge)
              │ (含 EXTRA_SYNTHETIC_AID)              │ PendingIntent 校验 adapter.walletPackages UID
              ▼                                       ▼
com.android.nfc / com.google.android.nfc (SystemAdapterRegistry -> HyperOsSystemAdapter)
  ├── Core: NfcFeatureController (implements NfcEventListener)
  │     ├── NfcTargetStateManager (双槽位: default / transient)
  │     ├── HceApduForwarder ◄──► 目标 HostApduService
  │     ├── EnhanceHceWakeHelper (ACTION_WAKE_ENHANCE_HCE 按需唤醒扩展服务)
  │     └── KitRuntimeHub (KitConfigStore / KitModuleConnection / KitHostBinderImpl / KitWalletBridgeServer)
  └── Adapter: HyperOsNfcInjector (implements NfcInjectionPort)
        ├── HyperOsNfcServiceHooks (NfcService / MiNfcAdapterService 优先直查 + declaredClasses 回退)
        ├── HyperOsNfcRoutingExecutor (HOST 路由 + Native NCI + 30ms discovery 暂停/恢复)
        └── adapter/aosp/ (AospAidRoutingInjector / AospHostEmulationInjector)
              ▲
              │ 双向 AIDL (oneway IMiPayHCEKitModule / sync IMiPayHCEKitHost)
              ▼
第三方 MiPayHCEKitService (独立 :MiPayHCEKit SDK)
```

---

## `com.miui.tsmclient` Hook 详解

### 卡片管理与安全防线（`HyperOsCardManagerHook.kt`）

对应文件：`app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/wallet/HyperOsCardManagerHook.kt`

#### 1. `CardInfoManager#hasCard()`
- **目标类与方法**：`com.miui.tsmclient.entity.CardInfoManager#hasCard()`
- **原方法作用**：判断当前设备本地是否已开通并存在至少一张实体/eSE 卡片。
- **Hook 行为**：当 `cardStore.getEnabledCards()` 或 `cardStore.getEnabledEnhancedServices()` 非空时直接返回 `true`；否则调用 `chain.proceed()` 走原逻辑。
- **影响范围**：所有依赖“是否已开卡”进行入口显隐或流程判断的小米智能卡逻辑。
- **设计目的**：确保在没有任何实体 eSE 卡的设备上，MiPay 仍允许进入双击刷卡与相关卡片功能。

#### 2. `CardInfoManager#getAll(CacheLauncher)`
- **目标类与方法**：`com.miui.tsmclient.entity.CardInfoManager#getAll(com.miui.tsmclient.entity.CardInfoManager$CacheLauncher)`
- **原方法作用**：返回当前缓存的卡片列表副本（内部数据来源为 `mList`），供 UI 页面、设置页、智能选卡与守护服务读取。
- **Hook 行为**：先放行原方法获取返回列表；随后从 `mContext` 读取上下文，执行 `reloadCards()`、`reloadEnhancedServices()`、`refreshEnhancedCards(ctx)`，并调用 `orphanCleaner.attachContext(ctx, classLoader, triggerReconcile = ctx != null)` 触发异步对账 GC。在原返回列表的副本 `merged` 末尾按 `mAid` 去重追加虚拟 `MifareCardInfo`（**不修改原始 `mList`**）。若无启用卡片则直接返回原列表。
- **影响范围**：默认卡设置页、智能选卡页、地理围栏选卡、自定义时间段选卡以及双击刷卡页等所有通过 `getAll` 读取卡表的入口。
- **设计目的**：以单点只读注入覆盖全部 MiPay 卡片场景，同时在每次刷卡表时保持远程配置同步并触发孤儿配置对账清理。

#### 3. `CardInfo#getAids()`
- **目标类与方法**：`com.miui.tsmclient.entity.CardInfo#getAids()`
- **原方法作用**：返回卡片对应的 AID 列表，供小米智能选卡引擎等模块进行特征匹配。
- **Hook 行为**：读取 `this.mAid`；若非合成 AID（不以 `MIPAY_HCE:` 开头）则放行原方法。若为合成 AID，从 `cardStore.getRealAidsForSyntheticAid(mAid)` 读取真实 AID，逐项执行 `trim().uppercase().trimEnd('*', '#')`、过滤空串并去重；列表非空时返回新 `ArrayList`，否则回退返回 `[mAid]`。
- **影响范围**：小米智能选卡引擎 `i5.h#matchAid()` 等依赖 `getAids()` 读取卡 AID 的逻辑。
- **设计目的**：将对内用作主键的合成 AID 映射回 HCE 服务真实声明的 AID，使小米智能选卡能够按读卡器下发的 AID 特征命中对应的 HCE 虚拟卡。

#### 4. `CardInfoManager$Editor#put(CardInfo)` / `put(List)`
- **目标类与方法**：`com.miui.tsmclient.entity.CardInfoManager$Editor#put(CardInfo)` 及 `put(List)`
- **原方法作用**：通过编辑器对象将单张或批量 `CardInfo` 写入 `CardInfoManager` 的内存缓存（`mList`）并持久化到本地数据库。
- **Hook 行为**：
  - `put(CardInfo)`：若参数 `mAid` 为合成 AID，跳过 `chain.proceed()` 并直接返回 `this`。
  - `put(List)`：过滤掉 `mAid` 为合成 AID 的元素；若全部为原卡则原样放行；若过滤后为空则跳过 `chain.proceed()` 并返回 `this`；否则用过滤后的列表继续调用 `chain.proceed()`。
- **影响范围**：所有经过 `Editor` 的卡片缓存写入和落盘路径（包括 `convert()` 等卡片转换流程）。
- **设计目的**：作为**写保护防线一**，阻止虚拟 HCE 卡混入 `mList` 或被持久化到小米本地卡片数据库。

#### 5. `CardInfoManager#put(CardInfo)` / `put(List)`
- **目标类与方法**：`com.miui.tsmclient.entity.CardInfoManager#put(CardInfo)` 及 `put(List)`
- **原方法作用**：直接在 `CardInfoManager` 上写入单张或批量 `CardInfo`。
- **Hook 行为**：过滤逻辑与 `Editor#put` 一致；命中单个合成 AID 或过滤后列表为空时跳过 `chain.proceed()` 并直接返回 `null`。
- **影响范围**：不经过 `Editor`、直接调用 `CardInfoManager.put` 的写入路径。
- **设计目的**：作为**写保护防线一的双保险**，确保所有本地写入口均无法污染真实卡片数据。

#### 6. `CardInfoManager` 写 / 云端 / eSE 操作族
- **目标类与方法**：`com.miui.tsmclient.entity.CardInfoManager` 下的以下方法（若当前版本存在）：
  - `updateCards(CardInfo, Bundle)`
  - `updateCards(CardInfo)`
  - `update(CardInfo, Bundle)`
  - `deleteCard(CardInfo, Bundle)`
  - `processCard(CardInfo)`
  - `issue(CardInfo, Bundle)`
  - `transferOut(CardInfo, Bundle)`
  - `returnCard(CardInfo, Bundle)`
- **原方法作用**：对指定卡片执行本地更新、删卡、开卡、移出、退卡或向 eSE `IScTerminal` 与小米云端发起同步请求。
- **Hook 行为**：检查首个参数（`CardInfo`）的 `mAid` 是否为合成 AID；命中时记录日志，跳过 `chain.proceed()` 并返回反射构造的 `com.miui.tsmclient.model.h(-2, emptyArray)`（不支持响应）。真实 eSE 卡片完全放行。
- **影响范围**：所有针对单张卡片触发的云端接口、eSE 终端通信与卡片生命周期操作。
- **设计目的**：作为**安全防线二**，彻底阻断虚拟卡误触 eSE 硬件或小米云端同步/删除接口，避免影响真实交通卡、门禁卡与云端数据。

#### 虚拟卡构造说明（`HyperOsSyntheticCardFactory.kt`）

`app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/wallet/HyperOsSyntheticCardFactory.kt` 构造 `MifareCardInfo` 时设置关键字段：`mCardType = "MIFARE_ENTRANCE"`、`mCardGroupId = 3`、`mMifareCardType = 7`（`CARD_TYPE_ONLINE_CPU`，满足 `isMiFareCard() == true` 且 `isM1Card() == false`，同时避开 `convert()` 中的车钥匙转换）、`mApplyStatus = "ISSUED"`、`mHasIssue = true`、`mTechType = 7`、`mCardArt = syntheticAid`，并将 `isSupportBackup`、`isBackedUp`、`isDeletable`、`isSupportDownload`、`isSupportQueryTransRecord`、`isSupportRecharge`、`isCustomizable`、`mIsSupportPersonalArt` 全部置为 `false`。

---

### 后台守护与 `RF_ON` 联动（`HyperOsDaemonHook.kt`）

对应文件：`app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/wallet/HyperOsDaemonHook.kt`（通过 `HyperOsSymbols` 参数化）

> HyperOS 4 方法名差异：`h3(Intent)` 对应 `o3(Intent)`，`A3(Intent)` 对应 `G3(Intent)`，`WeakReference<Context>` 的 JADX 名称额外包含 `f11906a`。

#### 7. `InternalDaemonService$b#e4(CardInfo, long, boolean)`
- **目标类与方法**：`com.miui.tsmclient.service.InternalDaemonService$b#e4(CardInfo, long, boolean)`（私有 `activateCard`）
- **原方法作用**：守护进程内部的实际切卡实现，负责调用 eSE 激活接口并记录当前激活卡片。
- **Hook 行为**：
  - 若目标 `CardInfo.mAid` 为合成 AID：跳过 `chain.proceed()`，重新加载卡片与扩展服务缓存，调用 `notifier.activateBySyntheticAid(..., persistent = true)` 常驻激活 HCE 路由；激活成功后写入 `lastActivatedAidInA3` 并调用 `ActivateRecord.h(aid, "MIFARE_ENTRANCE", timeMs)` 持久化当前激活记录，返回激活结果 `Boolean`。
  - 若为真实 eSE 卡：先调用 `notifier.deactivateDefault(ctx)` 释放常驻 HCE 槽位，再放行原方法激活 eSE。
- **影响范围**：默认卡切换、自定义时间段切卡、地理围栏切卡以及 `A3` 初始化过程中发起的切卡逻辑。
- **设计目的**：作为**守护层防线三**，把系统级常驻切卡请求拦截并转为常驻 HCE 路由，避免合成 AID 下发到 eSE。

#### 8. `InternalDaemonService$b#h3(Intent)`
- **目标类与方法**：`com.miui.tsmclient.service.InternalDaemonService$b#h3(Intent)`（AIDL `CARD_ACTIVATE`）
- **原方法作用**：接收外部通过 AIDL 发起的 `CARD_ACTIVATE` Intent 请求并执行卡片激活。
- **Hook 行为**：从 `intent.extras` 中按 `cardInfoClass.classLoader` 解析 `card_info`（`Parcelable`）及 `extra_time`。若为合成 AID：先读取当前 `ActivateRecord.d()`；若上一张是真实 eSE 卡，先调用 `k4(ctx, false)` 停用旧 eSE 卡，再调用 `activateSyntheticCard(..., time)` 常驻激活 HCE 并更新 `ActivateRecord`。若为真实 eSE 卡：先调用 `notifier.deactivateDefault(ctx)`，再放行原方法。
- **影响范围**：通过 AIDL `CARD_ACTIVATE` 触发的跨组件切卡路径。
- **设计目的**：确保外部激活请求与默认卡切换同样遵守“先停旧 eSE、再常驻 HCE”或“先清常驻 HCE、再切 eSE”的互斥规则。

#### 9. `InternalDaemonService$b#A3(Intent)`
- **目标类与方法**：`com.miui.tsmclient.service.InternalDaemonService$b#A3(Intent)`（AIDL `INIT_SE_CARDS`）
- **原方法作用**：在默认卡变更、NFC 开关切换、设备重启或围栏刷新时初始化/重新同步 eSE 与当前激活卡。
- **Hook 行为**：调用前清空 `ThreadLocal` `lastActivatedAidInA3`；放行原方法后：
  1. 调用 `orphanCleaner.attachContext(ctx, classLoader, triggerReconcile = true)` 触发孤儿配置对账 GC。
  2. 读取 `ActivateRecord.d()`：若为合成 AID 且本次 `A3` 执行期间 `e4` 未刚刚激活同一 AID，则调用 `activateSyntheticCard(..., System.currentTimeMillis())` 重新广播常驻 HCE；否则调用 `notifier.deactivateDefault(ctx)`。
  3. 在 `finally` 中清理 `lastActivatedAidInA3`。
- **影响范围**：NFC 重启、系统开机、默认卡变更和围栏触发后的守护进程与 `com.android.nfc` 路由同步状态。
- **设计目的**：解决 NFC 开关切换或重启后，小米在 `ActivateRecord` 已匹配时跳过调用 `e4` 导致 `com.android.nfc` 丢失默认 HCE 路由的问题，同时避免同一次 `A3` 内重复广播。

#### 10. `InternalDaemonService$b#k4(Context, boolean)`
- **目标类与方法**：`com.miui.tsmclient.service.InternalDaemonService$b#k4(Context, boolean)`（停用当前卡）
- **原方法作用**：停用当前处于激活状态的 eSE 卡片并清理相关状态。
- **Hook 行为**：读取 `ActivateRecord.d()`；若当前激活的是合成 AID，调用 `notifier.deactivateDefault(ctx)` 释放常驻 HCE 槽位、调用 `ActivateRecord.c()` 清空激活记录，并跳过原方法直接返回 `true`。否则放行原方法。
- **影响范围**：所有请求停用当前激活卡片的路径（含切换至合成卡前主动停用旧卡的流程）。
- **设计目的**：防止停用合成 HCE 卡时误调 eSE 停用接口，并保证常驻路由与 `ActivateRecord` 一致清空。

#### 11. `InternalDaemonService$b#j4(Context, String)`
- **目标类与方法**：`com.miui.tsmclient.service.InternalDaemonService$b#j4(Context, String)`（按 AID 停用）
- **原方法作用**：根据指定 AID 停用对应的 eSE 卡片。
- **Hook 行为**：若第二个参数 `aid` 为合成 AID，调用 `notifier.deactivateDefault(ctx)`；若 `ActivateRecord.d()` 恰好等于该 `aid` 则一并调用 `ActivateRecord.c()` 清空记录；跳过原方法返回 `true`。否则放行原方法。
- **影响范围**：按 AID 精准停用卡片的守护进程请求。
- **设计目的**：阻断按合成 AID 发起的 eSE 停用调用，并同步释放对应的常驻 HCE 状态。

#### 12. `NfcEventMonitorService#q()`
- **目标类与方法**：`com.miui.tsmclient.service.NfcEventMonitorService#q()`
- **原方法作用**：判断当前设备是否存在可用于响应 NFC 射频事件（如 `RF_ON`）的卡片。
- **Hook 行为**：当 `cardStore.getEnabledCards()` 或 `cardStore.getEnabledEnhancedServices()` 非空时直接返回 `true`；否则放行原方法。
- **影响范围**：`com.miui.nfc.action.RF_ON` 广播/服务启动后的弹窗与灵动岛/Simple Swipe 通知响应流程。
- **设计目的**：让没有任何实体 eSE 卡的设备在默认 HCE 卡贴卡触发 `RF_ON` 时，也能正常拉起小米原生刷卡页面或灵动岛通知。

> 字段解析说明：`InternalDaemonService$b` 中持有 `Context` 的 `WeakReference` 字段在反编译输出中被 JADX 重命名为 `f12145a`（OS3）/ `f11906a`（OS4），真机上为混淆名 `a`。`HyperOsDaemonHook.getBinderContext()` 按 `HyperOsSymbols.daemonBinderContextFields` 顺序查找，找不到时回退到首个可赋值给 `WeakReference` 的声明字段。

---

### 刷卡界面、设置页图标与指纹门控（`HyperOsQuickSwipeHook.kt`）

对应文件：`app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/wallet/HyperOsQuickSwipeHook.kt`、`app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/wallet/HyperOsSlideViewRenderer.kt`（通过 `HyperOsSymbols` 参数化）

> HyperOS 4 符号差异：`ExtendTextPreference#f1` 为 `g1`；`com.miui.tsmclient.util.f3` 为 `l3`；`k7.n0#E7()` 为 `l7.l0#m7()`（字段 `H0` 为 `J0`，`f14164a` 为 `f14132a`）；`k7.n0#Z6(CardInfo)` 为 `l7.l0#I6(CardInfo)`。

#### 13. `SlideView#*(CardInfo)`
- **目标类与方法**：`com.miui.tsmclient.ui.widget.SlideView` 中唯一接收单个 `com.miui.tsmclient.entity.CardInfo` 参数的方法
- **原方法作用**：根据 `CardInfo` 绑定并渲染双击刷卡选卡页中的卡面视图（卡图、卡号、Logo、文字等）。
- **Hook 行为**：读取 `cardInfo.mAid`；若在 `cardStore.findCardByAid(aid)` 或 `findEnhancedCardByAid(aid)` 中命中，则分别调用 `renderer.renderInjectedSlideView(...)` 或 `renderer.renderEnhancedSlideView(...)` 渲染自定义卡面，并跳过原方法返回 `null`。否则放行原方法。
- **影响范围**：双击电源键唤起的刷卡选卡界面（`DoubleClickActivity`）中每张注入卡片的视觉展示。
- **设计目的**：用本地自定义卡面替换小米原生渲染，避免把合成 AID 当作线上资源或渲染无关的实体卡装饰元素。

#### 14. `ServerIconRadioButtonPreference#f1(String, int)`
- **目标类与方法**：`com.miui.tsmclient.ui.widget.ServerIconRadioButtonPreference#f1(String, int)`
- **原方法作用**：在单选列表偏好项中按传入的标识（通常为卡面 URL 或 AID）异步加载卡片缩略图标。
- **Hook 行为**：若参数 0 不是合成 AID 则放行原方法。命中合成 AID 时，通过 `n()` / `getContext()` 取上下文，调用 `renderer.createSettingsIconDrawable(ctx, aid, cardStore)` 生成圆角缩略图，并通过 `C0(Drawable)`（回退 `setIcon(Drawable)`）设置图标后返回 `null`；若取图或反射失败则回退放行原方法。
- **影响范围**：“默认卡”设置页面中的注入 HCE 卡片列表图标。
- **设计目的**：在默认卡设置页正常展示自定义卡面缩略图，替代会失败的线上 URL 拉取。

#### 15. `ExtendTextPreference#f1(String, int)`
- **目标类与方法**：`com.miui.tsmclient.ui.widget.ExtendTextPreference#f1(String, int)`
- **原方法作用**：在带扩展文案的列表偏好项中加载卡片缩略图标。
- **Hook 行为**：与 `ServerIconRadioButtonPreference#f1` 完全一致：命中合成 AID 时生成自定义圆角缩略图并通过 `C0(Drawable)` / `setIcon(Drawable)` 设置，跳过原加载逻辑。
- **影响范围**：“智能选卡”等相关设置页面中的注入 HCE 卡片列表图标。
- **设计目的**：保证智能选卡设置页也能准确显示每张 HCE 卡片的自定义封面。

#### 16. `com.miui.tsmclient.util.f3#c(Context, String, f3$c)`
- **目标类与方法**：`com.miui.tsmclient.util.f3#c(Context, String, com.miui.tsmclient.util.f3$c)`（`SimpleCardSwipingNotificationUtils`）
- **原方法作用**：通过 Glide 拉取卡面 URL 生成 `Icon`，再通过回调 `f3$c#c(Icon)` 提供给 Simple Swipe / 灵动岛通知展示。
- **Hook 行为**：若参数 1（`aid` / `mCardArt`）为合成 AID 且 `ctx`、`callback` 非空：若本地缓存未命中则先执行 `reloadCards()`、`reloadEnhancedServices()` 与 `refreshEnhancedCards(ctx)`；随后调用 `renderer.createNotificationIcon(ctx, aid, cardStore)` 生成圆角卡面 `Icon`，反射调用 `f3$c#c(Icon)` 送回图标并跳过原方法返回 `null`。失败或非合成 AID 时放行原方法。
- **影响范围**：Simple Swipe（解锁时贴卡不弹全屏界面）与灵动岛/刷卡通知中的卡面图标。
- **设计目的**：解决 Simple Swipe 通知中因 Glide 无法加载 `syntheticAid` 而退回默认占位图的问题。

#### 17. `com.miui.tsmclient.util.f3#n(Context, CardInfo)`
- **目标类与方法**：`com.miui.tsmclient.util.f3#n(Context, com.miui.tsmclient.entity.CardInfo)`
- **原方法作用**：预加载指定 `CardInfo` 对应的通知卡面资源（底层走 Glide 请求 `mCardArt` URL）。
- **Hook 行为**：读取第二个参数 `CardInfo` 的 `mAid`；若为合成 AID 则直接跳过 `chain.proceed()` 返回 `null`。否则放行原方法。
- **影响范围**：通知工具类在后台预缓存卡面图标的流程。
- **设计目的**：避免预加载流程把合成 AID 当作网络 URL 发起无意义的 Glide 请求与错误日志。

#### 18. `k7.n0#E7()`
- **目标类与方法**：`k7.n0#E7()`（`SwitchCardFragment`）
- **原方法作用**：判断当前选卡界面中选中的卡片在锁屏/未解锁使用时是否要求先通过指纹验证。
- **Hook 行为**：从当前 Fragment 的字段 `H0` 取出 `stackItem`，再调用其 `a()` 方法（回退读取字段 `f14164a`）取得 `CardInfo`。若 `mAid` 命中标准或增强 HCE 卡，分别调用 `cardStore.shouldRequireFingerprint(...)` 或 `shouldRequireFingerprintForEnhanced(...)` 计算 `needFp`，并同步写入 `mIsSecure = needFp` 与 `mFingerAuthFlag = if (needFp) 0 else 1`，最后直接返回 `needFp`。非注入卡放行原方法。
- **影响范围**：双击刷卡页面的指纹验证提示与门控判定，以及依赖 `MifareCardInfo.isSecure()`（判断 `mFingerAuthFlag != 1`）的后续逻辑。
- **设计目的**：完整复用小米原生锁屏指纹验证 UI 与流程，同时保持 `mIsSecure` 与 `mFingerAuthFlag` 字段语义一致。

#### 19. `k7.n0#Z6(CardInfo)`
- **目标类与方法**：`k7.n0#Z6(com.miui.tsmclient.entity.CardInfo)`（找不到时回退匹配唯一的 `private void *(CardInfo)` 方法）
- **原方法作用**：在双击刷卡选卡页内执行选中卡片的临时激活逻辑。
- **Hook 行为**：读取 `cardInfo.mAid` 与 Fragment `Context`。若命中标准 HCE 卡则调用 `notifier.activateStandardCard(...)`，命中增强 HCE 卡则调用 `notifier.activateEnhancedCard(...)`（二者均发送 `persistent = false` 临时激活广播并 post `ContactLessPayEvent.ENABLE_PAY`），跳过原方法返回 `null`。若非合成卡，先调用 `notifier.deactivate(context)` 清除临时槽位再放行原方法。
- **影响范围**：双击刷卡页面内切换 HCE 卡或切换回真实 eSE 卡时的临时 NFC 路由状态。
- **设计目的**：接管选卡页内的临时切卡，在不覆盖用户“默认卡”配置的前提下临时劫持路由至所选 HCE 服务。

#### 20. `CardStackAdapter#onCardsPoppedUp()`
- **目标类与方法**：`com.miui.tsmclient.ui.quick.CardStackAdapter#onCardsPoppedUp()`
- **原方法作用**：卡包列表在双击刷卡页展开/弹出时触发的回调。
- **Hook 行为**：读取 `this.mContext` 并调用 `notifier.deactivate(ctx)`（`persistent = false`），随后放行原方法。
- **影响范围**：用户在选卡界面展开卡堆时 `com.android.nfc` 内的临时槽位（`transientTarget`）。
- **设计目的**：在不再单卡选中时及时释放临时劫持（若存在常驻默认 HCE 卡则自动回退，否则恢复 eSE）。

#### 21. `DoubleClickActivity#onPause()` / `onDestroy()`
- **目标类与方法**：`com.miui.tsmclient.ui.quick.DoubleClickActivity#onPause()` 及 `onDestroy()`
- **原方法作用**：双击刷卡 Activity 失焦暂停或销毁时的生命周期回调。
- **Hook 行为**：调用 `notifier.deactivate(this)`（`persistent = false`），随后放行原方法。
- **影响范围**：退出双击刷卡页后 `com.android.nfc` 的临时槽位状态。
- **设计目的**：防止双击选卡页面的临时 HCE 劫持在退出后残留，确保临时会话结束即回退至默认 HCE 卡或 eSE。

---

### MiPayHCEKit 原生 UI 与桥接（`wallet/kit/` / `HyperOsSymbols.kt`）

对应文件：
- 功能层：`app/src/main/java/com/akinachan/mipayhce/xposed/core/kit/wallet/WalletKitBridgeClient.kt`、`WalletKitOverlayStore.kt`
- 注入层：`app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/wallet/kit/` 下的 `HyperOsKitUiHook.kt`、`HyperOsKitBalanceController.kt`、`HyperOsKitTransactionController.kt`、`HyperOsKitReflectHelper.kt`，以及 `HyperOsSymbols.kt`

| 逻辑项 | HyperOS 3 (`HYPER_OS_3`) | HyperOS 4 (`HYPER_OS_4`) |
| :--- | :--- | :--- |
| `SwitchCardFragment` | `k7.n0` | `l7.l0` |
| `onViewCreated` | `b2(View, Bundle)` | `L1(View, Bundle)` |
| 余额更新方法 | `n7(boolean)` | `W6(boolean)` |
| 折叠屏 UI 切换 | `v9()` | `Z8()` |
| 交易结果展示 | `q8(HciEventInfo)` | `W7(HciEventInfo)` |
| 充值按钮监听器 | `k7.n0$h#b(View)` | `l7.l0$h#b(View)` |
| 模糊管理器 | `k7.g#h().o(Context, View)` | `l7.g#i().p(Context, View)` |
| 灵动岛通知工具 / 判定 | `com.miui.tsmclient.util.f3` / `f5.j` | `com.miui.tsmclient.util.l3` / `f5.m` |

#### 21b. `Application#onCreate()` / `CardInfoManager#getAll`（早期上下文捕获与桥注册）
- **目标类与方法**：`android.app.Application#onCreate()`、`com.miui.tsmclient.entity.CardInfoManager#getAll(CacheLauncher)`
- **原方法作用**：初始化应用进程与卡片列表查询。
- **Hook 行为**：获取 `Application` / `mContext` 后通过 `listener.onWalletContextReady(ctx)` 触发 `WalletKitBridgeClient.ensureRegistered(ctx)`，附带 `PendingIntent.FLAG_IMMUTABLE` 身份凭据向 `adapter.nfcPackages` 发送 `ACTION_REGISTER_TSM_KIT_BRIDGE` 并注册 `ITsmKitBridge.Stub`。
- **影响范围**：`com.miui.tsmclient` 主进程生命周期早期。
- **设计目的**：无需用户先打开双击选卡页，也能在后台完成 NFC 与 TSM 的双向 Binder 桥握手并同步易失内存余额覆盖表。

#### 21c. `SwitchCardFragment#<onViewCreated>(View, Bundle)` / `onDestroyView()`
- **目标类与方法**：`k7.n0#b2`（OS3）/ `l7.l0#L1`（OS4）及 `onDestroyView()`
- **原方法作用**：创建与销毁双击选卡页 Fragment 视图。
- **Hook 行为**：用 `WeakReference` 记录当前活跃的 `SwitchCardFragment` 实例并确保桥已注册；视图销毁时清空匹配引用。
- **影响范围**：MiPayHCEKit 前台余额原地刷新与前台交易结果展示。
- **设计目的**：安全跟踪当前可见选卡页，避免内存泄漏。

#### 21d. `SwitchCardFragment#<updateBalance>(boolean)` / `<toggleFlipUi>()`
- **目标类与方法**：`k7.n0#n7(boolean)` / `v9()`（OS3），`l7.l0#W6(boolean)` / `Z8()`（OS4）
- **原方法作用**：控制卡片下方 `layout_balance_reminder` 余额栏与 `btn_balance_reminder_recharge` 充值按钮的布局和显隐；折叠屏状态变化时 `toggleFlipUi` 会重新设置充值按钮可见性。
- **Hook 行为**：保持合成卡为 `MifareCardInfo`（不修改 `isTransCard()` 与 `isSupportRecharge`）。当卡堆未展开且当前为合成卡时：
  - 若 `WalletKitOverlayStore`（经 `listener.getBalanceOverlay(aid)`）中存在该 `syntheticAid` 的覆盖项，同步写入 `cardInfo.mCardBalance`，定位 `layout_balance_reminder` 并调用模糊管理器，直接使用 `trans_card_balance_reminder_content` 格式化余额（避开原生 `w4`/`n4` 的 `-100` 至 `1000` 元区间截断），按 `showRechargeButton && !isFlipTinyScreen` 设置充值按钮显隐；首次显示时触发 `U8` / `z8` 淡入动画。
  - 若无覆盖项，清空动画并隐藏 `layout_balance_reminder`。
  - 在 `<toggleFlipUi>()` 返回后，若当前为合成卡且未开启充值按钮，再次强制隐藏充值按钮。
  - 收到 `updateCardBalance` 实时通知时，若余额栏已显示则直接原地更新文案与按钮显隐，避免重复闪烁；若在显示与隐藏间切换，则重调 `<updateBalance>(true)` 与 `repositionFingerLayerMethod` / `repositionSwipeResourcesMethod`。
- **影响范围**：双击选卡页中合成 HCE 卡的余额与充值按钮展示。
- **设计目的**：在不触发云端查询或 `PayableCardInfo` 类型转换的前提下，支持第三方模块动态控制余额和充值按钮。

#### 21e. `<rechargeClickListener>#b(View)`
- **目标类与方法**：`k7.n0$h#b(View)`（OS3）/ `l7.l0$h#b(View)`（OS4）
- **原方法作用**：在 `OnValidClickListener` 850ms 防抖之后处理充值按钮点击，解除锁屏并跳转到 `RechargeActivity` 或门禁设置页。
- **Hook 行为**：通过字段类型反查外层 `SwitchCardFragment`，读取当前 `H0`/`J0` 卡片的 `mAid`。命中合成 AID 时调用 `listener.onRechargeButtonClicked(ctx, aid)`（内部转发至 `WalletKitBridgeClient.notifyChargeButtonPressed`）并跳过原方法返回 `null`。
- **影响范围**：双击选卡页充值按钮点击行为。
- **设计目的**：保留原生防抖，阻断小米钱包原生充值/设置跳转，并把点击事件通过 `INfcKitBridge` 转发给作用域内的 MiPayHCEKit 模块。

#### 21f. `UploadHciEventWorker#t(Context, HciEventInfo, CardInfo, Location)`
- **目标类与方法**：`com.miui.tsmclient.worker.UploadHciEventWorker#t(Context, HciEventInfo, CardInfo, Location)`
- **原方法作用**：把交易 HCI 事件异步上报给小米云端。
- **Hook 行为**：若 `cardInfo.mAid` 或 `hciEventInfo` 对应的 AID 为合成 AID，直接跳过 `chain.proceed()` 返回 `null`。
- **影响范围**：虚拟卡触发交易结果时的遥测/云端上报路径。
- **设计目的**：防止 MiPayHCEKit 的合成交易事件被上传到小米服务器。

#### 21g. `SwitchCardFragment#<showHciResult>(HciEventInfo)`
- **目标类与方法**：`k7.n0#q8(HciEventInfo)`（OS3）/ `l7.l0#W7(HciEventInfo)`（OS4）
- **原方法作用**：在顶部 `SlideView` 页脚播放交易结果图标、状态、金额、时间和音效震动，并定时关闭页面。
- **Hook 行为**：前台触发结果时，构造类型为 `NonTransaction` 的 `HciEventInfo`（在 `mExtra` Bundle 中携带 `kit_synthetic_tx`、`kit_has_amount`、`kit_amount_fen`、`kit_message`），若旧页脚正在显示则先调用 `topSlideView.b()` 复位，再调用原生 `q8` / `W7`。在后置 Hook 中针对合成 AID 补写 `trade_amount`、`trade_amount_symbol` 和 `trade_status`。
- **影响范围**：双击选卡页打开期间的 MiPayHCEKit 交易结果弹窗。
- **设计目的**：同时复用 `NonTransaction` 的成功/失败图标与 800ms 自动关闭，并支持显示自定义交易金额（不受 ±1000 元限制）。

#### 21h. `SimpleCardSwipingNotificationUtils`（`f3` / `l3`）的 `#m`、`#l`、`#d`
- **目标类与方法**：`com.miui.tsmclient.util.f3`（OS3）/ `com.miui.tsmclient.util.l3`（OS4）中的 `m(Context, CardInfo, HciEventInfo)`（标题）、`l(Context, CardInfo, HciEventInfo)`（副标题）和 `d(Context, CardInfo, HciEventInfo, Icon)`（`RemoteViews`）
- **原方法作用**：生成灵动岛与 Simple Swipe 通知的标题、副标题和视图。原生逻辑在 `cardInfo.isMiFareCard()` 为 `true` 时会忽略金额与失败状态，固定显示卡名与「已刷卡」。
- **Hook 行为**：仅在 `hciEventInfo != null` 且 `cardInfo.mAid` 为合成 AID 时接管（`hciEventInfo == null` 的 `RF_ON` 路径保持不变）：
  - `m`：返回成功/失败原生文案或自定义失败文案。
  - `l`：组合交易金额、当前易失余额覆盖与自定义文案（成功时复用 `simple_card_swiping_status_content`）。
  - `d`：在原 `RemoteViews` 基础上隐藏 `btn_right`，显示 `iv_right_icon` 并设置为 `simple_card_swiping_successed` 或 `simple_card_swiping_failed`。
- **影响范围**：后台通过 `f5.j.a` / `f5.m.a` 判定灵动岛可用并调用 `e(...)` 展示交易结果的场景（不可用时回退拉起 `DoubleClickActivity`）。
- **设计目的**：让基于 `MifareCardInfo` 的合成卡也能在灵动岛通知中完整展示交易成败、金额和余额。

---

## `com.android.nfc` / `com.google.android.nfc` Hook 详解

对应文件：`app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/nfc/`（`HyperOsNfcInjector.kt`、`HyperOsNfcServiceHooks.kt`、`HyperOsNfcRoutingExecutor.kt`）与 `app/src/main/java/com/akinachan/mipayhce/xposed/adapter/aosp/`（`AospAidRoutingInjector.kt`、`AospHostEmulationInjector.kt`、`AospNfcRoutingConstants.kt`）。

`HyperOsNfcServiceHooks.hookSeRoutingBridge()` 统一采用 HyperOS 4 的定位策略：先直查 `com.android.nfc.NfcService$MiNfcAdapterService`，失败或方法缺失时回退遍历 `NfcService.declaredClasses`（逐类隔离 `try-catch`）。

> **系统默认钱包联动**：NFC 侧的全部路由劫持、`RF_ON` 联动、APDU 转发与自定义 UID/ATS 仅在系统真实默认钱包为**小米钱包**（`ROUTE_ID_SMX = 1`）时生效；切换到 **HCE 钱包**（`0`）或其他非小米钱包时，模块自动暂停接管并复位自定义 UID/ATS，完全恢复为 Android 原生行为。

#### 22. `NfcService` 所有构造函数
- **目标类与方法**：`com.android.nfc.NfcService` 的全部声明构造函数
- **原方法作用**：初始化系统 NFC 服务实例、底层 `DeviceHost` 与内部上下文。
- **Hook 行为**：先放行原构造函数，随后缓存 `nfcServiceInstance` 与 `nfcContext`（从构造参数或 `mContext` 字段获取），调用 `listener.onNfcServiceReady(ctx)` 以初始化 `KitRuntimeHub` 并按 `RECEIVER_EXPORTED`（API 33+）幂等注册监听 `ACTION_SET_ACTIVE_HCE`、`ACTION_WAKE_ENHANCE_HCE`（`EnhanceHceWakeHelper`）与 `ACTION_REGISTER_TSM_KIT_BRIDGE`（`KitWalletBridgeServer`）的广播接收器；在安装 Hook 时同步解析 `sendData`、`isNfcEnabled`、`getNciVersion`、`computeRoutingParameters`、`commitRouting`、`applyRouting_ext` 方法句柄。
- **影响范围**：整个 `com.android.nfc` / `com.google.android.nfc` 进程内的控制入口与状态广播接收。
- **设计目的**：为 TSM 跨进程广播建立控制通道，并拿到后续执行路由提交、启停 discovery 及回传 APDU 响应所需的反射句柄。

#### 23. `NfcService#getDefaultSeSetting()`
- **目标类与方法**：`com.android.nfc.NfcService#getDefaultSeSetting()`
- **原方法作用**：返回当前默认安全单元 / 钱包路由目标（如 Host `0` 或 eSE `1`）。
- **Hook 行为**：当 `bypassDefaultSeSpoof.get() != true` 且 `stateManager.currentValidTarget() != null` 时直接返回 `ROUTE_HOST (0)`；否则放行原方法。
- **影响范围**：`NfcService` 内部所有查询默认 SE 路由的逻辑（不含被 `getSeRouting()` 旁路标记保护的外部查询）。
- **设计目的**：在激活 HCE 卡时将 NFC 服务内部的默认路由判定切向 Host（DH），防止流量被默认送给 eSE。

#### 24. `NfcService$*#getSeRouting()`
- **目标类与方法**：`com.android.nfc.NfcService` 任意内部类中的 `getSeRouting()`（如 AIDL Binder Stub 实现）
- **原方法作用**：向外部调用方（如小米钱包 `MiNfcAdapter.getSeRouting()`）返回系统当前的默认钱包/SE 路由设置。
- **Hook 行为**：在调用原方法前将 `ThreadLocal<Boolean>` `bypassDefaultSeSpoof` 置为 `true`，在 `finally` 中 `remove()`，原样返回原方法结果。
- **影响范围**：仅限当前线程调用 `getSeRouting()` 期间对 `getDefaultSeSetting()` 的重入读取。
- **设计目的**：修复默认 HCE 卡激活时 `DoubleClickActivity` 误读到 `0` 而弹出“请先将小米钱包设为默认钱包”提示的问题，让外部看到真实的默认钱包设置。

#### 24b. `NfcService$*#setSeRouting(int)`
- **目标类与方法**：`com.android.nfc.NfcService` 任意内部类中的 `setSeRouting(int)`（`MiNfcAdapterService` AIDL 实现）
- **原方法作用**：在系统设置中切换默认钱包（`0 = HCE 钱包`、`1 = 小米钱包/eSE`、`2 = SIM`），写入 `PREF_SET_DEFAULT_ROUTE_ID` 并清空重算/提交 NFCC 路由表。
- **Hook 行为**：调用原方法期间临时将 `walletSwitchBypass` 置为 `true`，确保系统自身的 `setDefaultWallet`、`onNfcEnabled`、`computeRoutingParameters`、`commitRouting` 完全按原生流程执行；在 `finally` 复位后读取真实默认钱包值并调用 `listener.onSystemWalletChanged(nowMiWallet)`。切离小米钱包时清空临时槽位与延迟任务、解绑转发器并调用 `resetRadioIdentity()` 复位 UID/ATS；切回小米钱包且无临时目标时自动重新激活已缓存的 `defaultTarget`。
- **影响范围**：系统设置切换默认钱包后的全局 NFC 路由、Discovery、`RF_ON` 弹窗、APDU 转发与自定义 UID/ATS 状态。
- **设计目的**：确保用户选择“使用 HCE 钱包”时 100% 恢复 Android 原生刷卡体验（不再弹 MiPay、不残留自定义 UID/ATS），切回“使用小米钱包”时无缝恢复接管。

#### 25. `NfcService#GetDefaultRouteEntry()`
- **目标类与方法**：`com.android.nfc.NfcService#GetDefaultRouteEntry()`
- **原方法作用**：返回写入 NFCC 路由表的默认路由条目（高字节为路由目标，低字节为电源状态位掩码）。
- **Hook 行为**：存在有效 HCE 目标时直接返回 `HOST_DEFAULT_ROUTE_ENTRY`（`0x0039`，即 `ROUTE_HOST = 0`、`POWER_STATE_HOST_ALL = 0x39`）；否则放行原方法。
- **影响范围**：NFCC 默认路由下发与路由表构建。
- **设计目的**：把默认路由指向 Host，并通过 `0x39`（`0x01 | 0x08 | 0x10 | 0x20`）覆盖亮屏解锁、息屏解锁、亮屏锁屏与息屏锁屏四种电源状态。

#### 26. `NfcService#getConfiguredDefaultRouteEntry()`
- **目标类与方法**：`com.android.nfc.NfcService#getConfiguredDefaultRouteEntry()`
- **原方法作用**：读取系统配置中的默认路由条目，供 `computeAndSetRoutingParameters()` 等流程使用。
- **Hook 行为**：存在有效 HCE 目标时同样返回 `HOST_DEFAULT_ROUTE_ENTRY (0x0039)`；否则放行原方法。
- **影响范围**：路由参数重算流程中的默认路由值来源。
- **设计目的**：与 `GetDefaultRouteEntry()` 保持一致，防止路由参数计算阶段把默认路由写回 eSE。

#### 27. `NfcService#computeAndSetRoutingParameters()`
- **目标类与方法**：`com.android.nfc.NfcService#computeAndSetRoutingParameters()`
- **原方法作用**：计算并向 `mDeviceHost` 写入协议路由与技术路由条目。
- **Hook 行为**：存在有效 HCE 目标时跳过原方法，改为调用 `routingExecutor.applyHostProtocolAndTechRouting(this)`：通过 `mDeviceHost.setRoutingEntry(...)` 将 Protocol ISO-DEP（`2, 1`）与 Tech A/B/F（`1, 7`）路由到 `HOST (0)` 且电源位设为 `0x39`（若 `getNciVersion() == 16` 即 NCI 1.0，同时设置 `(2, 32, 0, 0x39)` 与 `(2, 4, 0, 1)`）。无目标时放行原方法。
- **影响范围**：NFCC 中 ISO-DEP 协议和 Tech A/B/F 的硬件级路由归属。
- **设计目的**：确保射频场激活后通信链路直接落到 Host（DH）而非被 eSE 接管。

#### 28. `NfcService#computeDiscoveryParameters(int)`
- **目标类与方法**：`com.android.nfc.NfcService#computeDiscoveryParameters(int)`
- **原方法作用**：根据传入的 `screenState` 计算 NFCC 的 discovery 参数对象（决定是否开启轮询、监听和 Host 路由）。
- **Hook 行为**：先放行原方法得到结果对象；当 `screenState >= 2`、存在有效 HCE 目标且 `mReaderModeParams == null`（非 ReaderMode）时，强制将结果对象的 `mEnableHostRouting` 字段设为 `true`。
- **影响范围**：锁屏/息屏状态（`screenState >= 2`）下的 NFCC discovery 配置。
- **设计目的**：解决默认 HCE 卡在锁屏/息屏下刷卡时虽能唤醒界面并匹配 UID，却因 `mEnableHostRouting` 为 `false` 导致 APDU 无法转发至 Host 的问题。

#### 29. `AidRoutingManager#configureRouting(HashMap, boolean)`
- **目标类与方法**：`com.android.nfc.cardemulation.AidRoutingManager#configureRouting(java.util.HashMap, boolean)`
- **原方法作用**：接收待下发的 AID 路由表与 `force` 标志，将其同步到 NFCC。
- **Hook 行为**：存在有效 HCE 目标时构造新 `modifiedMap`：
  1. 仅保留原表中 `isOnHost == true` 的条目，并强制修改为 `route = 0`、`power = 0x39`。
  2. 为目标 HCE 服务的每一个真实 AID 新建 `AidEntry`（`isOnHost = true`、`offHostSE = null`、`route = 0`、`power = 0x39`），按后缀 `*` / `#` 分别标注 `AID_INFO_PREFIX (0x10)`、`AID_INFO_SUBSET (0x20)` 或 `AID_INFO_EXACT (0x00)` 后写入 `modifiedMap`。
  3. 透传原始 `force` 参数调用 `chain.proceed(arrayOf(modifiedMap, force))`，避免把后台 `updateRoutingLocked(false)` 强行变成 `force = true` 从而误触发 `commitRouting()` 掐断正在进行的 RF 会话。无目标时放行原方法。
- **影响范围**：NFCC 的 AID 硬件路由表及多应用 AID 仲裁结果。
- **设计目的**：过滤掉会抢占请求的 off-host（eSE）AID 路由，并强制将目标 HCE 服务的真实 AID 路由到 Host 且支持全电源状态。

#### 30. `HostEmulationManager#onHostEmulationActivated()`
- **目标类与方法**：`com.android.nfc.cardemulation.HostEmulationManager#onHostEmulationActivated()`
- **原方法作用**：当读卡器选中 Host 路由并建立卡模拟会话时由系统回调。
- **Hook 行为**：若存在有效 HCE 目标：置 `sessionIntercepted = true`，记录 `activeRfTarget = target`，向 `kitRuntimeHub` 异步派发 `onCardActived(target.syntheticAid, target.serviceKey)`，调用 `ensureForwarder(target).prepareBind()` 预绑定目标 `HostApduService`；若当前处于纯默认卡模式（`defaultTarget != null && transientTarget == null`），带 2 秒防抖向 `com.miui.tsmclient` 发送 `com.miui.nfc.action.RF_ON`（附带 `event_source = "key_rf_on"`）的 `startService` Intent。无目标时复位 `sessionIntercepted = false`。最后放行原方法。
- **影响范围**：APDU 会话初始化时机、目标 `HostApduService` 的绑定预热，以及选卡页外刷卡时小米钱包前台/灵动岛的拉起。
- **设计目的**：提前完成跨用户服务绑定以降低首条 APDU 延迟，并在默认卡贴卡时复用小米原生的 `RF_ON` 联动体验。

#### 31. `HostEmulationManager#onHostEmulationData(byte[])`
- **目标类与方法**：`com.android.nfc.cardemulation.HostEmulationManager#onHostEmulationData(byte[])`
- **原方法作用**：在 Host 卡模拟会话中接收读卡器下发的每条 APDU 指令并分发给系统默认/选定的 HCE 服务。
- **Hook 行为**：存在有效 HCE 目标且 `apdu` 非空时：置 `sessionIntercepted = true`，若 `activeRfTarget == null` 则补发 `onCardActived`，若中途目标卡变化则依次补发 `onCardDeactived` 与 `onCardActived`；随后调用 `ensureForwarder(target).forwardApdu(apdu)` 将指令转发至目标 `HostApduService`（响应通过 `NfcService.sendData(byte[])` 回传 NFCC 后，再触发 `onApduResponseSent` 异步派发 `onPhoneSentApdu`），并异步派发 `onPhoneReceivedApdu`，跳过原方法返回 `null`。无目标时放行原方法。
- **影响范围**：激活期间所有到达 Host 的读卡器 APDU 流量。
- **设计目的**：绕过 Android 系统原生 `AidCache` 的服务选择限制，把 APDU 精准转发给 MiPay 中当前选中的目标 HCE 服务。

#### 32. `HostEmulationManager#onHostEmulationDeactivated()`
- **目标类与方法**：`com.android.nfc.cardemulation.HostEmulationManager#onHostEmulationDeactivated()`
- **原方法作用**：在射频场断开或读卡器切换协议结束当前 Host 卡模拟会话时回调。
- **Hook 行为**：若 `sessionIntercepted == true`，向 `kitRuntimeHub` 异步派发 `onCardDeactived` 并清空 `activeRfTarget`，调用 `forwarder?.onDeactivated()`（向目标服务发送 `MSG_DEACTIVATED` / `DEACTIVATION_LINK_LOSS`）并将 `sessionIntercepted` 复位为 `false`，随后刷新挂起的路由变更任务并放行原方法。
- **影响范围**：目标 `HostApduService` 的会话结束通知与内部状态复位。
- **设计目的**：保持被代理的 `HostApduService` 生命周期与原生直连 HCE 完全一致。

---

## MiPayHCEKit NFC 运行时（`xposed/core/kit/nfc/`）

`KitRuntimeHub` 在 `com.android.nfc` 内协调第三方模块的双向 AIDL 会话，不新增额外 Hook 点：

- `KitConfigStore`：监听 `RemotePreferences` 的 `KEY_KIT_MODULES_JSON` 与 `KEY_CARDS_JSON`，运行时通过 `PackageManager.queryIntentServices`（`setPackage` + 精确组件匹配）复核 `ACTION_MODULE_SERVICE`、版本兼容性、模块 UID 与 `META_DATA_STATIC_SCOPE` 交集，并解析标准/扩展 `cardId` 对应的 `serviceKey`。
- `KitModuleConnection`：按模块维护 `bindServiceAsUser` 生命周期与独立单线程守护队列（`MiPayHCEKit-Disp-<shortName>`），断线按退避间隔（1s 至 30s）自动重连，卸载时先使宿主 Binder 失效并清理易失余额，再异步发送 `onModuleUnloaded` 并在 300ms 后解绑。
- `KitHostBinderImpl`：每个绑定会话独占一个 `IMiPayHCEKitHost.Stub`，每次调用校验会话活跃态、`Binder.getCallingUid()` 与最新生效作用域；`startActivity` / `startService` 强制要求显式非空 `ComponentName`、`selector == null`、包名位于模块自身或生效作用域内，并剥离 4 个 `FLAG_GRANT_*_URI_PERMISSION` 标志位后在 `Binder.clearCallingIdentity()` 下按当前用户启动。
- `KitWalletBridgeServer`：接收 `ACTION_REGISTER_TSM_KIT_BRIDGE` 时验证 `PendingIntent` 的 `creatorPackage` 与 `creatorUid` 匹配当前 `SystemAdapter.walletPackages` 中的钱包 UID；`INfcKitBridge#onChargeButtonPressed` 同样校验调用方 UID。易失余额覆盖表仅存内存（`ConcurrentHashMap`），在钱包连接时通过 `syncBalanceOverlays` 同步。

---

## 孤儿配置自动回收（`OrphanCardPolicy` / `HyperOsOrphanCleaner`）

对应文件：
- 功能层策略：`app/src/main/java/com/akinachan/mipayhce/xposed/core/wallet/store/OrphanCardPolicy.kt`
- HyperOS 清理实现：`app/src/main/java/com/akinachan/mipayhce/xposed/adapter/hyperos/wallet/HyperOsOrphanCleaner.kt`

`OrphanCardPolicy` 在后台单线程（`MiPayHCE-GC`）带 500ms 防抖运行，由 `WalletCardStore`（配置变更回调）与 `WalletFeatureController.onSystemStateSynced` 驱动。它通过集合 Diff 区分“已删除”与“已停用或已删除”两类合成 AID（增强服务仅在当前会话 `get_cards` 确认成功后才清理缺失的子卡），然后调用 `WalletInjectionPort.cleanupOrphanCards(...)`：

- **地理围栏清理**：读取 `com.miui.tsmclient.geofence.b#k(Context)` 中的围栏 Map（兼容 `a` / `f11081a` / `f11289a`），对已删除合成 AID 调用 `com.miui.tsmclient.geofence.g#p().i(aid)` 移除对应围栏。
- **自定义时间段清理**：读取 `RfCardsCustomTimeManager#getInstance(Context).getCustomTimeCards()`，对已删除合成 AID 调用 `delete(aid)`。
- **默认卡与快捷选卡清理**：通过 `HyperOsSymbols.prefUtilClass`（OS3 为 `com.miui.tsmclient.util.r2`，OS4 为 `com.miui.tsmclient.util.w2`）检查默认射频卡（`h`/`v`）与智能快捷卡（`j`/`t`，键名 `key_rf_intelligent_quick_card_aid`），命中已停用或已删除合成 AID 时清空偏好。
- **激活记录与路由释放**：检查 `InternalDaemonService$a#d()`，命中时调用 `c()` 清空并触发 `onCardDeactivated(..., ActivationMode.PERSISTENT)` 交还路由；以上任一状态发生变更时，最后调用 `DaemonService#i(Context)` 触发 `INIT_SE_CARDS` 重新同步。

---

## Native / NCI 底层参数控制

- **JNI 入口**：`com.akinachan.mipayhce.xposed.common.nfc.NciNativeBridge`。因为 `app/src/main/native/jni/nci_jni_bridge.cpp` 使用静态 JNI 符号名，该类固定保留在 `xposed.common.nfc` 包下。
- **符号解析**：`app/src/main/native/nci/nci_symbol_resolver.cpp` 通过 `dl_iterate_phdr` 遍历内存中 `PT_DYNAMIC` 的 `DT_GNU_HASH` / `DT_HASH`（要求 `st_shndx != SHN_UNDEF`）定位 `NFA_SetConfig`，兼容 `NQNfcNci-v1.apk` 内非零偏移 `mmap` 加载的 `.so`。
- **更新时机**：`HyperOsNfcRoutingExecutor.reapplyRouting()` 在 `APPLY_TARGET` 时先发送 `MSG_TECH_AUTO_RECOVERY (1001)`，完成 `commitRouting()` 后暂停 discovery（`applyRouting_ext(false)`），调用 `setCustomUid` / `setCustomAts` 写入 NCI 参数，等待 30ms 再恢复 discovery（`applyRouting_ext(true)`）。

| 参数名 | NCI PMID | 用途与恢复策略 |
| :--- | :--- | :--- |
| `LA_NFCID1` | `0x33` | 自定义 4/7/10 字节 UID；使用默认 UID 或恢复 eSE 时显式传入 `len=0` 复位为随机 UID |
| `LI_A_RATS_TB1` | `0x58` | 自定义 ATS 的 TB1；恢复默认值 `0x41` |
| `LA_HIST_BY` | `0x59` | 自定义 ATS Historical Bytes（最多 15 字节）；恢复时清空 |
| `LI_A_RATS_TC1` | `0x5C` | 自定义 ATS 的 TC1；恢复默认值 `0x00` |

---

## 双槽位状态机

对应文件：`app/src/main/java/com/akinachan/mipayhce/xposed/core/nfc/state/NfcTargetStateManager.kt`

| 接收广播 | `transientTarget` 状态 | 行为 |
| :--- | :--- | :--- |
| `active=true, persistent=true` | 为空 | 更新 `defaultTarget`；若当前已劫持且路由配置与目标一致则跳过 NFCC 重置，否则应用常驻路由 |
| `active=true, persistent=true` | 非空 | 仅更新 `defaultTarget`，不打断当前双击选卡临时会话 |
| `active=false, persistent=true` | 为空 | 清空 `defaultTarget` 并恢复 eSE 路由 |
| `active=false, persistent=true` | 非空 | 仅清空 `defaultTarget`，保持当前临时会话 |
| `active=true, persistent=false` | 任意 | 更新 `transientTarget` 并重置 65s TTL；若与当前路由配置一致则跳过 NFCC 重置 |
| `active=false, persistent=false`（或 TTL 到期） | 任意 | 清空 `transientTarget`；若存在 `defaultTarget` 且配置不同则切回默认卡，配置相同则保持当前路由不重置；无 `defaultTarget` 时恢复 eSE |

---

## `xposed/` 目录结构

```text
app/src/main/aidl/com/akinachan/mipayhce/xposed/common/kit/
├── INfcKitBridge.aidl                  # 钱包 -> NFC 内部 oneway 桥（充值按钮事件）
└── ITsmKitBridge.aidl                  # NFC -> 钱包 内部 oneway 桥（交易结果 / 余额同步）

app/src/main/java/com/akinachan/mipayhce/xposed/
├── MiPayHceModule.kt                   # libxposed 入口，通过 SystemAdapterRegistry 分派
├── common/
│   ├── ReflectUtils.kt                 # 反射读写字段与 JSON 工具
│   └── nfc/
│       └── NciNativeBridge.kt          # JNI 桥接（包名固定以匹配静态 JNI 符号）
├── core/                               # 功能层（无 ROM 类名、混淆符号或 View 依赖）
│   ├── port/
│   │   ├── PortModels.kt               # RoutingAction / ActivationMode / CardCategory 等纯模型
│   │   ├── SystemAdapter.kt            # 系统适配器入口接口
│   │   ├── NfcInjectionPort.kt         # NFC 注入能力接口与 NfcEventListener
│   │   └── WalletInjectionPort.kt      # 钱包注入能力接口与 WalletEventListener
│   ├── nfc/
│   │   ├── NfcFeatureController.kt     # NFC 进程功能总控（广播、延迟路由、Kit 接入）
│   │   ├── forward/HceApduForwarder.kt # 跨用户 bind 目标 HostApduService 并转发 APDU
│   │   ├── state/
│   │   │   ├── ActiveHceTarget.kt      # 目标卡模型（含 syntheticAid、persistent、TTL）
│   │   │   └── NfcTargetStateManager.kt# 双槽位状态机与钱包切换挂起
│   │   └── wake/EnhanceHceWakeHelper.kt# ACTION_WAKE_ENHANCE_HCE 按需唤醒扩展 HCE 服务
│   ├── wallet/
│   │   ├── WalletFeatureController.kt  # 钱包进程功能总控
│   │   ├── bridge/ActivationBroadcaster.kt # ACTION_SET_ACTIVE_HCE 广播与增强卡通知
│   │   ├── media/CardCoverLoader.kt    # 原始封面解码、三级缓存与渐变兜底（仅返回 Bitmap）
│   │   └── store/
│   │       ├── OrphanCardPolicy.kt     # 孤儿卡判定策略与 500ms 防抖单线程调度
│   │       ├── WalletCardStore.kt      # 远程配置监听、标准/增强卡缓存与 AID 反查
│   │       └── WalletEnhancedCardRepository.kt # 扩展卡双层快照与异步唤醒刷新
│   └── kit/
│       ├── nfc/
│       │   ├── KitConfigStore.kt       # 远程配置监听、静态作用域交集与 UID 校验
│       │   ├── KitHostBinderImpl.kt    # 每会话 IMiPayHCEKitHost 实现与特权 Intent 校验
│       │   ├── KitModuleConnection.kt  # 模块绑定、退避重连与单线程事件派发
│       │   ├── KitRuntimeHub.kt        # NFC 侧 MiPayHCEKit 总调度
│       │   └── KitWalletBridgeServer.kt# 按 adapter.walletPackages 校验 UID 的内部桥服务端
│       └── wallet/
│           ├── WalletKitBridgeClient.kt# 钱包侧桥注册（PendingIntent 身份）与重连
│           └── WalletKitOverlayStore.kt# 钱包侧易失内存余额覆盖表
└── adapter/                            # 注入层（按手机系统实现）
    ├── SystemAdapterRegistry.kt        # 注册表与优先级匹配，驱动动态作用域包名过滤
    ├── aosp/
    │   ├── AospAidRoutingInjector.kt   # 标准 AidRoutingManager.configureRouting Hook
    │   ├── AospHostEmulationInjector.kt# 标准 HostEmulationManager Hook
    │   └── AospNfcRoutingConstants.kt  # 路由与电源状态常量
    └── hyperos/                        # 统一的 HyperOS 3 / 4 适配器
        ├── HyperOsSystemAdapter.kt     # 小米系识别、版本判定与端口工厂
        ├── HyperOsSymbols.kt           # HyperOS 3 / 4 混淆符号表
        ├── nfc/
        │   ├── HyperOsNfcInjector.kt   # NfcInjectionPort 编排与防抖 RF_ON
        │   ├── HyperOsNfcServiceHooks.kt # NfcService Hook 与 MiNfcAdapterService 定位
        │   └── HyperOsNfcRoutingExecutor.kt # 单线程路由重刷、discovery 暂停与 NCI 参数写入
        └── wallet/
            ├── HyperOsWalletInjector.kt     # WalletInjectionPort 编排与 EventBus 通知
            ├── HyperOsCardManagerHook.kt    # CardInfoManager 只读注入、真实 AID 与写/云端拦截
            ├── HyperOsDaemonHook.kt         # InternalDaemonService / NfcEventMonitorService Hook
            ├── HyperOsQuickSwipeHook.kt     # 选卡页、设置页图标、通知图标与指纹门控 Hook
            ├── HyperOsSlideViewRenderer.kt  # SlideView 渲染与圆角缩略图/通知 Icon 生成
            ├── HyperOsSyntheticCardFactory.kt # MifareCardInfo (CPU 门禁卡) 安全工厂
            ├── HyperOsOrphanCleaner.kt      # 围栏 / 定时 / r2|w2 / ActivateRecord 清理
            └── kit/
                ├── HyperOsKitUiHook.kt            # 生命周期、Context 捕获与 UploadHciEventWorker 拦截
                ├── HyperOsKitBalanceController.kt # 余额栏渲染、模糊动画与充值按钮点击
                ├── HyperOsKitTransactionController.kt # 前台结果、灵动岛/DoubleClick 兜底与 HciEventInfo 合成
                └── HyperOsKitReflectHelper.kt     # 反射、资源与金额格式化辅助
```
