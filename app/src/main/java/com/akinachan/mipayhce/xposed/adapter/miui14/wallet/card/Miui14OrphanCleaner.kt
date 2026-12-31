package com.akinachan.mipayhce.xposed.adapter.miui14.wallet.card

import android.content.Context
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.miui14.resolve.Miui14DaemonSymbols
import com.akinachan.mipayhce.xposed.adapter.miui14.resolve.Miui14OrphanSymbols
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.daemon.Miui14ActivateRecordBridge
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import com.akinachan.mipayhce.xposed.core.port.ActivationMode
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule

internal class Miui14OrphanCleaner(
    private val module: XposedModule,
    private val orphanSymbols: Miui14OrphanSymbols,
    private val daemonSymbols: Miui14DaemonSymbols,
    private val activateRecordBridge: Miui14ActivateRecordBridge
) {
    fun cleanup(
        classLoader: ClassLoader,
        context: Context,
        listener: WalletEventListener,
        isDeleted: (String) -> Boolean,
        isDisabledOrDeleted: (String) -> Boolean
    ) {
        gcGeofences(context, isDeleted)
        gcCustomTimeRules(classLoader, context, isDeleted)
        gcActiveAndDefaultState(context, listener, isDisabledOrDeleted)
    }

    private fun gcGeofences(context: Context, isDeleted: (String) -> Boolean) {
        val loadMethod = orphanSymbols.fenceMapLoad ?: return
        val mapField = orphanSymbols.fenceMapField ?: return
        val geoGetInstance = orphanSymbols.geofencingClientGetInstance ?: return
        val geoRemoveByAid = orphanSymbols.geofencingClientRemoveByAid ?: return

        try {
            val fenceMapObj = ReflectionMatcher.invokeMethod(null, loadMethod, context) ?: return
            val rawMap = ReflectionMatcher.getFieldValue(fenceMapObj, mapField) as? Map<*, *> ?: return
            val deletedAids = rawMap.keys
                .mapNotNull { it as? String }
                .filter(isDeleted)
            if (deletedAids.isEmpty()) return

            val geoManager = ReflectionMatcher.invokeMethod(null, geoGetInstance) ?: return
            for (aid in deletedAids) {
                try {
                    geoRemoveByAid.invoke(geoManager, aid)
                    module.log(Log.INFO, MiPayHceModule.TAG, "MIUI 14 GC geofences for deleted HCE card: $aid")
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "Failed to GC geofences for $aid", t)
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 geofence GC skipped", t)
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
                    module.log(Log.INFO, MiPayHceModule.TAG, "MIUI 14 GC custom time rule for deleted HCE card: $aid")
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "Failed to GC custom time rule for $aid", t)
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 custom time rule GC skipped", t)
        }
    }

    private fun gcActiveAndDefaultState(
        context: Context,
        listener: WalletEventListener,
        isDisabledOrDeleted: (String) -> Boolean
    ) {
        var needInitSeCards = false

        try {
            val getRfData = orphanSymbols.prefUtilsGetRfData
            val saveRfData = orphanSymbols.prefUtilsSaveRfData
            if (getRfData != null && saveRfData != null) {
                val rfData = ReflectionMatcher.invokeMethod(null, getRfData, context, false)
                val defaultAid = rfData?.let { data ->
                    ReflectionMatcher.findMethodByName(data.javaClass, "getAid")
                        ?.let { ReflectionMatcher.invokeMethod(data, it) as? String }
                }
                if (defaultAid != null && isDisabledOrDeleted(defaultAid)) {
                    saveRfData.invoke(null, context, null, false)
                    module.log(Log.INFO, MiPayHceModule.TAG, "MIUI 14 GC cleared default RF card pref: $defaultAid")
                    needInitSeCards = true
                }
            }

            val getString = orphanSymbols.prefUtilsGetString
            val removeKey = orphanSymbols.prefUtilsRemoveKey
            if (getString != null && removeKey != null) {
                val quickAid = ReflectionMatcher.invokeMethod(
                    null,
                    getString,
                    context,
                    KEY_QUICK_PICK_CARD_AID,
                    null
                ) as? String
                if (quickAid != null && isDisabledOrDeleted(quickAid)) {
                    removeKey.invoke(null, context, KEY_QUICK_PICK_CARD_AID)
                    module.log(Log.INFO, MiPayHceModule.TAG, "MIUI 14 GC cleared quick pick card pref: $quickAid")
                    needInitSeCards = true
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 default card pref GC skipped", t)
        }

        try {
            val activeAid = activateRecordBridge.getActiveAid(context)
            if (activeAid != null && isDisabledOrDeleted(activeAid)) {
                activateRecordBridge.clear(context)
                listener.onCardDeactivated(context, activeAid, ActivationMode.PERSISTENT)
                module.log(
                    Log.INFO,
                    MiPayHceModule.TAG,
                    "MIUI 14 GC cleared ActivateRecord & released default HCE routing: $activeAid"
                )
                needInitSeCards = true
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 ActivateRecord GC skipped", t)
        }

        if (needInitSeCards) {
            val initSeBundle = daemonSymbols.daemonInitSeCardsWithBundle
            if (initSeBundle != null) {
                try {
                    initSeBundle.invoke(null, context, null)
                    module.log(
                        Log.INFO,
                        MiPayHceModule.TAG,
                        "MIUI 14 GC triggered INIT_SE_CARDS after HCE card removal/disable"
                    )
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 GC failed to trigger INIT_SE_CARDS", t)
                }
            }
        }
    }

    companion object {
        private const val KEY_QUICK_PICK_CARD_AID = "key_rf_intelligent_quick_card_aid"
    }
}
