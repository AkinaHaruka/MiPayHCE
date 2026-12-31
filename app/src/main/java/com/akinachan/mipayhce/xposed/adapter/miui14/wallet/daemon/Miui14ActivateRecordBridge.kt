package com.akinachan.mipayhce.xposed.adapter.miui14.wallet.daemon

import android.content.Context
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.miui14.resolve.Miui14DaemonSymbols
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.card.Miui14SyntheticCardFactory
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import io.github.libxposed.api.XposedModule

/**
 * Encapsulates access to `InternalDaemonService`'s `ActivateRecord` singleton via dynamically
 * resolved symbols (zero hardcoded obfuscated method or field names).
 */
internal class Miui14ActivateRecordBridge(
    private val module: XposedModule,
    private val symbols: Miui14DaemonSymbols
) {
    fun getActiveAid(context: Context?): String? {
        if (context == null) return null
        val record = getRecordInstance(context) ?: return null
        val getAid = symbols.activateRecordGetAid
        if (getAid != null) {
            return ReflectionMatcher.invokeMethod(record, getAid) as? String
        }
        val aidField = symbols.activateRecordAidField
        if (aidField != null) {
            return ReflectionMatcher.getFieldValue(record, aidField) as? String
        }
        return null
    }

    fun save(context: Context, aid: String, timeMs: Long) {
        val saveMethod = symbols.activateRecordSave ?: return
        val record = getRecordInstance(context) ?: return
        try {
            saveMethod.invoke(record, aid, Miui14SyntheticCardFactory.CARD_TYPE_MIFARE, timeMs)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14: Failed to save ActivateRecord for $aid", t)
        }
    }

    fun clear(context: Context) {
        val clearMethod = symbols.activateRecordClear ?: return
        val record = getRecordInstance(context) ?: return
        try {
            clearMethod.invoke(record)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14: Failed to clear ActivateRecord", t)
        }
    }

    private fun getRecordInstance(context: Context): Any? {
        val getInstance = symbols.activateRecordGetInstance ?: return null
        return ReflectionMatcher.invokeMethod(null, getInstance, context)
    }
}
