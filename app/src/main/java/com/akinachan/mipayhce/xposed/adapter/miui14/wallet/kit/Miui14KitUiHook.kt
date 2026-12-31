package com.akinachan.mipayhce.xposed.adapter.miui14.wallet.kit

import android.app.Application
import android.content.Context
import android.location.Location
import android.util.Log
import android.view.View
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.miui14.resolve.Miui14WalletSchema
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.ui.Miui14SwitchCardBridge
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import com.akinachan.mipayhce.xposed.core.port.BalanceOverlayData
import com.akinachan.mipayhce.xposed.core.port.TransactionResultData
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference

internal class Miui14KitUiHook(
    private val module: XposedModule,
    private val schema: Miui14WalletSchema,
    private val bridge: Miui14SwitchCardBridge,
    private val onContextCaptured: (Context) -> Unit
) {
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var hostClassLoader: ClassLoader? = null

    @Volatile
    private var eventListener: WalletEventListener? = null

    @Volatile
    private var activeFragmentRef: WeakReference<Any>? = null

    private val hciFactory = Miui14HciEventFactory(module, schema.hci, bridge)

    private val balanceController = Miui14KitBalanceController(
        module = module,
        switchCardSymbols = schema.switchCard,
        optionalBlur = schema.optionalBlur,
        bridge = bridge,
        appContextProvider = { appContext },
        activeFragmentProvider = { activeFragmentRef?.get() }
    )

    private val transactionController = Miui14KitTransactionController(
        module = module,
        switchCardSymbols = schema.switchCard,
        optionalSimpleSwipe = schema.optionalSimpleSwipe,
        bridge = bridge,
        hciFactory = hciFactory,
        appContextProvider = { appContext },
        hostClassLoaderProvider = { hostClassLoader },
        activeFragmentProvider = { activeFragmentRef?.get() }
    )

    fun install(classLoader: ClassLoader, listener: WalletEventListener) {
        hostClassLoader = classLoader
        eventListener = listener

        hookContextCapture(classLoader, listener)
        hookSwitchCardFragmentLifecycle(listener)
        balanceController.install(listener)
        hookUploadHciEventGuard(classLoader, listener)
        transactionController.install(listener)
    }

    fun updateCardBalanceUi(cardId: String, overlay: BalanceOverlayData?) {
        val listener = eventListener ?: return
        balanceController.updateCardBalanceUi(listener, cardId, overlay)
    }

    fun syncBalanceOverlaysUi(overlays: Map<String, BalanceOverlayData>) {
        val listener = eventListener ?: return
        balanceController.syncBalanceOverlaysUi(listener, overlays)
    }

    fun showTransactionResultUi(result: TransactionResultData): Boolean {
        val listener = eventListener ?: return false
        return transactionController.showTransactionResultUi(listener, result)
    }

    private fun hookContextCapture(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val appOnCreate = Application::class.java.getDeclaredMethod("onCreate")
            module.hook(appOnCreate).intercept { chain ->
                val result = chain.proceed()
                val app = chain.thisObject as? Application
                if (app != null) {
                    captureContext(app, listener)
                }
                result
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: failed to hook Application.onCreate", t)
        }

        try {
            val managerClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val cacheLauncherClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager\$CacheLauncher")
            val getAll = managerClass.getDeclaredMethod("getAll", cacheLauncherClass)
            module.hook(getAll).intercept { chain ->
                val ctx = ReflectUtils.getField(chain.thisObject, "mContext") as? Context
                if (ctx != null) {
                    captureContext(ctx, listener)
                }
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(
                Log.WARN,
                MiPayHceModule.TAG,
                "MIUI 14 TsmKit: failed to hook CardInfoManager.getAll context capture",
                t
            )
        }
    }

    private fun hookSwitchCardFragmentLifecycle(listener: WalletEventListener) {
        val onViewCreated = schema.switchCard.onViewCreated
        if (onViewCreated != null) {
            try {
                module.hook(onViewCreated).intercept { chain ->
                    val result = chain.proceed()
                    val fragment = chain.thisObject
                    val rootView = chain.getArg(0) as? View
                    if (fragment != null) {
                        activeFragmentRef = WeakReference(fragment)
                        val ctx = bridge.resolveFragmentContext(fragment, appContext) ?: rootView?.context
                        if (ctx != null) {
                            captureContext(ctx, listener)
                        }
                        balanceController.attachRechargeButtonInterceptor(fragment, rootView, listener)
                    }
                    result
                }
            } catch (t: Throwable) {
                module.log(Log.ERROR, MiPayHceModule.TAG, "MIUI 14 TsmKit: failed to hook onViewCreated", t)
            }
        } else {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: SwitchCardFragment onViewCreated not resolved")
        }

        schema.switchCard.onDestroyView?.let { onDestroyView ->
            try {
                module.hook(onDestroyView).intercept { chain ->
                    val fragment = chain.thisObject
                    if (fragment != null && activeFragmentRef?.get() === fragment) {
                        activeFragmentRef = null
                    }
                    chain.proceed()
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: failed to hook onDestroyView", t)
            }
        }
    }

    private fun hookUploadHciEventGuard(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val workerClass = classLoader.loadClass(CLASS_UPLOAD_HCI_WORKER)
            val hciClass = classLoader.loadClass(CLASS_HCI_EVENT_INFO)
            val cardInfoClass = classLoader.loadClass(CLASS_CARD_INFO)
            val uploadMethod = ReflectionMatcher.findMethodBySignature(
                clazz = workerClass,
                returnType = Void.TYPE,
                paramTypes = listOf(Context::class.java, hciClass, cardInfoClass, Location::class.java),
                exactReturn = true,
                exactParams = true,
                isStatic = true,
                includeSuperclasses = false
            ) ?: return

            module.hook(uploadMethod).intercept { chain ->
                val hciEventInfo = chain.getArg(1)
                val cardInfo = chain.getArg(2)
                val cardAid = cardInfo?.let { ReflectUtils.getField(it, "mAid") as? String }
                val hciAid = hciFactory.getAid(hciEventInfo)
                if (listener.isVirtualCard(cardAid) || listener.isVirtualCard(hciAid)) {
                    return@intercept null
                }
                chain.proceed()
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed MIUI 14 UploadHciEventWorker guard (${uploadMethod.name})")
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: failed to hook UploadHciEventWorker guard", t)
        }
    }

    private fun captureContext(ctx: Context, listener: WalletEventListener) {
        val applicationContext = ctx.applicationContext ?: ctx
        appContext = applicationContext
        onContextCaptured(applicationContext)
        listener.onWalletContextReady(applicationContext)
    }

    companion object {
        private const val CLASS_UPLOAD_HCI_WORKER = "com.miui.tsmclient.worker.UploadHciEventWorker"
        private const val CLASS_HCI_EVENT_INFO = "com.miui.tsmclient.hcievent.HciEventInfo"
        private const val CLASS_CARD_INFO = "com.miui.tsmclient.entity.CardInfo"
    }
}
