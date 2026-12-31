package com.akinachan.mipayhce.xposed.adapter.miui14.wallet.ui

import android.app.Activity
import android.content.Context
import android.view.View
import com.akinachan.mipayhce.xposed.adapter.miui14.resolve.Miui14SwitchCardSymbols
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import java.util.Locale

/**
 * Clean typed facade over MIUI 14 `SwitchCardFragment`, `StackItem`, `CardStackLayout`, and
 * resource-ID-based view lookups (zero hardcoded obfuscated field or method names).
 */
internal class Miui14SwitchCardBridge(private val symbols: Miui14SwitchCardSymbols) {

    fun getRootView(fragment: Any?): View? {
        if (fragment == null) return null
        return invokeNoArg(fragment, "getView") as? View
    }

    fun findViewByResName(rootView: View?, resName: String): View? {
        if (rootView == null) return null
        val ctx = rootView.context ?: return null
        val id = resId(ctx, resName, "id")
        return if (id != 0) rootView.findViewById(id) else null
    }

    fun getCardStack(fragment: Any?): Any? {
        if (fragment == null) return null
        val field = symbols.cardStackField ?: return null
        return ReflectionMatcher.getFieldValue(fragment, field)
    }

    fun getTopSlideView(fragment: Any?): View? {
        if (fragment == null) return null
        val field = symbols.topSlideViewField ?: return null
        return ReflectionMatcher.getFieldValue(fragment, field) as? View
    }

    fun getActiveStackItem(fragment: Any?): Any? {
        if (fragment == null) return null
        val field = symbols.activeStackItemField ?: return null
        return ReflectionMatcher.getFieldValue(fragment, field)
    }

    fun getActiveCardInfo(fragment: Any?): Any? = extractCardInfo(getActiveStackItem(fragment))

    fun getStackList(fragment: Any?): List<*>? {
        if (fragment == null) return null
        val field = symbols.stackListField ?: return null
        return ReflectionMatcher.getFieldValue(fragment, field) as? List<*>
    }

    fun extractCardInfo(stackItem: Any?): Any? {
        if (stackItem == null) return null
        symbols.stackItemGetCardInfo?.let { getter ->
            ReflectionMatcher.invokeMethod(stackItem, getter)?.let { return it }
        }
        symbols.stackItemCardInfoField?.let { field ->
            ReflectionMatcher.getFieldValue(stackItem, field)?.let { return it }
        }
        return null
    }

    fun isShowingResult(fragment: Any?): Boolean {
        if (fragment == null) return false
        val field = symbols.showingResultField ?: return false
        return (ReflectionMatcher.getFieldValue(fragment, field) as? Boolean) == true
    }

    fun isCardStackPoppedUp(cardStack: Any?): Boolean {
        if (cardStack == null) return false
        val method = symbols.cardStackIsPoppedUp ?: return false
        return (ReflectionMatcher.invokeMethod(cardStack, method) as? Boolean) == true
    }

    fun getCardStackBottomY(cardStack: Any?): Float? {
        if (cardStack == null) return null
        val method = ReflectionMatcher.findMethodByName(cardStack.javaClass, "getTopCardContentBottomY")
            ?: return null
        return ReflectionMatcher.invokeMethod(cardStack, method) as? Float
    }

    fun isFlipTinyScreen(fragment: Any?): Boolean {
        if (fragment == null) return false
        val method = symbols.isFlipTinyScreen ?: return false
        return (ReflectionMatcher.invokeMethod(fragment, method) as? Boolean) == true
    }

    fun resolveFragmentContext(fragment: Any?, fallbackContext: Context? = null): Context? {
        if (fragment == null) return fallbackContext
        (invokeNoArg(fragment, "getContext") as? Context)?.let { return it }
        (invokeNoArg(fragment, "getActivity") as? Context)?.let { return it }
        getRootView(fragment)?.context?.let { return it }
        return fallbackContext
    }

    fun isFragmentViewReady(fragment: Any): Boolean {
        val added = (invokeNoArg(fragment, "isAdded") as? Boolean) == true
        val view = getRootView(fragment)
        val activity = invokeNoArg(fragment, "getActivity") as? Activity
        return added && view != null && activity != null && !activity.isFinishing && !activity.isDestroyed
    }

    fun isFragmentForegroundActive(fragment: Any): Boolean {
        if (!isFragmentViewReady(fragment)) return false
        return (invokeNoArg(fragment, "isResumed") as? Boolean) == true
    }

    fun stackListContainsAid(fragment: Any, targetAid: String): Boolean {
        val stackList = getStackList(fragment) ?: return false
        for (item in stackList) {
            val cardInfo = extractCardInfo(item) ?: continue
            val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
            if (aid == targetAid) return true
        }
        return false
    }

    fun formatBalanceReminder(ctx: Context, balanceFen: Long): String {
        val res = resId(ctx, "trans_card_balance_reminder_content", "string")
        if (res != 0) {
            try {
                return ctx.getString(res, balanceFen / 100.0)
            } catch (_: Throwable) {
            }
        }
        return String.format(Locale.US, "¥%.2f", balanceFen / 100.0)
    }

    fun formatSimpleSwipeBalance(ctx: Context, balanceFen: Long): String {
        val yuanStr = formatYuan(balanceFen)
        val res = resId(ctx, "simple_card_swiping_status_content_balance", "string")
        if (res != 0) {
            try {
                return ctx.getString(res, yuanStr)
            } catch (_: Throwable) {
            }
        }
        return "¥$yuanStr"
    }

    fun defaultTransactionStatus(ctx: Context, success: Boolean): String {
        val name = if (success) "transaction_status_success" else "transaction_status_failure"
        val fallback = if (success) "Success" else "Failed"
        return getStringOrFallback(ctx, name, fallback)
    }

    fun getStringOrFallback(ctx: Context, name: String, fallback: String): String {
        val id = resId(ctx, name, "string")
        if (id == 0) return fallback
        return try {
            ctx.getString(id)
        } catch (_: Throwable) {
            fallback
        }
    }

    fun getDimension(ctx: Context, name: String): Float {
        val id = resId(ctx, name, "dimen")
        if (id == 0) return 0f
        return try {
            ctx.resources.getDimension(id)
        } catch (_: Throwable) {
            0f
        }
    }

    fun resId(ctx: Context, name: String, defType: String): Int {
        return try {
            ctx.resources.getIdentifier(name, defType, ctx.packageName)
        } catch (_: Throwable) {
            0
        }
    }

    fun formatYuan(fen: Long): String = String.format(Locale.US, "%.2f", fen / 100.0)

    fun clampIntFen(fen: Long): Int =
        fen.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

    private fun invokeNoArg(target: Any, methodName: String): Any? {
        val method = ReflectionMatcher.findMethodByName(target.javaClass, methodName) ?: return null
        return ReflectionMatcher.invokeMethod(target, method)
    }
}
