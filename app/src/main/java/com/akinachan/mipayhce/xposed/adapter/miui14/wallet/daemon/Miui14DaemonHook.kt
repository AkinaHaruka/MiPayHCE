package com.akinachan.mipayhce.xposed.adapter.miui14.wallet.daemon

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.miui14.resolve.Miui14DaemonSymbols
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import com.akinachan.mipayhce.xposed.core.port.ActivationMode
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference

internal class Miui14DaemonHook(
    private val module: XposedModule,
    private val symbols: Miui14DaemonSymbols,
    private val activateRecord: Miui14ActivateRecordBridge
) {
    private val lastActivatedAidInSync = ThreadLocal<String?>()

    fun install(classLoader: ClassLoader, listener: WalletEventListener) {
        hookInternalDaemonBinder(classLoader, listener)
        hookNfcEventMonitorService(listener)
    }

    private fun hookInternalDaemonBinder(classLoader: ClassLoader, listener: WalletEventListener) {
        val cardInfoClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_CARD_INFO) ?: return
        var hookedCount = 0

        // 1. Private activateCard(CardInfo, long, boolean)
        symbols.binderActivateCard?.let { activateMethod ->
            module.hook(activateMethod).intercept { chain ->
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
            hookedCount++
        }

        // 2. AIDL CARD_ACTIVATE(Intent)
        symbols.binderActivateCardIntent?.let { activateIntentMethod ->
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
                    val prevAid = activateRecord.getActiveAid(ctx)
                    if (!prevAid.isNullOrEmpty() && !listener.isVirtualCard(prevAid) && ctx != null) {
                        try {
                            symbols.binderDeactivateCurrent?.invoke(chain.thisObject, ctx, false)
                        } catch (t: Throwable) {
                            module.log(
                                Log.WARN,
                                MiPayHceModule.TAG,
                                "MIUI 14: Failed to deactivate previous eSE card $prevAid",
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
            hookedCount++
        }

        // 3. AIDL INIT_SE_CARDS(Intent)
        symbols.binderInitSeCards?.let { initSeCardsMethod ->
            module.hook(initSeCardsMethod).intercept { chain ->
                lastActivatedAidInSync.set(null)
                try {
                    val result = chain.proceed()
                    val ctx = getBinderContext(chain.thisObject) ?: return@intercept result
                    val activeAid = activateRecord.getActiveAid(ctx)
                    val alreadyActivated = activeAid != null && lastActivatedAidInSync.get() == activeAid
                    listener.onSystemStateSynced(ctx, activeAid, alreadyActivated)
                    result
                } finally {
                    lastActivatedAidInSync.remove()
                }
            }
            hookedCount++
        }

        // 4. deactivateCurrent(Context, boolean)
        symbols.binderDeactivateCurrent?.let { deactivateCurrentMethod ->
            module.hook(deactivateCurrentMethod).intercept { chain ->
                val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                val activeAid = activateRecord.getActiveAid(ctx)
                if (activeAid != null && listener.isVirtualCard(activeAid)) {
                    listener.onCardDeactivated(ctx, activeAid, ActivationMode.PERSISTENT)
                    activateRecord.clear(ctx)
                    return@intercept true
                }
                chain.proceed()
            }
            hookedCount++
        }

        // 5. deactivateByAid(Context, String)
        symbols.binderDeactivateByAid?.let { deactivateByAidMethod ->
            module.hook(deactivateByAidMethod).intercept { chain ->
                val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                val aid = chain.getArg(1) as? String
                if (aid != null && listener.isVirtualCard(aid)) {
                    listener.onCardDeactivated(ctx, aid, ActivationMode.PERSISTENT)
                    if (activateRecord.getActiveAid(ctx) == aid) {
                        activateRecord.clear(ctx)
                    }
                    return@intercept true
                }
                chain.proceed()
            }
            hookedCount++
        }

        module.log(Log.INFO, MiPayHceModule.TAG, "Installed MIUI 14 InternalDaemonService hooks (count=$hookedCount)")
    }

    private fun hookNfcEventMonitorService(listener: WalletEventListener) {
        val hasCardMethod = symbols.nfcEventHasCardInEse
        if (hasCardMethod == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14: NfcEventMonitorService has-card check not resolved")
            return
        }
        try {
            module.hook(hasCardMethod).intercept { chain ->
                if (listener.hasVirtualCards()) {
                    return@intercept true
                }
                chain.proceed()
            }
            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "Installed MIUI 14 NfcEventMonitorService.${hasCardMethod.name}() hook"
            )
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook NfcEventMonitorService", t)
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
            activateRecord.save(ctx, aid, timeMs)
        }
        return ok
    }

    private fun getBinderContext(binder: Any?): Context? {
        if (binder == null) return null
        val field = symbols.binderContextRefField
            ?: ReflectionMatcher.findFieldByType(
                clazz = binder.javaClass,
                fieldType = WeakReference::class.java,
                exact = false,
                isStatic = false,
                includeSuperclasses = false
            )
        val ref = field?.let { ReflectionMatcher.getFieldValue(binder, it) as? WeakReference<*> }
        val ctx = ref?.get() as? Context
        if (ctx == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14: Failed to resolve Context from InternalDaemonService binder")
        }
        return ctx
    }

    companion object {
        private const val CLASS_CARD_INFO = "com.miui.tsmclient.entity.CardInfo"
    }
}
