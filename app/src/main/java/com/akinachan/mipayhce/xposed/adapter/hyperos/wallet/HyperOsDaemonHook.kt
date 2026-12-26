package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.HyperOsSymbols
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.ActivationMode
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Method

internal class HyperOsDaemonHook(
    private val module: XposedModule,
    private val symbols: HyperOsSymbols
) {
    private var activateRecordGetInstance: Method? = null
    private var activateRecordGetAid: Method? = null
    private var activateRecordSave: Method? = null
    private var activateRecordClear: Method? = null
    private var deactivateCurrentMethod: Method? = null
    private val lastActivatedAidInSync = ThreadLocal<String?>()

    fun install(classLoader: ClassLoader, listener: WalletEventListener) {
        resolveActivateRecordMethods(classLoader)
        hookInternalDaemonBinder(classLoader, listener)
        hookNfcEventMonitorService(classLoader, listener)
    }

    private fun resolveActivateRecordMethods(classLoader: ClassLoader) {
        try {
            val recordClass = classLoader.loadClass("com.miui.tsmclient.service.InternalDaemonService\$a")
            activateRecordGetInstance = recordClass.getDeclaredMethod("f", Context::class.java)
                .apply { isAccessible = true }
            activateRecordGetAid = recordClass.getDeclaredMethod("d")
                .apply { isAccessible = true }
            activateRecordSave = recordClass.getDeclaredMethod(
                "h",
                String::class.java,
                String::class.java,
                Long::class.javaPrimitiveType
            ).apply { isAccessible = true }
            activateRecordClear = recordClass.getDeclaredMethod("c")
                .apply { isAccessible = true }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to resolve InternalDaemonService\$a", t)
        }
    }

    private fun hookInternalDaemonBinder(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val binderClass = classLoader.loadClass("com.miui.tsmclient.service.InternalDaemonService\$b")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")

            deactivateCurrentMethod = try {
                binderClass.getDeclaredMethod("k4", Context::class.java, Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                null
            }

            // e4(CardInfo, long, boolean) - private activateCard
            try {
                val e4 = binderClass.getDeclaredMethod(
                    "e4",
                    cardInfoClass,
                    Long::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                )
                module.hook(e4).intercept { chain ->
                    val cardInfo = chain.getArg(0) ?: return@intercept chain.proceed()
                    val time = (chain.getArg(1) as? Long) ?: System.currentTimeMillis()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    val ctx = getBinderContext(chain.thisObject)

                    if (aid != null && listener.isVirtualCard(aid)) {
                        return@intercept activateSyntheticCard(ctx, listener, aid, time)
                    }

                    if (ctx != null) {
                        listener.onCardDeactivated(ctx, aid, ActivationMode.PERSISTENT)
                    }
                    chain.proceed()
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook InternalDaemonService\$b.e4", t)
            }

            // AIDL CARD_ACTIVATE (h3 on HyperOS 3, o3 on HyperOS 4)
            val activateMethodName = symbols.daemonActivateIntentMethod
            try {
                val activateIntentMethod = binderClass.getDeclaredMethod(activateMethodName, Intent::class.java)
                module.hook(activateIntentMethod).intercept { chain ->
                    val intent = chain.getArg(0) as? Intent ?: return@intercept chain.proceed()
                    val ctx = getBinderContext(chain.thisObject)
                    intent.setExtrasClassLoader(cardInfoClass.classLoader)
                    val extras = intent.extras ?: Bundle()
                    @Suppress("DEPRECATION")
                    val cardInfo = extras.getParcelable<Parcelable>("card_info")
                        ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    val time = extras.getLong("extra_time", System.currentTimeMillis())

                    if (aid != null && listener.isVirtualCard(aid)) {
                        val prevAid = getActiveRecordAid(ctx)
                        if (!prevAid.isNullOrEmpty() && !listener.isVirtualCard(prevAid) && ctx != null) {
                            try {
                                deactivateCurrentMethod?.invoke(chain.thisObject, ctx, false)
                            } catch (t: Throwable) {
                                module.log(
                                    Log.WARN,
                                    MiPayHceModule.TAG,
                                    "Failed to deactivate previous eSE card $prevAid",
                                    t
                                )
                            }
                        }
                        return@intercept activateSyntheticCard(ctx, listener, aid, time)
                    }

                    if (ctx != null) {
                        listener.onCardDeactivated(ctx, aid, ActivationMode.PERSISTENT)
                    }
                    chain.proceed()
                }
            } catch (t: Throwable) {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "Failed to hook InternalDaemonService\$b.$activateMethodName",
                    t
                )
            }

            // AIDL INIT_SE_CARDS (A3 on HyperOS 3, G3 on HyperOS 4)
            val initSeCardsMethodName = symbols.daemonInitSeCardsMethod
            try {
                val initSeCardsMethod = binderClass.getDeclaredMethod(initSeCardsMethodName, Intent::class.java)
                module.hook(initSeCardsMethod).intercept { chain ->
                    lastActivatedAidInSync.set(null)
                    try {
                        val result = chain.proceed()
                        val ctx = getBinderContext(chain.thisObject) ?: return@intercept result
                        val activeAid = getActiveRecordAid(ctx)
                        val alreadyActivated = activeAid != null && lastActivatedAidInSync.get() == activeAid
                        listener.onSystemStateSynced(ctx, activeAid, alreadyActivated)
                        result
                    } finally {
                        lastActivatedAidInSync.remove()
                    }
                }
            } catch (t: Throwable) {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "Failed to hook InternalDaemonService\$b.$initSeCardsMethodName",
                    t
                )
            }

            // k4(Context, boolean) - deactivate current card
            deactivateCurrentMethod?.let { k4 ->
                module.hook(k4).intercept { chain ->
                    val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                    val activeAid = getActiveRecordAid(ctx)
                    if (activeAid != null && listener.isVirtualCard(activeAid)) {
                        listener.onCardDeactivated(ctx, activeAid, ActivationMode.PERSISTENT)
                        clearActiveRecord(ctx)
                        return@intercept true
                    }
                    chain.proceed()
                }
            }

            // j4(Context, String) - deactivate specific AID
            try {
                val j4 = binderClass.getDeclaredMethod("j4", Context::class.java, String::class.java)
                module.hook(j4).intercept { chain ->
                    val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                    val aid = chain.getArg(1) as? String
                    if (aid != null && listener.isVirtualCard(aid)) {
                        listener.onCardDeactivated(ctx, aid, ActivationMode.PERSISTENT)
                        if (getActiveRecordAid(ctx) == aid) {
                            clearActiveRecord(ctx)
                        }
                        return@intercept true
                    }
                    chain.proceed()
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook InternalDaemonService\$b.j4", t)
            }

            module.log(Log.INFO, MiPayHceModule.TAG, "Installed InternalDaemonService hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook InternalDaemonService\$b", t)
        }
    }

    private fun hookNfcEventMonitorService(classLoader: ClassLoader, listener: WalletEventListener) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.service.NfcEventMonitorService")
            val method = cls.getDeclaredMethod("q")
            module.hook(method).intercept { chain ->
                if (listener.hasVirtualCards()) {
                    return@intercept true
                }
                chain.proceed()
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed NfcEventMonitorService.q() hook")
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook NfcEventMonitorService.q()", t)
        }
    }

    private fun activateSyntheticCard(
        ctx: Context?,
        listener: WalletEventListener,
        aid: String,
        timeMs: Long
    ): Boolean {
        val ok = listener.onCardActivated(ctx, aid, ActivationMode.PERSISTENT)
        if (ok && ctx != null) {
            lastActivatedAidInSync.set(aid)
            saveActiveRecord(ctx, aid, timeMs)
        }
        return ok
    }

    private fun getBinderContext(binder: Any?): Context? {
        if (binder == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "InternalDaemonService\$b binder is null")
            return null
        }
        var ref: WeakReference<*>? = null
        for (fieldName in symbols.daemonBinderContextFields) {
            ref = ReflectUtils.getField(binder, fieldName) as? WeakReference<*>
            if (ref != null) break
        }
        if (ref == null) {
            ref = try {
                binder.javaClass.declaredFields
                    .firstOrNull { WeakReference::class.java.isAssignableFrom(it.type) }
                    ?.let { f ->
                        f.isAccessible = true
                        f.get(binder) as? WeakReference<*>
                    }
            } catch (_: Throwable) {
                null
            }
        }
        val ctx = ref?.get() as? Context
        if (ctx == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to resolve Context from InternalDaemonService\$b")
        }
        return ctx
    }

    private fun getActiveRecordAid(context: Context?): String? {
        if (context == null) return null
        return try {
            val record = activateRecordGetInstance?.invoke(null, context) ?: return null
            activateRecordGetAid?.invoke(record) as? String
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveActiveRecord(context: Context, aid: String, timeMs: Long) {
        try {
            val record = activateRecordGetInstance?.invoke(null, context) ?: return
            activateRecordSave?.invoke(record, aid, HyperOsSyntheticCardFactory.CARD_TYPE_MIFARE, timeMs)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to save ActivateRecord for $aid", t)
        }
    }

    private fun clearActiveRecord(context: Context) {
        try {
            val record = activateRecordGetInstance?.invoke(null, context) ?: return
            activateRecordClear?.invoke(record)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to clear ActivateRecord", t)
        }
    }
}
