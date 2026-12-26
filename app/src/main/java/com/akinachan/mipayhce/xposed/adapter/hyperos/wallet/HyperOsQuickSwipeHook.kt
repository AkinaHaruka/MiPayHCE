package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet

import android.app.Activity
import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.util.Log
import android.view.View
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.HyperOsSymbols
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.ActivationMode
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal class HyperOsQuickSwipeHook(
    private val module: XposedModule,
    private val symbols: HyperOsSymbols,
    private val renderer: HyperOsSlideViewRenderer
) {
    fun install(classLoader: ClassLoader, listener: WalletEventListener) {
        hookSlideViewRender(classLoader, listener)
        hookSettingsPreferenceIcons(classLoader, listener)
        hookSimpleSwipeNotificationIcon(classLoader, listener)
        hookCardRequiresFingerprint(classLoader, listener)
        hookCardActivation(classLoader, listener)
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
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook SlideView", t)
        }
    }

    private fun hookSettingsPreferenceIcons(classLoader: ClassLoader, listener: WalletEventListener) {
        val preferenceTargets = listOf(
            "com.miui.tsmclient.ui.widget.ServerIconRadioButtonPreference" to "f1",
            "com.miui.tsmclient.ui.widget.ExtendTextPreference" to symbols.extendTextPrefIconMethod
        )
        for ((className, methodName) in preferenceTargets) {
            try {
                val prefClass = classLoader.loadClass(className)
                val loadIconMethod = prefClass.getDeclaredMethod(
                    methodName,
                    String::class.java,
                    Int::class.javaPrimitiveType
                )
                val getContextMethod = findPreferenceMethod(prefClass, "n", emptyArray())
                    ?: findPreferenceMethod(prefClass, "getContext", emptyArray())
                val setIconMethod = findPreferenceMethod(prefClass, "C0", arrayOf(Drawable::class.java))
                    ?: findPreferenceMethod(prefClass, "setIcon", arrayOf(Drawable::class.java))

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

    private fun hookSimpleSwipeNotificationIcon(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val utilClass = classLoader.loadClass(symbols.simpleSwipeUtilClass)
            val callbackClass = classLoader.loadClass("${symbols.simpleSwipeUtilClass}\$c")
            val onSuccessMethod = callbackClass.getDeclaredMethod("c", Icon::class.java)
                .apply { isAccessible = true }

            val loadMethod = utilClass.getDeclaredMethod(
                "c",
                Context::class.java,
                String::class.java,
                callbackClass
            )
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

            try {
                val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")
                val preloadMethod = utilClass.getDeclaredMethod("n", Context::class.java, cardInfoClass)
                module.hook(preloadMethod).intercept { chain ->
                    val cardInfo = chain.getArg(1)
                    val mAid = cardInfo?.let { ReflectUtils.getField(it, "mAid") as? String }
                    if (listener.isVirtualCard(mAid)) {
                        return@intercept null
                    }
                    chain.proceed()
                }
            } catch (_: NoSuchMethodException) {
            }

            module.log(Log.INFO, MiPayHceModule.TAG, "Installed Simple Swipe notification icon hook")
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook Simple Swipe notification icon loader", t)
        }
    }

    private fun hookCardRequiresFingerprint(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val fragmentClass = classLoader.loadClass(symbols.switchCardFragmentClass)
            val method = try {
                fragmentClass.getDeclaredMethod(symbols.requiresFingerprintMethod)
            } catch (_: NoSuchMethodException) {
                return
            }

            module.hook(method).intercept { chain ->
                val fragmentObj = chain.thisObject ?: return@intercept chain.proceed()
                val stackItem = ReflectUtils.getField(fragmentObj, symbols.activeStackItemField)
                    ?: return@intercept chain.proceed()
                val cardInfo = extractCardInfo(stackItem) ?: return@intercept chain.proceed()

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
            module.log(
                Log.ERROR,
                MiPayHceModule.TAG,
                "Failed to hook SwitchCardFragment.${symbols.requiresFingerprintMethod}()",
                t
            )
        }
    }

    private fun hookCardActivation(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val fragmentClass = classLoader.loadClass(symbols.switchCardFragmentClass)
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")
            val activateMethod = try {
                fragmentClass.getDeclaredMethod(symbols.activateCardMethod, cardInfoClass)
            } catch (_: NoSuchMethodException) {
                fragmentClass.declaredMethods.firstOrNull { m ->
                    Modifier.isPrivate(m.modifiers) &&
                        m.returnType == Void.TYPE &&
                        m.parameterTypes.size == 1 &&
                        m.parameterTypes[0] == cardInfoClass
                }
            } ?: return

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

    private fun extractCardInfo(stackItem: Any): Any? {
        try {
            stackItem.javaClass.getDeclaredMethod("a").apply { isAccessible = true }.invoke(stackItem)?.let {
                return it
            }
        } catch (_: Throwable) {
        }
        for (fieldName in symbols.stackItemCardFields) {
            ReflectUtils.getField(stackItem, fieldName)?.let { return it }
        }
        return null
    }

    private fun findPreferenceMethod(cls: Class<*>, name: String, params: Array<Class<*>>): Method? {
        var cur: Class<*>? = cls
        while (cur != null) {
            try {
                return cur.getDeclaredMethod(name, *params).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                cur = cur.superclass
            }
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
