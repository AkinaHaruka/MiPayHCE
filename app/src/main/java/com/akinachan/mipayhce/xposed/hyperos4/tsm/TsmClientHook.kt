package com.akinachan.mipayhce.xposed.hyperos4.tsm

import com.akinachan.mipayhce.xposed.common.kit.tsm.TsmKitBridgeClient
import com.akinachan.mipayhce.xposed.common.kit.tsm.TsmKitHookSpec
import com.akinachan.mipayhce.xposed.common.kit.tsm.TsmKitOverlayStore
import com.akinachan.mipayhce.xposed.common.kit.tsm.TsmKitUiHook
import com.akinachan.mipayhce.xposed.common.tsm.bridge.TsmActivationNotifier
import com.akinachan.mipayhce.xposed.common.tsm.hook.TsmCardManagerHook
import com.akinachan.mipayhce.xposed.common.tsm.render.TsmSlideViewRenderer
import com.akinachan.mipayhce.xposed.common.tsm.store.TsmCardStore
import com.akinachan.mipayhce.xposed.hyperos4.tsm.hook.TsmDaemonHook
import com.akinachan.mipayhce.xposed.hyperos4.tsm.hook.TsmQuickSwipeHook
import com.akinachan.mipayhce.xposed.hyperos4.tsm.store.TsmOrphanCardCleaner
import io.github.libxposed.api.XposedModule

class TsmClientHook(private val module: XposedModule) {

    private val renderer = TsmSlideViewRenderer(module)
    private val notifier = TsmActivationNotifier(module)
    private val cardStore: TsmCardStore = TsmCardStore(
        module = module,
        onCoverCacheInvalidated = { renderer.evictAll() },
        onCardsChanged = { orphanCleaner.scheduleReconcile() }
    )
    private val orphanCleaner = TsmOrphanCardCleaner(module, cardStore, notifier)
    private val cardManagerHook = TsmCardManagerHook(module, cardStore, orphanCleaner)
    private val daemonHook = TsmDaemonHook(module, cardStore, notifier, orphanCleaner)
    private val quickSwipeHook = TsmQuickSwipeHook(module, cardStore, renderer, notifier)
    private val overlayStore = TsmKitOverlayStore()
    private val kitBridgeClient = TsmKitBridgeClient(module, overlayStore)
    private val kitUiHook = TsmKitUiHook(
        module = module,
        cardStore = cardStore,
        overlayStore = overlayStore,
        bridgeClient = kitBridgeClient,
        spec = TsmKitHookSpec.HYPER_OS_4
    )

    fun install(classLoader: ClassLoader) {
        cardStore.init()
        cardManagerHook.install(classLoader)
        daemonHook.install(classLoader)
        quickSwipeHook.install(classLoader)
        kitUiHook.install(classLoader)
    }
}
