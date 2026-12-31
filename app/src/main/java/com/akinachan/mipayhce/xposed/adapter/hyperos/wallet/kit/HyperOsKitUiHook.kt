package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet.kit

import android.app.Application
import android.content.Context
import android.util.Log
import android.view.View
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsWalletSchema
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.BalanceOverlayData
import com.akinachan.mipayhce.xposed.core.port.TransactionResultData
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference

internal class HyperOsKitUiHook(
    private val module: XposedModule,
    private val onContextCaptured: (Context) -> Unit = {}
) {
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var hostClassLoader: ClassLoader? = null

    @Volatile
    private var eventListener: WalletEventListener? = null

    @Volatile
    private var activeFragmentRef: WeakReference<Any>? = null

    private val reflect = HyperOsKitReflectHelper()

    private val balanceController = HyperOsKitBalanceController(
        module = module,
        reflect = reflect,
        appContextProvider = { appContext },
        activeFragmentProvider = { activeFragmentRef?.get() }
    )

    private val transactionController = HyperOsKitTransactionController(
        module = module,
        reflect = reflect,
        appContextProvider = { appContext },
        hostClassLoaderProvider = { hostClassLoader },
        activeFragmentProvider = { activeFragmentRef?.get() }
    )

    fun install(
        classLoader: ClassLoader,
        schema: HyperOsWalletSchema,
        listener: WalletEventListener
    ) {
        hostClassLoader = classLoader
        eventListener = listener
        reflect.schema = schema

        hookContextCapture(classLoader, listener)
        hookSwitchCardFragmentLifecycle(schema.quickSwipe, listener)
        balanceController.install(schema.quickSwipe, listener)
        hookUploadHciEventGuard(schema.hci, listener)
        transactionController.install(schema, listener)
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
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to hook Application.onCreate", t)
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
                "TsmKit: failed to hook CardInfoManager.getAll context capture",
                t
            )
        }
    }

    private fun hookSwitchCardFragmentLifecycle(
        quickSwipe: HyperOsWalletSchema.QuickSwipeSymbols,
        listener: WalletEventListener
    ) {
        val fragmentClass = quickSwipe.switchCardFragmentClass
        if (fragmentClass == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: SwitchCardFragment not resolved; skipping lifecycle hooks")
            return
        }

        try {
            val onViewCreated = quickSwipe.onViewCreated
            if (onViewCreated != null) {
                module.hook(onViewCreated).intercept { chain ->
                    val result = chain.proceed()
                    val fragment = chain.thisObject
                    if (fragment != null) {
                        activeFragmentRef = WeakReference(fragment)
                        val ctx = reflect.resolveFragmentContext(fragment, appContext)
                            ?: (chain.getArg(0) as? View)?.context
                        if (ctx != null) {
                            captureContext(ctx, listener)
                        }
                    }
                    result
                }
            } else {
                module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: SwitchCardFragment onViewCreated not resolved")
            }

            val onDestroyView = reflect.findMethod(fragmentClass, "onDestroyView")
            if (onDestroyView != null) {
                module.hook(onDestroyView).intercept { chain ->
                    val fragment = chain.thisObject
                    if (fragment != null && activeFragmentRef?.get() === fragment) {
                        activeFragmentRef = null
                    }
                    chain.proceed()
                }
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "TsmKit: failed to hook SwitchCardFragment lifecycle", t)
        }
    }

    private fun hookUploadHciEventGuard(
        hci: HyperOsWalletSchema.HciSymbols,
        listener: WalletEventListener
    ) {
        val uploadMethod = hci.uploadHciEventMethod
        if (uploadMethod == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: UploadHciEventWorker method not resolved; skipping guard")
            return
        }
        try {
            module.hook(uploadMethod).intercept { chain ->
                val hciEventInfo = chain.getArg(1)
                val cardInfo = chain.getArg(2)
                val cardAid = cardInfo?.let { ReflectUtils.getField(it, "mAid") as? String }
                val hciAid = reflect.invokeHciGetAid(hciEventInfo)
                if (listener.isVirtualCard(cardAid) || listener.isVirtualCard(hciAid)) {
                    return@intercept null
                }
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to hook UploadHciEventWorker guard", t)
        }
    }

    private fun captureContext(ctx: Context, listener: WalletEventListener) {
        val applicationContext = ctx.applicationContext ?: ctx
        appContext = applicationContext
        onContextCaptured(applicationContext)
        listener.onWalletContextReady(applicationContext)
    }
}
