package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet

import android.content.Context
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsWalletSchema
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import com.akinachan.mipayhce.xposed.core.port.ActivationMode
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule

internal class HyperOsOrphanCleaner(
    private val module: XposedModule
) {
    fun cleanup(
        classLoader: ClassLoader,
        context: Context,
        schema: HyperOsWalletSchema,
        listener: WalletEventListener,
        isDeleted: (String) -> Boolean,
        isDisabledOrDeleted: (String) -> Boolean
    ) {
        gcGeofences(context, schema.orphan, isDeleted)
        gcCustomTimeRules(classLoader, context, isDeleted)
        gcActiveAndDefaultState(context, schema.orphan, schema.daemon, listener, isDisabledOrDeleted)
    }

    private fun gcGeofences(
        context: Context,
        orphan: HyperOsWalletSchema.OrphanSymbols,
        isDeleted: (String) -> Boolean
    ) {
        val loadMethod = orphan.fenceMapLoad ?: return
        val mapField = orphan.fenceMapField ?: return
        val geoGetInstance = orphan.geofencingClientGetInstance ?: return
        val geoRemoveByAid = orphan.geofencingClientRemoveByAid ?: return

        try {
            val fenceMapObj = loadMethod.invoke(null, context) ?: return
            val rawMap = ReflectionMatcher.getFieldValue(fenceMapObj, mapField) as? Map<*, *> ?: return
            val deletedAids = rawMap.keys
                .mapNotNull { it as? String }
                .filter(isDeleted)
            if (deletedAids.isEmpty()) return

            val geoManager = geoGetInstance.invoke(null) ?: return
            for (aid in deletedAids) {
                try {
                    geoRemoveByAid.invoke(geoManager, aid)
                    module.log(Log.INFO, MiPayHceModule.TAG, "GC geofences for deleted HCE card: $aid")
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "Failed to GC geofences for $aid", t)
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Geofence GC skipped", t)
        }
    }

    private fun gcCustomTimeRules(
        classLoader: ClassLoader,
        context: Context,
        isDeleted: (String) -> Boolean
    ) {
        try {
            val mgrClass = classLoader.loadClass("com.miui.tsmclient.entity.RfCardsCustomTimeManager")
            val mgr = mgrClass.getDeclaredMethod("getInstance", Context::class.java)
                .apply { isAccessible = true }
                .invoke(null, context) ?: return
            val cardsMap = mgrClass.getDeclaredMethod("getCustomTimeCards")
                .apply { isAccessible = true }
                .invoke(mgr) as? Map<*, *> ?: return
            val deletedAids = cardsMap.keys
                .mapNotNull { it as? String }
                .filter(isDeleted)
            if (deletedAids.isEmpty()) return

            val deleteMethod = mgrClass.getDeclaredMethod("delete", String::class.java)
                .apply { isAccessible = true }
            for (aid in deletedAids) {
                try {
                    deleteMethod.invoke(mgr, aid)
                    module.log(Log.INFO, MiPayHceModule.TAG, "GC custom time rule for deleted HCE card: $aid")
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "Failed to GC custom time rule for $aid", t)
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Custom time rule GC skipped", t)
        }
    }

    private fun gcActiveAndDefaultState(
        context: Context,
        orphan: HyperOsWalletSchema.OrphanSymbols,
        daemon: HyperOsWalletSchema.DaemonSymbols,
        listener: WalletEventListener,
        isDisabledOrDeleted: (String) -> Boolean
    ) {
        var needInitSeCards = false

        try {
            val getRfData = orphan.prefGetRfData
            val saveRfData = orphan.prefSaveRfData
            if (getRfData != null && saveRfData != null) {
                val rfData = getRfData.invoke(null, context, false)
                val defaultAid = rfData?.let {
                    ReflectionMatcher.findMethodByName(it.javaClass, "getAid")
                        ?.invoke(it) as? String
                }
                if (defaultAid != null && isDisabledOrDeleted(defaultAid)) {
                    saveRfData.invoke(null, context, null, false)
                    module.log(Log.INFO, MiPayHceModule.TAG, "GC cleared default RF card pref: $defaultAid")
                    needInitSeCards = true
                }
            }

            val getString = orphan.prefGetString
            val removeKey = orphan.prefRemoveKey
            if (getString != null && removeKey != null) {
                val quickAid = getString.invoke(
                    null,
                    context,
                    "key_rf_intelligent_quick_card_aid",
                    null
                ) as? String
                if (quickAid != null && isDisabledOrDeleted(quickAid)) {
                    removeKey.invoke(null, context, "key_rf_intelligent_quick_card_aid")
                    module.log(Log.INFO, MiPayHceModule.TAG, "GC cleared quick pick card pref: $quickAid")
                    needInitSeCards = true
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Default card pref GC skipped", t)
        }

        try {
            val getInstance = daemon.activateRecordGetInstance
            val getAid = daemon.activateRecordGetAid
            val clear = daemon.activateRecordClear
            if (getInstance != null && getAid != null && clear != null) {
                val record = getInstance.invoke(null, context)
                val activeAid = record?.let { getAid.invoke(it) as? String }
                if (activeAid != null && isDisabledOrDeleted(activeAid)) {
                    clear.invoke(record)
                    listener.onCardDeactivated(context, activeAid, ActivationMode.PERSISTENT)
                    module.log(
                        Log.INFO,
                        MiPayHceModule.TAG,
                        "GC cleared ActivateRecord & released default HCE routing: $activeAid"
                    )
                    needInitSeCards = true
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "ActivateRecord GC skipped", t)
        }

        if (needInitSeCards) {
            val initMethod = daemon.daemonServiceInitSeCards
            if (initMethod != null) {
                try {
                    if (initMethod.parameterCount == 2) {
                        initMethod.invoke(null, context, null)
                    } else {
                        initMethod.invoke(null, context)
                    }
                    module.log(
                        Log.INFO,
                        MiPayHceModule.TAG,
                        "GC triggered INIT_SE_CARDS after HCE card removal/disable"
                    )
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "GC failed to trigger INIT_SE_CARDS", t)
                }
            } else {
                module.log(Log.WARN, MiPayHceModule.TAG, "GC skipped INIT_SE_CARDS: DaemonService method not resolved")
            }
        }
    }
}
