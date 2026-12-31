package com.akinachan.mipayhce.xposed.adapter.miui14.wallet.kit

import android.content.Context
import android.os.Bundle
import android.util.Log
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.miui14.resolve.Miui14HciSymbols
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.ui.Miui14SwitchCardBridge
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import com.akinachan.mipayhce.xposed.core.port.TransactionResultData
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule

/**
 * Constructs and inspects MIUI 14 `HciEventInfo` instances without hardcoded obfuscated field
 * or method names.
 */
internal class Miui14HciEventFactory(
    private val module: XposedModule,
    private val symbols: Miui14HciSymbols,
    private val bridge: Miui14SwitchCardBridge
) {
    fun buildSyntheticHciEventInfo(
        ctx: Context?,
        listener: WalletEventListener,
        req: TransactionResultData
    ): Any? {
        val typeEnumClass = symbols.hciTypeEnumClass ?: return null
        val nonTxEnum = typeEnumClass.enumConstants
            ?.firstOrNull { (it as? Enum<*>)?.name == "NonTransaction" }
            ?: return null

        val amountFen = if (req.hasAmount) bridge.clampIntFen(req.amountFen) else 0
        val balanceFen = (req.currentBalanceFen ?: listener.getBalanceOverlay(req.cardId)?.balanceFen)
            ?.let(bridge::clampIntFen)
            ?: 0

        return try {
            // Prefer the 5-arg constructor (aid, time, amount, balance, isBank) so obfuscated
            // time/amount/balance fields are populated cleanly, then override the type enum field.
            val instance = symbols.hciFiveArgCtor?.let { ctor ->
                val obj = ctor.newInstance(
                    req.cardId,
                    System.currentTimeMillis(),
                    amountFen,
                    balanceFen,
                    false
                )
                symbols.hciTypeEnumField?.let { typeField ->
                    ReflectionMatcher.setFieldValue(obj, typeField, nonTxEnum)
                }
                obj
            } ?: symbols.hciTwoArgCtor?.newInstance(req.cardId, nonTxEnum)
                ?: return null

            val setSuccess = symbols.hciSetSuccess
            if (setSuccess != null) {
                setSuccess.invoke(instance, req.success)
            } else {
                symbols.hciSuccessField?.let { ReflectionMatcher.setFieldValue(instance, it, req.success) }
            }

            val statusText = req.message.ifBlank {
                if (ctx != null) bridge.defaultTransactionStatus(ctx, req.success) else ""
            }
            symbols.hciSetDescription?.invoke(instance, statusText)

            val extra = Bundle().apply {
                putBoolean(KIT_EXTRA_SYNTHETIC_TX, true)
                putBoolean(KIT_EXTRA_SUCCESS, req.success)
                putBoolean(KIT_EXTRA_HAS_AMOUNT, req.hasAmount)
                putLong(KIT_EXTRA_AMOUNT_FEN, req.amountFen)
                putString(KIT_EXTRA_MESSAGE, req.message)
            }
            symbols.hciSetExtra?.invoke(instance, extra)
            instance
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "MIUI 14 TsmKit: failed to construct HciEventInfo", t)
            null
        }
    }

    fun getAid(hciEventInfo: Any?): String? {
        if (hciEventInfo == null) return null
        symbols.hciGetAid?.let { getter ->
            (ReflectionMatcher.invokeMethod(hciEventInfo, getter) as? String)?.let { return it }
        }
        return null
    }

    fun isSuccess(hciEventInfo: Any?): Boolean {
        if (hciEventInfo == null) return false
        symbols.hciIsSuccess?.let { getter ->
            (ReflectionMatcher.invokeMethod(hciEventInfo, getter) as? Boolean)?.let { return it }
        }
        symbols.hciSuccessField?.let { field ->
            (ReflectionMatcher.getFieldValue(hciEventInfo, field) as? Boolean)?.let { return it }
        }
        return false
    }

    fun getDescription(hciEventInfo: Any?): String? {
        if (hciEventInfo == null) return null
        val getter = symbols.hciGetDescription ?: return null
        return ReflectionMatcher.invokeMethod(hciEventInfo, getter) as? String
    }

    fun extractKitMeta(hciEventInfo: Any?, aid: String): TransactionResultData? {
        if (hciEventInfo == null) return null
        val getExtra = symbols.hciGetExtra ?: return null
        val bundle = ReflectionMatcher.invokeMethod(hciEventInfo, getExtra) as? Bundle ?: return null
        if (!bundle.getBoolean(KIT_EXTRA_SYNTHETIC_TX, false)) {
            return null
        }
        return TransactionResultData(
            cardId = aid,
            success = bundle.getBoolean(KIT_EXTRA_SUCCESS, isSuccess(hciEventInfo)),
            hasAmount = bundle.getBoolean(KIT_EXTRA_HAS_AMOUNT, false),
            amountFen = bundle.getLong(KIT_EXTRA_AMOUNT_FEN, 0L),
            message = bundle.getString(KIT_EXTRA_MESSAGE).orEmpty()
        )
    }

    companion object {
        private const val KIT_EXTRA_SYNTHETIC_TX = "kit_synthetic_tx"
        private const val KIT_EXTRA_SUCCESS = "kit_success"
        private const val KIT_EXTRA_HAS_AMOUNT = "kit_has_amount"
        private const val KIT_EXTRA_AMOUNT_FEN = "kit_amount_fen"
        private const val KIT_EXTRA_MESSAGE = "kit_message"
    }
}
