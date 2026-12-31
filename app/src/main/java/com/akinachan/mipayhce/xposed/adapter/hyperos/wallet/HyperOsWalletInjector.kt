package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsWalletSchema
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsWalletSchemaResolver
import com.akinachan.mipayhce.xposed.adapter.hyperos.wallet.kit.HyperOsKitUiHook
import com.akinachan.mipayhce.xposed.core.port.ActivationMode
import com.akinachan.mipayhce.xposed.core.port.BalanceOverlayData
import com.akinachan.mipayhce.xposed.core.port.TransactionResultData
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import com.akinachan.mipayhce.xposed.core.port.WalletInjectionPort
import io.github.libxposed.api.XposedModule

internal class HyperOsWalletInjector(
    private val module: XposedModule
) : WalletInjectionPort {

    @Volatile
    private var hostClassLoader: ClassLoader? = null

    @Volatile
    private var eventListener: WalletEventListener? = null

    @Volatile
    private var resolvedSchema: HyperOsWalletSchema = HyperOsWalletSchema.EMPTY

    private val mainHandler = Handler(Looper.getMainLooper())
    private val schemaResolver = HyperOsWalletSchemaResolver(module)
    private val slideViewRenderer = HyperOsSlideViewRenderer()
    private val cardManagerHook = HyperOsCardManagerHook(module)
    private val daemonHook = HyperOsDaemonHook(module)
    private val quickSwipeHook = HyperOsQuickSwipeHook(module, slideViewRenderer)
    private val orphanCleaner = HyperOsOrphanCleaner(module)
    private val kitUiHook = HyperOsKitUiHook(module) { ctx ->
        schemaResolver.flushCacheToDisk(ctx)
    }

    override fun install(classLoader: ClassLoader, listener: WalletEventListener) {
        hostClassLoader = classLoader
        eventListener = listener

        val schema = schemaResolver.resolve(classLoader)
        resolvedSchema = schema

        module.log(Log.INFO, MiPayHceModule.TAG, "Installing HyperOS wallet hooks (dynamic DexKit schema)")
        cardManagerHook.install(classLoader, listener)
        daemonHook.install(classLoader, schema.daemon, listener)
        quickSwipeHook.install(classLoader, schema.quickSwipe, schema.notification, listener)
        kitUiHook.install(classLoader, schema, listener)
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
        schemaResolver.flushCacheToDisk(context)
        orphanCleaner.cleanup(classLoader, context, resolvedSchema, listener, isDeleted, isDisabledOrDeleted)
    }

    override fun updateCardBalanceUi(cardId: String, overlay: BalanceOverlayData?) {
        kitUiHook.updateCardBalanceUi(cardId, overlay)
    }

    override fun syncBalanceOverlaysUi(overlays: Map<String, BalanceOverlayData>) {
        kitUiHook.syncBalanceOverlaysUi(overlays)
    }

    override fun showTransactionResultUi(result: TransactionResultData): Boolean {
        return kitUiHook.showTransactionResultUi(result)
    }

    companion object {
        private const val ENABLE_PAY_EVENT_DELAY_MS = 50L
    }
}
