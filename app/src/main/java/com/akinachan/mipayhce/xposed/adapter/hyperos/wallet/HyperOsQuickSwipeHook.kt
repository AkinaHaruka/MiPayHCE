package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet

import android.app.Activity
import android.content.Context
import android.graphics.drawable.Drawable
import android.util.Log
import android.view.View
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsWalletSchema
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import com.akinachan.mipayhce.xposed.core.port.ActivationMode
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule

internal class HyperOsQuickSwipeHook(
    private val module: XposedModule,
    private val renderer: HyperOsSlideViewRenderer
) {
    fun install(
        classLoader: ClassLoader,
        quickSwipe: HyperOsWalletSchema.QuickSwipeSymbols,
        notification: HyperOsWalletSchema.NotificationSymbols,
        listener: WalletEventListener
    ) {
        hookSlideViewRender(classLoader, listener)
        hookSettingsPreferenceIcons(classLoader, listener)
        hookSimpleSwipeNotificationIcon(notification, listener)
        hookCardRequiresFingerprint(quickSwipe, listener)
        hookCardActivation(quickSwipe, listener)
        hookDeactivationLifecycle(classLoader, listener)
    }

    private fun hookSlideViewRender(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val slideViewClass = classLoader.loadClass("com.miui.tsmclient.ui.widget.SlideView")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")
            val method = ReflectionMatcher.findMethodBySignature(
                clazz = slideViewClass,
                paramTypes = listOf(cardInfoClass),
                exactParams = true,
                isStatic = false,
                includeSuperclasses = false
            ) ?: return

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
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook SlideView", t)
        }
    }

    private fun hookSettingsPreferenceIcons(classLoader: ClassLoader, listener: WalletEventListener) {
        val preferenceClasses = listOf(
            "com.miui.tsmclient.ui.widget.ServerIconRadioButtonPreference",
            "com.miui.tsmclient.ui.widget.ExtendTextPreference"
        )
        for (className in preferenceClasses) {
            try {
                val prefClass = classLoader.loadClass(className)
                val loadIconMethod = ReflectionMatcher.findMethodBySignature(
                    clazz = prefClass,
                    returnType = Void.TYPE,
                    paramTypes = listOf(String::class.java, Int::class.javaPrimitiveType!!),
                    exactReturn = true,
                    exactParams = true,
                    isStatic = false,
                    includeSuperclasses = false
                ) ?: run {
                    module.log(Log.WARN, MiPayHceModule.TAG, "No (String, int) icon loader on $className")
                    continue
                }

                // Resolve Preference.getContext() (() -> Context) & setIcon(Drawable) ((Drawable) -> void) structurally
                val getContextMethod = ReflectionMatcher.findMethodByName(prefClass, "getContext")
                    ?: ReflectionMatcher.findMethodBySignature(
                        clazz = prefClass,
                        returnType = Context::class.java,
                        paramTypes = emptyList(),
                        exactReturn = true,
                        exactParams = true,
                        isStatic = false,
                        includeSuperclasses = true
                    )
                val setIconMethod = ReflectionMatcher.findMethodByName(prefClass, "setIcon", Drawable::class.java)
                    ?: ReflectionMatcher.findMethodBySignature(
                        clazz = prefClass,
                        returnType = Void.TYPE,
                        paramTypes = listOf(Drawable::class.java),
                        exactReturn = true,
                        exactParams = true,
                        isStatic = false,
                        includeSuperclasses = true
                    )

                module.hook(loadIconMethod).intercept { chain ->
                    val aid = chain.getArg(0) as? String
                    if (aid == null || !listener.isVirtualCard(aid)) {
                        return@intercept chain.proceed()
                    }
                    val pref = chain.thisObject ?: return@intercept chain.proceed()
                    val ctx = try {
                        getContextMethod?.invoke(pref) as? Context
                    } catch (_: Throwable) {
                        null
                    } ?: return@intercept chain.proceed()

                    val rawBitmap = listener.loadCardCover(ctx, aid)
                        ?: return@intercept chain.proceed()
                    val drawable = renderer.createSettingsIconDrawable(ctx, rawBitmap)
                    try {
                        setIconMethod?.invoke(pref, drawable)
                        return@intercept null
                    } catch (_: Throwable) {
                        return@intercept chain.proceed()
                    }
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook icon loader on $className", t)
            }
        }
    }

    private fun hookSimpleSwipeNotificationIcon(
        notification: HyperOsWalletSchema.NotificationSymbols,
        listener: WalletEventListener
    ) {
        val loadMethod = notification.simpleSwipeLoadIcon
        val onSuccessMethod = notification.simpleSwipeCallbackOnSuccess
        if (loadMethod == null || onSuccessMethod == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Simple Swipe notification icon loader not resolved; skipping")
            return
        }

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
                    return@intercept null
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "Failed to deliver Simple Swipe notification icon", t)
                    return@intercept chain.proceed()
                }
            }

            notification.simpleSwipePreload?.let { preloadMethod ->
                module.hook(preloadMethod).intercept { chain ->
                    val cardInfo = chain.getArg(1)
                    val mAid = cardInfo?.let { ReflectUtils.getField(it, "mAid") as? String }
                    if (listener.isVirtualCard(mAid)) {
                        return@intercept null
                    }
                    chain.proceed()
                }
            }

            module.log(Log.INFO, MiPayHceModule.TAG, "Installed Simple Swipe notification icon hook")
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook Simple Swipe notification icon loader", t)
        }
    }

    private fun hookCardRequiresFingerprint(
        quickSwipe: HyperOsWalletSchema.QuickSwipeSymbols,
        listener: WalletEventListener
    ) {
        val method = quickSwipe.requiresFingerprint
        val activeItemField = quickSwipe.activeStackItemField
        if (method == null || activeItemField == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "SwitchCardFragment requiresFingerprint not resolved; skipping")
            return
        }

        try {
            module.hook(method).intercept { chain ->
                val fragmentObj = chain.thisObject ?: return@intercept chain.proceed()
                val stackItem = ReflectionMatcher.getFieldValue(fragmentObj, activeItemField)
                    ?: return@intercept chain.proceed()
                val cardInfo = extractCardInfo(stackItem, quickSwipe) ?: return@intercept chain.proceed()

                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                if (aid == null || !listener.isVirtualCard(aid)) {
                    return@intercept chain.proceed()
                }

                val needFp = listener.shouldRequireAuth(getFragmentContext(fragmentObj), aid)
                    ?: return@intercept chain.proceed()
                ReflectUtils.setField(cardInfo, "mIsSecure", needFp)
                ReflectUtils.setField(cardInfo, "mFingerAuthFlag", if (needFp) 0 else 1)
                needFp
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook SwitchCardFragment requiresFingerprint", t)
        }
    }

    private fun hookCardActivation(
        quickSwipe: HyperOsWalletSchema.QuickSwipeSymbols,
        listener: WalletEventListener
    ) {
        val activateMethod = quickSwipe.activateCard
        if (activateMethod == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "SwitchCardFragment activateCard not resolved; skipping")
            return
        }

        try {
            module.hook(activateMethod).intercept { chain ->
                val cardInfo = chain.getArg(0) ?: return@intercept chain.proceed()
                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                val context = getFragmentContext(chain.thisObject)

                if (aid != null && listener.isVirtualCard(aid)) {
                    if (listener.onCardActivated(context, aid, ActivationMode.TRANSIENT)) {
                        return@intercept null
                    }
                }

                listener.onCardDeactivated(context, aid, ActivationMode.TRANSIENT)
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook card activation", t)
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

    private fun extractCardInfo(
        stackItem: Any,
        quickSwipe: HyperOsWalletSchema.QuickSwipeSymbols
    ): Any? {
        quickSwipe.stackItemCardGetter?.let { getter ->
            ReflectionMatcher.invokeMethod(stackItem, getter)?.let { return it }
        }
        quickSwipe.stackItemCardField?.let { field ->
            ReflectionMatcher.getFieldValue(stackItem, field)?.let { return it }
        }
        return null
    }

    private fun getFragmentContext(fragmentObj: Any?): Context? {
        if (fragmentObj == null) return null
        return try {
            fragmentObj.javaClass.methods.firstOrNull {
                it.name == "getContext" && it.parameterTypes.isEmpty()
            }?.invoke(fragmentObj) as? Context
        } catch (_: Throwable) {
            null
        }
    }
}
