package com.akinachan.mipayhce.xposed.adapter.miui14.wallet.kit

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Parcelable
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import android.widget.TextView
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.miui14.resolve.Miui14OptionalSimpleSwipeSymbols
import com.akinachan.mipayhce.xposed.adapter.miui14.resolve.Miui14SwitchCardSymbols
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.card.Miui14SyntheticCardFactory
import com.akinachan.mipayhce.xposed.adapter.miui14.wallet.ui.Miui14SwitchCardBridge
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.core.port.TransactionResultData
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ConcurrentHashMap

internal class Miui14KitTransactionController(
    private val module: XposedModule,
    private val switchCardSymbols: Miui14SwitchCardSymbols,
    private val optionalSimpleSwipe: Miui14OptionalSimpleSwipeSymbols?,
    private val bridge: Miui14SwitchCardBridge,
    private val hciFactory: Miui14HciEventFactory,
    private val appContextProvider: () -> Context?,
    private val hostClassLoaderProvider: () -> ClassLoader?,
    private val activeFragmentProvider: () -> Any?
) {
    private val pendingForegroundResults = ConcurrentHashMap<String, TransactionResultData>()

    fun install(listener: WalletEventListener) {
        hookShowHciResult(listener)
        hookOptionalSimpleSwipeNotification(listener)
    }

    fun showTransactionResultUi(
        listener: WalletEventListener,
        result: TransactionResultData
    ): Boolean {
        val classLoader = hostClassLoaderProvider() ?: return false
        val fragment = activeFragmentProvider()
        if (fragment != null &&
            bridge.isFragmentForegroundActive(fragment) &&
            bridge.stackListContainsAid(fragment, result.cardId)
        ) {
            val ctx = bridge.resolveFragmentContext(fragment, appContextProvider())
            val hciEventInfo = hciFactory.buildSyntheticHciEventInfo(ctx, listener, result)
            if (hciEventInfo != null && showInForeground(fragment, result, hciEventInfo)) {
                return true
            }
        }

        return showInBackground(classLoader, listener, result)
    }

    private fun hookShowHciResult(listener: WalletEventListener) {
        val showMethod = switchCardSymbols.showHciResult
        if (showMethod == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: showHciResult method not resolved")
            return
        }
        try {
            module.hook(showMethod).intercept { chain ->
                val result = chain.proceed()
                val fragment = chain.thisObject ?: return@intercept result
                val hciEventInfo = chain.getArg(0) ?: return@intercept result
                val aid = hciFactory.getAid(hciEventInfo)
                if (aid == null || !listener.isVirtualCard(aid)) {
                    return@intercept result
                }

                val meta = pendingForegroundResults.remove(aid)
                    ?: hciFactory.extractKitMeta(hciEventInfo, aid)
                    ?: return@intercept result

                applyForegroundResultDecorations(fragment, meta)
                result
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed MIUI 14 showHciResult hook (${showMethod.name})")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "MIUI 14 TsmKit: failed to hook showHciResult", t)
        }
    }

    private fun applyForegroundResultDecorations(fragment: Any, req: TransactionResultData) {
        try {
            val topSlideView = bridge.getTopSlideView(fragment) ?: return
            val ctx = bridge.resolveFragmentContext(fragment, appContextProvider()) ?: topSlideView.context

            val tradeAmount = bridge.findViewByResName(topSlideView, "trade_amount") as? TextView
            val tradeAmountSymbol = bridge.findViewByResName(topSlideView, "trade_amount_symbol") as? TextView
            val tradeStatus = bridge.findViewByResName(topSlideView, "trade_status") as? TextView

            if (req.hasAmount) {
                tradeAmount?.text = bridge.formatYuan(req.amountFen)
                tradeAmount?.visibility = View.VISIBLE
                tradeAmountSymbol?.visibility = View.VISIBLE
            } else {
                tradeAmount?.visibility = View.GONE
                tradeAmountSymbol?.visibility = View.GONE
            }

            if (tradeStatus != null) {
                tradeStatus.text = req.message.ifBlank { bridge.defaultTransactionStatus(ctx, req.success) }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: failed to decorate foreground result", t)
        }
    }

    private fun showInForeground(fragment: Any, req: TransactionResultData, hciEventInfo: Any): Boolean {
        val showMethod = switchCardSymbols.showHciResult ?: return false
        return try {
            pendingForegroundResults[req.cardId] = req
            // Hide any previous SlideView footer directly by resource ID (no obfuscated SlideView.b() call)
            bridge.getTopSlideView(fragment)?.let { slideView ->
                bridge.findViewByResName(slideView, "footer_view")?.visibility = View.GONE
            }
            showMethod.invoke(fragment, hciEventInfo)
            true
        } catch (t: Throwable) {
            pendingForegroundResults.remove(req.cardId)
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: foreground showHciResult failed", t)
            false
        }
    }

    private fun showInBackground(
        classLoader: ClassLoader,
        listener: WalletEventListener,
        req: TransactionResultData
    ): Boolean {
        val ctx = appContextProvider() ?: return false
        val hciEventInfo = hciFactory.buildSyntheticHciEventInfo(ctx, listener, req) ?: return false
        val cardInfo = resolveSyntheticCardInfo(classLoader, ctx, listener, req.cardId)
        if (cardInfo != null) {
            val balanceFen = req.currentBalanceFen ?: listener.getBalanceOverlay(req.cardId)?.balanceFen
            if (balanceFen != null) {
                ReflectUtils.setField(cardInfo, "mCardBalance", bridge.clampIntFen(balanceFen))
            }
        }

        if (isOptionalIslandAvailable(ctx) && cardInfo != null) {
            if (invokeOptionalSimpleSwipeNotification(ctx, cardInfo, hciEventInfo)) {
                return true
            }
        }

        if (launchDoubleClickActivityWithResult(ctx, req.cardId, hciEventInfo)) {
            return true
        }

        if (cardInfo != null) {
            return invokeOptionalSimpleSwipeNotification(ctx, cardInfo, hciEventInfo)
        }
        return false
    }

    private fun launchDoubleClickActivityWithResult(
        ctx: Context,
        cardId: String,
        hciEventInfo: Any
    ): Boolean {
        val parcelable = hciEventInfo as? Parcelable ?: return false
        return try {
            val intent = Intent("com.miui.intent.action.DOUBLE_CLICK").apply {
                setPackage(SharedConstants.PKG_TSM_CLIENT)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra("event_source_type", "com.miui.nfc.action.TRANSACTION")
                putExtra("com.miui.nfc.extras.AID", cardId.toByteArray(Charsets.UTF_8))
                putExtra("extra_hci_event_info", parcelable)
            }
            ctx.startActivity(intent)
            true
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: DoubleClickActivity launch failed", t)
            false
        }
    }

    private fun hookOptionalSimpleSwipeNotification(listener: WalletEventListener) {
        val simpleSwipe = optionalSimpleSwipe ?: return
        try {
            simpleSwipe.buildTitleMethod?.let { titleMethod ->
                module.hook(titleMethod).intercept { chain ->
                    val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                    val cardInfo = chain.getArg(1) ?: return@intercept chain.proceed()
                    val hciEventInfo = chain.getArg(2) ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    if (aid == null || !listener.isVirtualCard(aid)) {
                        return@intercept chain.proceed()
                    }
                    buildSimpleSwipeTitle(ctx, hciEventInfo, aid)
                }
            }

            simpleSwipe.buildSubtitleMethod?.let { subtitleMethod ->
                module.hook(subtitleMethod).intercept { chain ->
                    val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                    val cardInfo = chain.getArg(1) ?: return@intercept chain.proceed()
                    val hciEventInfo = chain.getArg(2) ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    if (aid == null || !listener.isVirtualCard(aid)) {
                        return@intercept chain.proceed()
                    }
                    buildSimpleSwipeSubtitle(ctx, cardInfo, hciEventInfo, aid, listener)
                }
            }

            simpleSwipe.buildRemoteViewsMethod?.let { rvMethod ->
                module.hook(rvMethod).intercept { chain ->
                    val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                    val cardInfo = chain.getArg(1) ?: return@intercept chain.proceed()
                    val hciEventInfo = chain.getArg(2) ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    if (aid == null || !listener.isVirtualCard(aid)) {
                        return@intercept chain.proceed()
                    }
                    val rv = chain.proceed() as? RemoteViews ?: return@intercept null
                    val success = hciFactory.isSuccess(hciEventInfo)
                    val btnRightId = bridge.resId(ctx, "btn_right", "id")
                    val ivRightIconId = bridge.resId(ctx, "iv_right_icon", "id")
                    val drawableName = if (success) {
                        "simple_card_swiping_successed"
                    } else {
                        "simple_card_swiping_failed"
                    }
                    val drawableId = bridge.resId(ctx, drawableName, "drawable")

                    if (btnRightId != 0) {
                        rv.setViewVisibility(btnRightId, View.GONE)
                    }
                    if (ivRightIconId != 0) {
                        rv.setViewVisibility(ivRightIconId, View.VISIBLE)
                        if (drawableId != 0) {
                            rv.setImageViewIcon(ivRightIconId, Icon.createWithResource(ctx, drawableId))
                        }
                    }
                    rv
                }
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed optional Simple Swipe transaction hooks")
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: failed to hook optional SimpleSwipe", t)
        }
    }

    private fun buildSimpleSwipeTitle(ctx: Context, hciEventInfo: Any, aid: String): String {
        val meta = hciFactory.extractKitMeta(hciEventInfo, aid)
        val success = meta?.success ?: hciFactory.isSuccess(hciEventInfo)
        val customMsg = meta?.message?.takeIf { it.isNotBlank() }
            ?: hciFactory.getDescription(hciEventInfo)?.takeIf { it.isNotBlank() }

        if (success) {
            return bridge.getStringOrFallback(
                ctx,
                "simple_card_swiping_status_success",
                bridge.defaultTransactionStatus(ctx, true)
            )
        }
        if (customMsg != null) {
            return customMsg
        }
        return bridge.getStringOrFallback(
            ctx,
            "simple_card_swiping_status_failure",
            bridge.defaultTransactionStatus(ctx, false)
        )
    }

    private fun buildSimpleSwipeSubtitle(
        ctx: Context,
        cardInfo: Any,
        hciEventInfo: Any,
        aid: String,
        listener: WalletEventListener
    ): String {
        val meta = hciFactory.extractKitMeta(hciEventInfo, aid)
        val success = meta?.success ?: hciFactory.isSuccess(hciEventInfo)
        val hasAmount = meta?.hasAmount == true
        val amountFen = meta?.amountFen ?: 0L
        val customMsg = meta?.message?.takeIf { it.isNotBlank() }
        val overlay = listener.getBalanceOverlay(aid)
        val cardName = (ReflectUtils.getField(cardInfo, "mCardName") as? String).orEmpty()

        val parts = ArrayList<String>(3)
        if (success && hasAmount && overlay != null) {
            val contentId = bridge.resId(ctx, "simple_card_swiping_status_content", "string")
            if (contentId != 0) {
                parts.add(
                    ctx.getString(contentId, bridge.formatYuan(amountFen), bridge.formatYuan(overlay.balanceFen))
                )
            } else {
                parts.add("¥${bridge.formatYuan(amountFen)}")
                parts.add(bridge.formatSimpleSwipeBalance(ctx, overlay.balanceFen))
            }
        } else {
            if (hasAmount) {
                parts.add("¥${bridge.formatYuan(amountFen)}")
            }
            if (overlay != null) {
                parts.add(bridge.formatSimpleSwipeBalance(ctx, overlay.balanceFen))
            }
        }

        if (success && customMsg != null) {
            parts.add(customMsg)
        }

        if (parts.isNotEmpty()) {
            return parts.joinToString(" | ")
        }
        if (cardName.isNotBlank()) {
            return cardName
        }
        return bridge.getStringOrFallback(ctx, "simple_card_swiping_status_card_swiped", "")
    }

    private fun resolveSyntheticCardInfo(
        classLoader: ClassLoader,
        ctx: Context,
        listener: WalletEventListener,
        cardId: String
    ): Any? {
        try {
            val managerClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val manager = managerClass.getDeclaredMethod("getInstance", Context::class.java).invoke(null, ctx)
            val getCardInfo = managerClass.getDeclaredMethod("getCardInfo", String::class.java)
            val found = getCardInfo.invoke(manager, cardId)
            if (found != null) return found
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: CardInfoManager.getCardInfo failed for $cardId", t)
        }

        val descriptor = listener.findVirtualCard(ctx, cardId) ?: return null
        return Miui14SyntheticCardFactory.create(module, classLoader, descriptor)
    }

    private fun isOptionalIslandAvailable(ctx: Context): Boolean {
        val method = optionalSimpleSwipe?.islandIsAvailableMethod ?: return false
        return try {
            (method.invoke(null, ctx) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun invokeOptionalSimpleSwipeNotification(
        ctx: Context,
        cardInfo: Any,
        hciEventInfo: Any
    ): Boolean {
        val method = optionalSimpleSwipe?.showNotificationMethod ?: return false
        return try {
            method.invoke(null, ctx, cardInfo, hciEventInfo)
            true
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "MIUI 14 TsmKit: optional SimpleSwipe notification failed", t)
            false
        }
    }
}
