package com.akinachan.mipayhce.xposed.adapter.hyperos4.wallet

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.core.port.ActivationMode
import com.akinachan.mipayhce.xposed.core.port.BalanceOverlayData
import com.akinachan.mipayhce.xposed.core.port.TransactionResultData
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import com.akinachan.mipayhce.xposed.core.port.WalletInjectionPort
import io.github.libxposed.api.XposedModule

class HyperOs4WalletInjector(private val module: XposedModule) : WalletInjectionPort {

    @Volatile
    private var hostClassLoader: ClassLoader? = null

    @Volatile
    private var eventListener: WalletEventListener? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val slideViewRenderer = HyperOs4SlideViewRenderer()
    private val cardManagerHook = HyperOs4CardManagerHook(module)
    private val daemonHook = HyperOs4DaemonHook(module)
    private val quickSwipeHook = HyperOs4QuickSwipeHook(module, slideViewRenderer)
    private val orphanCleaner = HyperOs4OrphanCleaner(module)
    private val kitUiHook = HyperOs4KitUiHook(module)

    override fun install(classLoader: ClassLoader, listener: WalletEventListener) {
        hostClassLoader = classLoader
        eventListener = listener
        cardManagerHook.install(classLoader, listener)
        daemonHook.install(classLoader, listener)
        quickSwipeHook.install(classLoader, listener)
        kitUiHook.install(classLoader, listener)
    }

    override fun onVirtualCardActivated(cardId: String, mode: ActivationMode) {
        val classLoader = hostClassLoader ?: return
        mainHandler.postDelayed({
            try {
                val eventClass = classLoader.loadClass("com.miui.tsmclient.entity.eventbus.ContactLessPayEvent")
                val operTypeClass = classLoader.loadClass("com.miui.tsmclient.entity.eventbus.ContactLessPayEvent\$PayOperType")
                val enablePayEnum = operTypeClass.enumConstants?.firstOrNull { (it as Enum<*>).name == "ENABLE_PAY" }
                    ?: return@postDelayed
                val event = eventClass.getDeclaredConstructor(
                    operTypeClass,
                    String::class.java,
                    Int::class.javaPrimitiveType
                ).newInstance(enablePayEnum, cardId, 0)
                val eventBusClass = classLoader.loadClass("de.greenrobot.event.EventBus")
                val bus = eventBusClass.getDeclaredMethod("getDefault").invoke(null)
                eventBusClass.getDeclaredMethod("post", Any::class.java).invoke(bus, event)
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to post ContactLessPayEvent", t)
            }
        }, ENABLE_PAY_EVENT_DELAY_MS)
    }

    override fun cleanupOrphanCards(
        context: Context,
        isDeleted: (cardId: String) -> Boolean,
        isDisabledOrDeleted: (cardId: String) -> Boolean
    ) {
        val classLoader = hostClassLoader ?: return
        val listener = eventListener ?: return
        orphanCleaner.cleanup(classLoader, context, listener, isDeleted, isDisabledOrDeleted)
    }

    override fun updateCardBalanceUi(cardId: String, overlay: BalanceOverlayData?) {
        kitUiHook.onBalanceUpdated(cardId)
    }

    override fun syncBalanceOverlaysUi(overlays: Map<String, BalanceOverlayData>) {
        kitUiHook.onBalanceUpdated(null)
    }

    override fun showTransactionResultUi(result: TransactionResultData): Boolean {
        return kitUiHook.showTransactionResult(result)
    }

    companion object {
        private const val ENABLE_PAY_EVENT_DELAY_MS = 50L
    }
}
