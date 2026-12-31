package com.akinachan.mipayhce.xposed.adapter.miui14.wallet.ui

import android.app.Activity
import android.content.Context
import android.util.Log
import android.view.View
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.miui14.resolve.Miui14OptionalSimpleSwipeSymbols
import com.akinachan.mipayhce.xposed.adapter.miui14.resolve.Miui14SwitchCardSymbols
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.ActivationMode
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule

internal class Miui14QuickSwipeHook(
    private val module: XposedModule,
    private val switchCardSymbols: Miui14SwitchCardSymbols,
    private val optionalSimpleSwipe: Miui14OptionalSimpleSwipeSymbols?,
    private val bridge: Miui14SwitchCardBridge,
    private val renderer: Miui14CardCoverRenderer
) {
    private val settingsIconHook = Miui14SettingsIconHook(module, renderer)

    fun install(classLoader: ClassLoader, listener: WalletEventListener) {
        hookSlideViewRender(classLoader, listener)
        settingsIconHook.install(classLoader, listener)
        hookOptionalSimpleSwipeNotificationIcon(listener)
        hookCardRequiresFingerprint(listener)
        hookCardActivation(listener)
        hookDeactivationLifecycle(classLoader, listener)
    }

    private fun hookSlideViewRender(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val slideViewClass = classLoader.loadClass("com.miui.tsmclient.ui.widget.SlideView")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")
            val method = slideViewClass.declaredMethods.firstOrNull { m ->
                m.parameterTypes.size == 1 && m.parameterTypes[0] == cardInfoClass
            } ?: return

            module.hook(method).intercept { chain ->
                val cardInfo = chain.getArg(0)
                val aid = cardInfo?.let { ReflectUtils.getField(it, "mAid") as? String }
                if (aid == null || !listener.isVirtualCard(aid)) {
                    return@intercept chain.proceed()
                }
                val view = chain.thisObject as? View ?: return@intercept chain.proceed()
                val ctx = view.context
                val card = listener.findVirtualCard(ctx, aid) ?: return@intercept chain.proceed()
                val bitmap = listener.loadCardCover(ctx, aid) ?: return@intercept chain.proceed()
                renderer.renderSlideView(view, card.displayName, bitmap)
                null
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed MIUI 14 SlideView render hook")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook MIUI 14 SlideView", t)
        }
    }

    private fun hookOptionalSimpleSwipeNotificationIcon(listener: WalletEventListener) {
        val simpleSwipe = optionalSimpleSwipe ?: return
        val loadMethod = simpleSwipe.loadIconMethod
        val onSuccessMethod = simpleSwipe.iconCallbackOnSuccess
        if (loadMethod != null && onSuccessMethod != null) {
            try {
                module.hook(loadMethod).intercept { chain ->
                    val ctx = chain.getArg(0) as? Context
                    val aid = chain.getArg(1) as? String
                    val callback = chain.getArg(2)
                    if (aid == null || !listener.isVirtualCard(aid) || ctx == null || callback == null) {
                        return@intercept chain.proceed()
                    }
                    val rawBitmap = listener.loadCardCover(ctx, aid)
                        ?: return@intercept chain.proceed()
                    val icon = renderer.createNotificationIcon(ctx, rawBitmap)
                    try {
                        onSuccessMethod.invoke(callback, icon)
                        null
                    } catch (t: Throwable) {
                        module.log(Log.WARN, MiPayHceModule.TAG, "Failed to deliver Simple Swipe notification icon", t)
                        chain.proceed()
                    }
                }
                module.log(Log.INFO, MiPayHceModule.TAG, "Installed optional Simple Swipe notification icon hook")
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook optional Simple Swipe icon loader", t)
            }
        }

        simpleSwipe.preloadCardMethod?.let { preload ->
            try {
                module.hook(preload).intercept { chain ->
                    val cardInfo = chain.getArg(1)
                    val mAid = cardInfo?.let { ReflectUtils.getField(it, "mAid") as? String }
                    if (listener.isVirtualCard(mAid)) {
                        return@intercept null
                    }
                    chain.proceed()
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun hookCardRequiresFingerprint(listener: WalletEventListener) {
        val method = switchCardSymbols.requiresFingerprint
        if (method == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14: SwitchCardFragment fingerprint check method not resolved")
            return
        }
        try {
            module.hook(method).intercept { chain ->
                val fragmentObj = chain.thisObject ?: return@intercept chain.proceed()
                val cardInfo = bridge.getActiveCardInfo(fragmentObj) ?: return@intercept chain.proceed()
                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                if (aid == null || !listener.isVirtualCard(aid)) {
                    return@intercept chain.proceed()
                }

                val needFp = listener.shouldRequireAuth(bridge.resolveFragmentContext(fragmentObj), aid)
                    ?: return@intercept chain.proceed()
                ReflectUtils.setField(cardInfo, "mIsSecure", needFp)
                ReflectUtils.setField(cardInfo, "mFingerAuthFlag", if (needFp) 0 else 1)
                needFp
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed MIUI 14 fingerprint gate hook (${method.name})")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook MIUI 14 fingerprint gate", t)
        }
    }

    private fun hookCardActivation(listener: WalletEventListener) {
        val activateMethod = switchCardSymbols.activateCard
        if (activateMethod == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14: SwitchCardFragment activateCard method not resolved")
            return
        }
        try {
            module.hook(activateMethod).intercept { chain ->
                val cardInfo = chain.getArg(0) ?: return@intercept chain.proceed()
                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                val context = bridge.resolveFragmentContext(chain.thisObject)

                if (aid != null && listener.isVirtualCard(aid)) {
                    if (listener.onCardActivated(context, aid, ActivationMode.TRANSIENT)) {
                        return@intercept null
                    }
                }

                listener.onCardDeactivated(context, aid, ActivationMode.TRANSIENT)
                chain.proceed()
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed MIUI 14 transient card activation hook (${activateMethod.name})")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook MIUI 14 transient card activation", t)
        }
    }

    private fun hookDeactivationLifecycle(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val adapterClass = classLoader.loadClass("com.miui.tsmclient.ui.quick.CardStackAdapter")
            module.hook(adapterClass.getDeclaredMethod("onCardsPoppedUp")).intercept { chain ->
                listener.onCardDeactivated(
                    ReflectUtils.getField(chain.thisObject, "mContext") as? Context,
                    null,
                    ActivationMode.TRANSIENT
                )
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook CardStackAdapter.onCardsPoppedUp", t)
        }

        try {
            val activityClass = classLoader.loadClass("com.miui.tsmclient.ui.quick.DoubleClickActivity")
            for (name in listOf("onPause", "onDestroy")) {
                try {
                    module.hook(activityClass.getDeclaredMethod(name)).intercept { chain ->
                        listener.onCardDeactivated(
                            chain.thisObject as? Activity,
                            null,
                            ActivationMode.TRANSIENT
                        )
                        chain.proceed()
                    }
                } catch (_: NoSuchMethodException) {
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook DoubleClickActivity lifecycle", t)
        }
    }
}
