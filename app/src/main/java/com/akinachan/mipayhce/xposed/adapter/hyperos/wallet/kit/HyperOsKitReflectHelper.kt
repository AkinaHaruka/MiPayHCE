package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet.kit

import android.app.Activity
import android.content.Context
import android.view.View
import com.akinachan.mipayhce.xposed.adapter.hyperos.HyperOsSymbols
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Locale

internal class HyperOsKitReflectHelper(private val symbols: HyperOsSymbols) {

    fun extractCardInfo(stackItem: Any?): Any? {
        if (stackItem == null) return null
        return try {
            findMethod(stackItem.javaClass, "a")?.invoke(stackItem)
        } catch (_: Throwable) {
            null
        } ?: getFieldAny(stackItem, symbols.stackItemCardFields)
    }

    fun resolveOuterFragment(listener: Any, fragmentClass: Class<*>): Any? {
        var cls: Class<*>? = listener.javaClass
        while (cls != null) {
            for (field in cls.declaredFields) {
                if (fragmentClass.isAssignableFrom(field.type)) {
                    try {
                        field.isAccessible = true
                        return field.get(listener)
                    } catch (_: Throwable) {
                    }
                }
            }
            cls = cls.superclass
        }
        return null
    }

    fun resolveFragmentContext(fragment: Any?, fallbackContext: Context?): Context? {
        if (fragment == null) return fallbackContext
        (invokeNoArg(fragment, "getContext") as? Context)?.let { return it }
        (invokeNoArg(fragment, "getActivity") as? Context)?.let { return it }
        (getFieldAny(fragment, symbols.fragmentAppContextFields) as? Context)?.let { return it }
        return fallbackContext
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
        val stackList = getFieldAny(fragment, symbols.stackListFields) as? List<*> ?: return false
        for (item in stackList) {
            val cardInfo = extractCardInfo(item) ?: continue
            val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
            if (aid == targetAid) return true
        }
        return false
    }

    fun isCardStackPoppedUp(cardStack: Any): Boolean {
        return try {
            (findMethod(cardStack.javaClass, "I")?.invoke(cardStack) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    fun invokeCardStackBottomY(cardStack: Any): Float? {
        return try {
            findMethod(cardStack.javaClass, "getTopCardContentBottomY")?.invoke(cardStack) as? Float
        } catch (_: Throwable) {
            null
        }
    }

    fun invokeIsFlipTinyScreen(fragment: Any): Boolean {
        return try {
            (findMethod(fragment.javaClass, symbols.isFlipTinyScreenMethod)?.invoke(fragment) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    fun invokeHciGetAid(hciEventInfo: Any?): String? {
        if (hciEventInfo == null) return null
        return try {
            findMethod(hciEventInfo.javaClass, "e")?.invoke(hciEventInfo) as? String
        } catch (_: Throwable) {
            null
        } ?: (getFieldAny(hciEventInfo, listOf("a", "f11317a", "f11109a")) as? String)
    }

    fun invokeHciIsSuccess(hciEventInfo: Any?): Boolean {
        if (hciEventInfo == null) return false
        return try {
            (findMethod(hciEventInfo.javaClass, "i")?.invoke(hciEventInfo) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    fun invokeHciGetDescription(hciEventInfo: Any?): String? {
        if (hciEventInfo == null) return null
        return try {
            findMethod(hciEventInfo.javaClass, "b")?.invoke(hciEventInfo) as? String
        } catch (_: Throwable) {
            null
        }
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
        var cur: Class<*>? = cls
        while (cur != null) {
            try {
                return cur.getDeclaredMethod(name, *params).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                cur = cur.superclass
            }
        }
        return null
    }

    fun findField(cls: Class<*>, names: List<String>): Field? {
        for (name in names) {
            var cur: Class<*>? = cls
            while (cur != null) {
                try {
                    return cur.getDeclaredField(name).apply { isAccessible = true }
                } catch (_: NoSuchFieldException) {
                    cur = cur.superclass
                }
            }
        }
        return null
    }

    fun getFieldAny(target: Any?, names: List<String>): Any? {
        if (target == null) return null
        val field = findField(target.javaClass, names) ?: return null
        return try {
            field.get(target)
        } catch (_: Throwable) {
            null
        }
    }

    fun getBooleanFieldAny(target: Any?, names: List<String>): Boolean {
        return (getFieldAny(target, names) as? Boolean) == true
    }

    fun setFieldAny(target: Any, names: List<String>, value: Any?): Boolean {
        val field = findField(target.javaClass, names) ?: return false
        return try {
            field.set(target, value)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
