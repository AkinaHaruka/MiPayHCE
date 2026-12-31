package com.akinachan.mipayhce.xposed.adapter.miui14.wallet

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.miui14.resolve.Miui14WalletSchemaResolver
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.card.Miui14CardManagerHook
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.card.Miui14OrphanCleaner
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.daemon.Miui14ActivateRecordBridge
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.daemon.Miui14DaemonHook
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.kit.Miui14KitUiHook
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.ui.Miui14CardCoverRenderer
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.ui.Miui14QuickSwipeHook
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.ui.Miui14SwitchCardBridge
import com.akinachan.mipayhce.xposed.core.port.ActivationMode
import com.akinachan.mipayhce.xposed.core.port.BalanceOverlayData
import com.akinachan.mipayhce.xposed.core.port.TransactionResultData
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import com.akinachan.mipayhce.xposed.core.port.WalletInjectionPort
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

internal class Miui14WalletInjector(private val module: XposedModule) : WalletInjectionPort {

    @Volatile
    private var hostClassLoader: ClassLoader? = null

    @Volatile
    private var eventListener: WalletEventListener? = null

    @Volatile
    private var orphanCleaner: Miui14OrphanCleaner? = null

    @Volatile
    private var kitUiHook: Miui14KitUiHook? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val schemaResolver = Miui14WalletSchemaResolver(module)
    private val cacheFlushed = AtomicBoolean(false)

    override fun install(classLoader: ClassLoader, listener: WalletEventListener) {
        hostClassLoader = classLoader
        eventListener = listener

        module.log(Log.INFO, MiPayHceModule.TAG, "Installing MIUI 14 wallet hooks (DexKit + structural reflection)")
        val schema = schemaResolver.resolve(classLoader)

        val coverRenderer = Miui14CardCoverRenderer()
        val switchCardBridge = Miui14SwitchCardBridge(schema.switchCard)
        val activateRecordBridge = Miui14ActivateRecordBridge(module, schema.daemon)

        val cardManagerHook = Miui14CardManagerHook(module)
        val daemonHook = Miui14DaemonHook(module, schema.daemon, activateRecordBridge)
        val quickSwipeHook = Miui14QuickSwipeHook(
            module = module,
            switchCardSymbols = schema.switchCard,
            optionalSimpleSwipe = schema.optionalSimpleSwipe,
            bridge = switchCardBridge,
            renderer = coverRenderer
        )
        val cleaner = Miui14OrphanCleaner(
            module = module,
            orphanSymbols = schema.orphan,
            daemonSymbols = schema.daemon,
            activateRecordBridge = activateRecordBridge
        )
        val kitHook = Miui14KitUiHook(
            module = module,
            schema = schema,
            bridge = switchCardBridge,
            onContextCaptured = { ctx ->
                if (cacheFlushed.compareAndSet(false, true)) {
                    schemaResolver.flushCacheToDisk(ctx)
                }
            }
        )

        orphanCleaner = cleaner
        kitUiHook = kitHook

        cardManagerHook.install(classLoader, listener)
        daemonHook.install(classLoader, listener)
        quickSwipeHook.install(classLoader, listener)
        kitHook.install(classLoader, listener)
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
                module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14: Failed to post ContactLessPayEvent", t)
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
        orphanCleaner?.cleanup(classLoader, context, listener, isDeleted, isDisabledOrDeleted)
    }

    override fun updateCardBalanceUi(cardId: String, overlay: BalanceOverlayData?) {
        kitUiHook?.updateCardBalanceUi(cardId, overlay)
    }

    override fun syncBalanceOverlaysUi(overlays: Map<String, BalanceOverlayData>) {
        kitUiHook?.syncBalanceOverlaysUi(overlays)
    }

    override fun showTransactionResultUi(result: TransactionResultData): Boolean {
        return kitUiHook?.showTransactionResultUi(result) ?: false
    }

    companion object {
        private const val ENABLE_PAY_EVENT_DELAY_MS = 50L
    }
}
