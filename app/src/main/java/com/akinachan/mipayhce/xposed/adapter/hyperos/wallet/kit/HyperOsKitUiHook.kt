package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet.kit

import android.app.Application
import android.content.Context
import android.location.Location
import android.os.Bundle
import android.util.Log
import android.view.View
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.HyperOsSymbols
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.BalanceOverlayData
import com.akinachan.mipayhce.xposed.core.port.TransactionResultData
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference

internal class HyperOsKitUiHook(
    private val module: XposedModule,
    private val symbols: HyperOsSymbols
) {
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var hostClassLoader: ClassLoader? = null

    @Volatile
    private var eventListener: WalletEventListener? = null

    @Volatile
    private var activeFragmentRef: WeakReference<Any>? = null

    private val reflect = HyperOsKitReflectHelper(symbols)

    private val balanceController = HyperOsKitBalanceController(
        module = module,
        symbols = symbols,
        reflect = reflect,
        appContextProvider = { appContext },
        hostClassLoaderProvider = { hostClassLoader },
        activeFragmentProvider = { activeFragmentRef?.get() }
    )

    private val transactionController = HyperOsKitTransactionController(
        module = module,
        symbols = symbols,
        reflect = reflect,
        appContextProvider = { appContext },
        hostClassLoaderProvider = { hostClassLoader },
        activeFragmentProvider = { activeFragmentRef?.get() }
    )

    fun install(classLoader: ClassLoader, listener: WalletEventListener) {
        hostClassLoader = classLoader
        eventListener = listener

        hookContextCapture(classLoader, listener)
        hookSwitchCardFragmentLifecycle(classLoader, listener)
        balanceController.install(classLoader, listener)
        hookUploadHciEventGuard(classLoader, listener)
        transactionController.install(classLoader, listener)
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

    private fun hookSwitchCardFragmentLifecycle(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val fragmentClass = classLoader.loadClass(symbols.switchCardFragmentClass)

            val onViewCreated = reflect.findMethod(
                fragmentClass,
                symbols.onViewCreatedMethod,
                View::class.java,
                Bundle::class.java
            )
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
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "TsmKit: missing ${symbols.switchCardFragmentClass}.${symbols.onViewCreatedMethod}(View, Bundle)"
                )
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

    private fun hookUploadHciEventGuard(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val workerClass = classLoader.loadClass(symbols.uploadHciEventWorkerClass)
            val hciClass = classLoader.loadClass(HyperOsKitTransactionController.CLASS_HCI_EVENT_INFO)
            val cardInfoClass = classLoader.loadClass(HyperOsKitTransactionController.CLASS_CARD_INFO)
            val uploadMethod = workerClass.getDeclaredMethod(
                symbols.uploadHciEventMethod,
                Context::class.java,
                hciClass,
                cardInfoClass,
                Location::class.java
            )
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
        listener.onWalletContextReady(applicationContext)
    }
}
