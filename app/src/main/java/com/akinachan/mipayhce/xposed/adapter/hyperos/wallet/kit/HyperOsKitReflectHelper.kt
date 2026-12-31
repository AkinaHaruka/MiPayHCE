package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet.kit

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.View
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsWalletSchema
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import java.lang.reflect.Method
import java.util.Locale

internal class HyperOsKitReflectHelper {

    @Volatile
    var schema: HyperOsWalletSchema = HyperOsWalletSchema.EMPTY

    fun extractCardInfo(stackItem: Any?): Any? {
        if (stackItem == null) return null
        val qs = schema.quickSwipe
        qs.stackItemCardGetter?.let { getter ->
            ReflectionMatcher.invokeMethod(stackItem, getter)?.let { return it }
        }
        qs.stackItemCardField?.let { field ->
            ReflectionMatcher.getFieldValue(stackItem, field)?.let { return it }
        }
        return null
    }

    fun getActiveStackItem(fragment: Any?): Any? {
        if (fragment == null) return null
        val field = schema.quickSwipe.activeStackItemField ?: return null
        return ReflectionMatcher.getFieldValue(fragment, field)
    }

    fun getStackList(fragment: Any?): List<*>? {
        if (fragment == null) return null
        val field = schema.quickSwipe.stackListField ?: return null
        return ReflectionMatcher.getFieldValue(fragment, field) as? List<*>
    }

    fun getCardStackView(fragment: Any?): Any? {
        if (fragment == null) return null
        val field = schema.quickSwipe.cardStackViewField ?: return null
        return ReflectionMatcher.getFieldValue(fragment, field)
    }

    fun getTopSlideView(fragment: Any?): View? {
        if (fragment == null) return null
        val field = schema.quickSwipe.topSlideViewField ?: return null
        return ReflectionMatcher.getFieldValue(fragment, field) as? View
    }

    fun isShowingResult(fragment: Any?): Boolean {
        if (fragment == null) return false
        val field = schema.quickSwipe.showingResultField ?: return false
        return (ReflectionMatcher.getFieldValue(fragment, field) as? Boolean) == true
    }

    fun isPaying(fragment: Any?): Boolean {
        if (fragment == null) return false
        val field = schema.quickSwipe.payingFlagField ?: return false
        return (ReflectionMatcher.getFieldValue(fragment, field) as? Boolean) == true
    }

    fun resolveOuterFragment(listener: Any, fragmentClass: Class<*>): Any? {
        return ReflectionMatcher.getFieldValueByType(
            target = listener,
            fieldType = fragmentClass,
            exact = false,
            includeSuperclasses = true
        )
    }

    fun resolveFragmentContext(fragment: Any?, fallbackContext: Context?): Context? {
        if (fragment == null) return fallbackContext
        (invokeNoArg(fragment, "getContext") as? Context)?.let { return it }
        (invokeNoArg(fragment, "getActivity") as? Context)?.let { return it }
        val contextFields = ReflectionMatcher.findFieldsByType(
            clazz = fragment.javaClass,
            fieldType = Context::class.java,
            exact = false,
            isStatic = false,
            includeSuperclasses = true
        )
        for (field in contextFields) {
            val value = ReflectionMatcher.getFieldValue(fragment, field) as? Context
            if (value != null) return value
        }
        return fallbackContext
    }

    fun getFragmentRootView(fragment: Any?): View? {
        if (fragment == null) return null
        return invokeNoArg(fragment, "getView") as? View
    }

    fun findFragmentViewById(fragment: Any?, fallbackContext: Context?, idName: String): View? {
        val rootView = getFragmentRootView(fragment) ?: return null
        val ctx = resolveFragmentContext(fragment, fallbackContext) ?: rootView.context
        val id = resId(ctx, idName, "id")
        return if (id != 0) rootView.findViewById(id) else null
    }

    fun isFragmentViewReady(fragment: Any): Boolean {
        val added = (invokeNoArg(fragment, "isAdded") as? Boolean) == true
        val view = invokeNoArg(fragment, "getView") as? View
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

    fun isCardStackPoppedUp(cardStack: Any): Boolean {
        val method = schema.quickSwipe.cardStackIsPoppedUp ?: return false
        return (ReflectionMatcher.invokeMethod(cardStack, method) as? Boolean) == true
    }

    fun invokeCardStackBottomY(cardStack: Any): Float? {
        return try {
            findMethod(cardStack.javaClass, "getTopCardContentBottomY")?.invoke(cardStack) as? Float
        } catch (_: Throwable) {
            null
        }
    }

    fun invokeIsFlipTinyScreen(fragment: Any): Boolean {
        val method = schema.quickSwipe.isFlipTinyScreen ?: return false
        return (ReflectionMatcher.invokeMethod(fragment, method) as? Boolean) == true
    }

    fun invokeHciGetAid(hciEventInfo: Any?): String? {
        if (hciEventInfo == null) return null
        val hci = schema.hci
        hci.hciGetAid?.let { m ->
            (ReflectionMatcher.invokeMethod(hciEventInfo, m) as? String)?.let { return it }
        }
        hci.hciAidField?.let { f ->
            (ReflectionMatcher.getFieldValue(hciEventInfo, f) as? String)?.let { return it }
        }
        return null
    }

    fun invokeHciIsSuccess(hciEventInfo: Any?): Boolean {
        if (hciEventInfo == null) return false
        val hci = schema.hci
        hci.hciIsSuccess?.let { m ->
            (ReflectionMatcher.invokeMethod(hciEventInfo, m) as? Boolean)?.let { return it }
        }
        hci.hciIsSuccessField?.let { f ->
            return (ReflectionMatcher.getFieldValue(hciEventInfo, f) as? Boolean) == true
        }
        return false
    }

    fun invokeHciGetDescription(hciEventInfo: Any?): String? {
        if (hciEventInfo == null) return null
        val hci = schema.hci
        hci.hciGetDescription?.let { m ->
            (ReflectionMatcher.invokeMethod(hciEventInfo, m) as? String)?.let { return it }
        }
        hci.hciDescriptionField?.let { f ->
            return ReflectionMatcher.getFieldValue(hciEventInfo, f) as? String
        }
        return null
    }

    fun invokeHciGetExtra(hciEventInfo: Any?): Bundle? {
        if (hciEventInfo == null) return null
        val method = schema.hci.hciGetExtra ?: return null
        return ReflectionMatcher.invokeMethod(hciEventInfo, method) as? Bundle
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

    fun invokeNoArg(target: Any, methodName: String): Any? {
        return try {
            findMethod(target.javaClass, methodName)?.invoke(target)
        } catch (_: Throwable) {
            null
        }
    }

    fun findMethod(cls: Class<*>, name: String, vararg params: Class<*>): Method? {
        return ReflectionMatcher.findMethodByName(cls, name, *params)
    }
}
