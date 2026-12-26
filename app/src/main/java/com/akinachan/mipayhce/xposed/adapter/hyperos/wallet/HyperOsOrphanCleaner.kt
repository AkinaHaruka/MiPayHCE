package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet

import android.content.Context
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.HyperOsSymbols
import com.akinachan.mipayhce.xposed.core.port.ActivationMode
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule

internal class HyperOsOrphanCleaner(
    private val module: XposedModule,
    private val symbols: HyperOsSymbols
) {
    fun cleanup(
        classLoader: ClassLoader,
        context: Context,
        listener: WalletEventListener,
        isDeleted: (String) -> Boolean,
        isDisabledOrDeleted: (String) -> Boolean
    ) {
        gcGeofences(classLoader, context, isDeleted)
        gcCustomTimeRules(classLoader, context, isDeleted)
        gcActiveAndDefaultState(classLoader, context, listener, isDisabledOrDeleted)
    }

    private fun gcGeofences(
        classLoader: ClassLoader,
        context: Context,
        isDeleted: (String) -> Boolean
    ) {
        try {
            val fenceMapClass = classLoader.loadClass("com.miui.tsmclient.geofence.b")
            val loadMethod = fenceMapClass.getDeclaredMethod("k", Context::class.java)
                .apply { isAccessible = true }
            val fenceMapObj = loadMethod.invoke(null, context) ?: return

            val mapField = fenceMapClass.declaredFields.firstOrNull { f ->
                f.name in symbols.geofenceMapFields || Map::class.java.isAssignableFrom(f.type)
            }?.apply { isAccessible = true } ?: return

            val rawMap = mapField.get(fenceMapObj) as? Map<*, *> ?: return
            val deletedAids = rawMap.keys
                .mapNotNull { it as? String }
                .filter(isDeleted)
            if (deletedAids.isEmpty()) return

            val geoManagerClass = classLoader.loadClass("com.miui.tsmclient.geofence.g")
            val geoManager = geoManagerClass.getDeclaredMethod("p").apply { isAccessible = true }.invoke(null)
                ?: return
            val removeByAid = geoManagerClass.getDeclaredMethod("i", String::class.java)
                .apply { isAccessible = true }

            for (aid in deletedAids) {
                try {
                    removeByAid.invoke(geoManager, aid)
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
        classLoader: ClassLoader,
        context: Context,
        listener: WalletEventListener,
        isDisabledOrDeleted: (String) -> Boolean
    ) {
        var needInitSeCards = false
        try {
            val prefClass = classLoader.loadClass(symbols.prefUtilClass)
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")

            val getRfData = prefClass.getDeclaredMethod("h", Context::class.java, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val rfData = getRfData.invoke(null, context, false)
            val defaultAid = rfData?.javaClass?.getDeclaredMethod("getAid")
                ?.apply { isAccessible = true }
                ?.invoke(rfData) as? String

            if (defaultAid != null && isDisabledOrDeleted(defaultAid)) {
                val saveRfData = prefClass.getDeclaredMethod(
                    "v",
                    Context::class.java,
                    cardInfoClass,
                    Boolean::class.javaPrimitiveType
                ).apply { isAccessible = true }
                saveRfData.invoke(null, context, null, false)
                module.log(Log.INFO, MiPayHceModule.TAG, "GC cleared default RF card pref: $defaultAid")
                needInitSeCards = true
            }

            val getString = prefClass.getDeclaredMethod(
                "j",
                Context::class.java,
                String::class.java,
                String::class.java
            ).apply { isAccessible = true }
            val quickAid = getString.invoke(null, context, "key_rf_intelligent_quick_card_aid", null) as? String
            if (quickAid != null && isDisabledOrDeleted(quickAid)) {
                val removeKey = prefClass.getDeclaredMethod("t", Context::class.java, String::class.java)
                    .apply { isAccessible = true }
                removeKey.invoke(null, context, "key_rf_intelligent_quick_card_aid")
                module.log(Log.INFO, MiPayHceModule.TAG, "GC cleared quick pick card pref: $quickAid")
                needInitSeCards = true
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Default card pref GC skipped", t)
        }

        try {
            val recordClass = classLoader.loadClass("com.miui.tsmclient.service.InternalDaemonService\$a")
            val record = recordClass.getDeclaredMethod("f", Context::class.java)
                .apply { isAccessible = true }
                .invoke(null, context)
            val activeAid = record?.let {
                recordClass.getDeclaredMethod("d").apply { isAccessible = true }.invoke(it) as? String
            }
            if (activeAid != null && isDisabledOrDeleted(activeAid)) {
                recordClass.getDeclaredMethod("c").apply { isAccessible = true }.invoke(record)
                listener.onCardDeactivated(context, activeAid, ActivationMode.PERSISTENT)
                module.log(
                    Log.INFO,
                    MiPayHceModule.TAG,
                    "GC cleared ActivateRecord & released default HCE routing: $activeAid"
                )
                needInitSeCards = true
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "ActivateRecord GC skipped", t)
        }

        if (needInitSeCards) {
            try {
                val daemonClass = classLoader.loadClass("com.miui.tsmclient.service.DaemonService")
                val initMethod = daemonClass.getDeclaredMethod("i", Context::class.java)
                    .apply { isAccessible = true }
                initMethod.invoke(null, context)
                module.log(
                    Log.INFO,
                    MiPayHceModule.TAG,
                    "GC triggered INIT_SE_CARDS after HCE card removal/disable"
                )
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "GC failed to trigger INIT_SE_CARDS", t)
            }
        }
    }
}
