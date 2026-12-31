package com.akinachan.mipayhce.xposed.adapter.miui14.wallet.ui

import android.content.Context
import android.graphics.drawable.Drawable
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Hooks MIUI 14 settings preference icon loaders (`ServerIconRadioButtonPreference` and
 * `ExtendTextPreference`) using pure structural reflection:
 * - Icon loader: declared `(String, int) -> void` method
 * - Context getter: superclass `() -> Context` non-static method
 * - Icon setter: superclass `(Drawable) -> void` non-static method
 */
internal class Miui14SettingsIconHook(
    private val module: XposedModule,
    private val renderer: Miui14CardCoverRenderer
) {
    fun install(classLoader: ClassLoader, listener: WalletEventListener) {
        for (className in TARGET_PREFERENCE_CLASSES) {
            hookPreferenceClass(classLoader, className, listener)
        }
    }

    private fun hookPreferenceClass(
        classLoader: ClassLoader,
        className: String,
        listener: WalletEventListener
    ) {
        try {
            val prefClass = classLoader.loadClass(className)
            val loadIconMethod = prefClass.declaredMethods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.returnType == Void.TYPE &&
                    m.parameterTypes.size == 2 &&
                    m.parameterTypes[0] == String::class.java &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType
            }
            if (loadIconMethod == null) {
                module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 icon loader (String, int) not found on $className")
                return
            }

            val getContextMethod = findSuperMethod(prefClass) { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.parameterTypes.isEmpty() &&
                    m.returnType == Context::class.java
            }
            val setIconMethod = findSuperMethod(prefClass) { m ->
                !Modifier.isStatic(m.modifiers) &&
                    m.returnType == Void.TYPE &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == Drawable::class.java
            }

            if (getContextMethod == null || setIconMethod == null) {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "MIUI 14 Preference helpers missing on $className (getContext=$getContextMethod, setIcon=$setIconMethod)"
                )
                return
            }

            module.hook(loadIconMethod).intercept { chain ->
                val aid = chain.getArg(0) as? String
                if (aid == null || !listener.isVirtualCard(aid)) {
                    return@intercept chain.proceed()
                }
                val pref = chain.thisObject ?: return@intercept chain.proceed()
                val ctx = try {
                    getContextMethod.invoke(pref) as? Context
                } catch (_: Throwable) {
                    null
                } ?: return@intercept chain.proceed()

                val rawBitmap = listener.loadCardCover(ctx, aid)
                    ?: return@intercept chain.proceed()
                val drawable = renderer.createSettingsIconDrawable(ctx, rawBitmap)
                try {
                    setIconMethod.invoke(pref, drawable)
                    null
                } catch (_: Throwable) {
                    chain.proceed()
                }
            }

            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "Installed MIUI 14 settings icon hook on ${prefClass.simpleName}.${loadIconMethod.name}"
            )
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook settings icon loader on $className", t)
        }
    }

    private fun findSuperMethod(cls: Class<*>, predicate: (Method) -> Boolean): Method? {
        var cur: Class<*>? = cls
        while (cur != null && cur != Any::class.java) {
            val found = cur.declaredMethods.firstOrNull(predicate)
            if (found != null) {
                found.isAccessible = true
                return found
            }
            cur = cur.superclass
        }
        return null
    }

    companion object {
        private val TARGET_PREFERENCE_CLASSES = listOf(
            "com.miui.tsmclient.ui.widget.ServerIconRadioButtonPreference",
            "com.miui.tsmclient.ui.widget.ExtendTextPreference"
        )
    }
}
