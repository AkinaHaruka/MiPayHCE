package com.akinachan.mipayhce.xposed.tsm

import com.akinachan.mipayhce.xposed.tsm.bridge.TsmActivationNotifier
import com.akinachan.mipayhce.xposed.tsm.hook.TsmCardManagerHook
import com.akinachan.mipayhce.xposed.tsm.hook.TsmDaemonHook
import com.akinachan.mipayhce.xposed.tsm.hook.TsmQuickSwipeHook
import com.akinachan.mipayhce.xposed.tsm.render.TsmSlideViewRenderer
import com.akinachan.mipayhce.xposed.tsm.store.TsmCardStore
import io.github.libxposed.api.XposedModule

class TsmClientHook(private val module: XposedModule) {

    private val renderer = TsmSlideViewRenderer(module)
    private val cardStore = TsmCardStore(module) { renderer.evictAll() }
    private val notifier = TsmActivationNotifier(module)
    private val cardManagerHook = TsmCardManagerHook(module, cardStore)
    private val daemonHook = TsmDaemonHook(module, cardStore, notifier)
    private val quickSwipeHook = TsmQuickSwipeHook(module, cardStore, renderer, notifier)

    fun install(classLoader: ClassLoader) {
        cardStore.init()
        cardManagerHook.install(classLoader)
        daemonHook.install(classLoader)
        quickSwipeHook.install(classLoader)
    }
}
