package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsWalletSchema
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import com.akinachan.mipayhce.xposed.core.port.ActivationMode
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference

internal class HyperOsDaemonHook(
    private val module: XposedModule
) {
    private val lastActivatedAidInSync = ThreadLocal<String?>()

    fun install(
        classLoader: ClassLoader,
        daemon: HyperOsWalletSchema.DaemonSymbols,
        listener: WalletEventListener
    ) {
        hookInternalDaemonBinder(classLoader, daemon, listener)
        hookNfcEventMonitorService(daemon, listener)
    }

    private fun hookInternalDaemonBinder(
        classLoader: ClassLoader,
        daemon: HyperOsWalletSchema.DaemonSymbols,
        listener: WalletEventListener
    ) {
        val cardInfoClass = ReflectionMatcher.loadClassOrNull(classLoader, CLASS_CARD_INFO)
        if (cardInfoClass == null) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to load CardInfo for daemon hooks")
            return
        }

        // Private activateCard(CardInfo, long, boolean)
        daemon.daemonActivateCard?.let { activateCard ->
            try {
                module.hook(activateCard).intercept { chain ->
                    val cardInfo = chain.getArg(0) ?: return@intercept chain.proceed()
                    val time = (chain.getArg(1) as? Long) ?: System.currentTimeMillis()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    val ctx = getBinderContext(chain.thisObject, daemon)

                    if (aid != null && listener.isVirtualCard(aid)) {
                        return@intercept activateSyntheticCard(ctx, daemon, listener, aid, time)
                    }

                    if (ctx != null) {
                        listener.onCardDeactivated(ctx, aid, ActivationMode.PERSISTENT)
                    }
                    chain.proceed()
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook daemon activateCard", t)
            }
        } ?: module.log(Log.WARN, MiPayHceModule.TAG, "Daemon activateCard(CardInfo, long, boolean) not resolved")

        // AIDL CARD_ACTIVATE(Intent)
        daemon.daemonActivateIntent?.let { activateIntent ->
            try {
                module.hook(activateIntent).intercept { chain ->
                    val intent = chain.getArg(0) as? Intent ?: return@intercept chain.proceed()
                    val ctx = getBinderContext(chain.thisObject, daemon)
                    intent.setExtrasClassLoader(cardInfoClass.classLoader)
                    val extras = intent.extras ?: Bundle()
                    @Suppress("DEPRECATION")
                    val cardInfo = extras.getParcelable<Parcelable>("card_info")
                        ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    val time = extras.getLong("extra_time", System.currentTimeMillis())

                    if (aid != null && listener.isVirtualCard(aid)) {
                        val prevAid = getActiveRecordAid(ctx, daemon)
                        if (!prevAid.isNullOrEmpty() && !listener.isVirtualCard(prevAid) && ctx != null) {
                            try {
                                daemon.daemonDeactivateCurrent?.invoke(chain.thisObject, ctx, false)
                            } catch (t: Throwable) {
                                module.log(
                                    Log.WARN,
                                    MiPayHceModule.TAG,
                                    "Failed to deactivate previous eSE card $prevAid",
                                    t
                                )
                            }
                        }
                        return@intercept activateSyntheticCard(ctx, daemon, listener, aid, time)
                    }

                    if (ctx != null) {
                        listener.onCardDeactivated(ctx, aid, ActivationMode.PERSISTENT)
                    }
                    chain.proceed()
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook daemon CARD_ACTIVATE", t)
            }
        } ?: module.log(Log.WARN, MiPayHceModule.TAG, "Daemon CARD_ACTIVATE(Intent) not resolved")

        // AIDL INIT_SE_CARDS(Intent)
        daemon.daemonInitSeCards?.let { initSeCards ->
            try {
                module.hook(initSeCards).intercept { chain ->
                    lastActivatedAidInSync.set(null)
                    try {
                        val result = chain.proceed()
                        val ctx = getBinderContext(chain.thisObject, daemon) ?: return@intercept result
                        val activeAid = getActiveRecordAid(ctx, daemon)
                        val alreadyActivated = activeAid != null && lastActivatedAidInSync.get() == activeAid
                        listener.onSystemStateSynced(ctx, activeAid, alreadyActivated)
                        result
                    } finally {
                        lastActivatedAidInSync.remove()
                    }
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook daemon INIT_SE_CARDS", t)
            }
        } ?: module.log(Log.WARN, MiPayHceModule.TAG, "Daemon INIT_SE_CARDS(Intent) not resolved")

        // Deactivate current card(Context, boolean)
        daemon.daemonDeactivateCurrent?.let { deactivateCurrent ->
            try {
                module.hook(deactivateCurrent).intercept { chain ->
                    val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                    val activeAid = getActiveRecordAid(ctx, daemon)
                    if (activeAid != null && listener.isVirtualCard(activeAid)) {
                        listener.onCardDeactivated(ctx, activeAid, ActivationMode.PERSISTENT)
                        clearActiveRecord(ctx, daemon)
                        return@intercept true
                    }
                    chain.proceed()
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook daemon deactivateCurrent", t)
            }
        } ?: module.log(Log.WARN, MiPayHceModule.TAG, "Daemon deactivateCurrent(Context, boolean) not resolved")

        // Deactivate specific AID(Context, String)
        daemon.daemonDeactivateByAid?.let { deactivateByAid ->
            try {
                module.hook(deactivateByAid).intercept { chain ->
                    val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                    val aid = chain.getArg(1) as? String
                    if (aid != null && listener.isVirtualCard(aid)) {
                        listener.onCardDeactivated(ctx, aid, ActivationMode.PERSISTENT)
                        if (getActiveRecordAid(ctx, daemon) == aid) {
                            clearActiveRecord(ctx, daemon)
                        }
                        return@intercept true
                    }
                    chain.proceed()
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook daemon deactivateByAid", t)
            }
        } ?: module.log(Log.WARN, MiPayHceModule.TAG, "Daemon deactivateByAid(Context, String) not resolved")

        module.log(Log.INFO, MiPayHceModule.TAG, "Installed InternalDaemonService hooks")
    }

    private fun hookNfcEventMonitorService(
        daemon: HyperOsWalletSchema.DaemonSymbols,
        listener: WalletEventListener
    ) {
        val method = daemon.nfcEventMonitorHasCard
        if (method == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "NfcEventMonitorService hasCard() not resolved")
            return
        }
        try {
            module.hook(method).intercept { chain ->
                if (listener.hasVirtualCards()) {
                    return@intercept true
                }
                chain.proceed()
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed NfcEventMonitorService hasCard hook")
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook NfcEventMonitorService hasCard", t)
        }
    }

    private fun activateSyntheticCard(
        ctx: Context?,
        daemon: HyperOsWalletSchema.DaemonSymbols,
        listener: WalletEventListener,
        aid: String,
        timeMs: Long
    ): Boolean {
        val ok = listener.onCardActivated(ctx, aid, ActivationMode.PERSISTENT)
        if (ok && ctx != null) {
            lastActivatedAidInSync.set(aid)
            saveActiveRecord(ctx, daemon, aid, timeMs)
        }
        return ok
    }

    private fun getBinderContext(binder: Any?, daemon: HyperOsWalletSchema.DaemonSymbols): Context? {
        if (binder == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "InternalDaemonService binder is null")
            return null
        }
        val ref = daemon.daemonBinderContextField?.let {
            ReflectionMatcher.getFieldValue(binder, it) as? WeakReference<*>
        } ?: ReflectionMatcher.getFieldValueByType(
            binder,
            WeakReference::class.java,
            includeSuperclasses = false
        ) as? WeakReference<*>

        val ctx = ref?.get() as? Context
        if (ctx == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to resolve Context from InternalDaemonService binder")
        }
        return ctx
    }

    private fun getActiveRecordAid(context: Context?, daemon: HyperOsWalletSchema.DaemonSymbols): String? {
        if (context == null) return null
        val getInstance = daemon.activateRecordGetInstance ?: return null
        val getAid = daemon.activateRecordGetAid ?: return null
        return try {
            val record = getInstance.invoke(null, context) ?: return null
            getAid.invoke(record) as? String
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveActiveRecord(
        context: Context,
        daemon: HyperOsWalletSchema.DaemonSymbols,
        aid: String,
        timeMs: Long
    ) {
        val getInstance = daemon.activateRecordGetInstance ?: return
        val save = daemon.activateRecordSave ?: return
        try {
            val record = getInstance.invoke(null, context) ?: return
            save.invoke(record, aid, HyperOsSyntheticCardFactory.CARD_TYPE_MIFARE, timeMs)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to save ActivateRecord for $aid", t)
        }
    }

    private fun clearActiveRecord(context: Context, daemon: HyperOsWalletSchema.DaemonSymbols) {
        val getInstance = daemon.activateRecordGetInstance ?: return
        val clear = daemon.activateRecordClear ?: return
        try {
            val record = getInstance.invoke(null, context) ?: return
            clear.invoke(record)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to clear ActivateRecord", t)
        }
    }

    companion object {
        private const val CLASS_CARD_INFO = "com.miui.tsmclient.entity.CardInfo"
    }
}
