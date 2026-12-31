package com.akinachan.mipayhce.xposed.adapter.hyperos.wallet.kit

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Parcelable
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import android.widget.TextView
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.MiPayHceModule
import com.akinachan.mipayhce.xposed.adapter.hyperos.resolve.HyperOsWalletSchema
import com.akinachan.mipayhce.xposed.adapter.hyperos.wallet.HyperOsSyntheticCardFactory
import com.akinachan.mipayhce.xposed.common.ReflectUtils
import com.akinachan.mipayhce.xposed.common.dexkit.ReflectionMatcher
import com.akinachan.mipayhce.xposed.core.port.TransactionResultData
import com.akinachan.mipayhce.xposed.core.port.WalletEventListener
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ConcurrentHashMap

internal class HyperOsKitTransactionController(
    private val module: XposedModule,
    private val reflect: HyperOsKitReflectHelper,
    private val appContextProvider: () -> Context?,
    private val hostClassLoaderProvider: () -> ClassLoader?,
    private val activeFragmentProvider: () -> Any?
) {
    private val pendingForegroundResults = ConcurrentHashMap<String, TransactionResultData>()

    fun install(schema: HyperOsWalletSchema, listener: WalletEventListener) {
        hookShowHciResult(schema.quickSwipe, listener)
        hookSimpleSwipeNotification(schema.notification, listener)
    }

    fun showTransactionResultUi(
        listener: WalletEventListener,
        result: TransactionResultData
    ): Boolean {
        val classLoader = hostClassLoaderProvider() ?: return false
        val fragment = activeFragmentProvider()
        if (fragment != null &&
            reflect.isFragmentForegroundActive(fragment) &&
            reflect.stackListContainsAid(fragment, result.cardId)
        ) {
            val ctx = reflect.resolveFragmentContext(fragment, appContextProvider())
            val hciEventInfo = buildSyntheticHciEventInfo(ctx, listener, result)
            if (hciEventInfo != null && showInForeground(fragment, result, hciEventInfo)) {
                return true
            }
        }

        return showInBackground(classLoader, listener, result)
    }

    private fun hookShowHciResult(
        quickSwipe: HyperOsWalletSchema.QuickSwipeSymbols,
        listener: WalletEventListener
    ) {
        val showMethod = quickSwipe.showHciResult
        if (showMethod == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: SwitchCardFragment showHciResult not resolved; skipping")
            return
        }

        try {
            module.hook(showMethod).intercept { chain ->
                val result = chain.proceed()
                val fragment = chain.thisObject ?: return@intercept result
                val hciEventInfo = chain.getArg(0) ?: return@intercept result
                val aid = reflect.invokeHciGetAid(hciEventInfo)
                if (aid == null || !listener.isVirtualCard(aid)) {
                    return@intercept result
                }

                val meta = pendingForegroundResults.remove(aid)
                    ?: extractKitMetaFromHci(hciEventInfo, aid)
                    ?: return@intercept result

                applyForegroundResultDecorations(fragment, meta)
                result
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "TsmKit: failed to hook showHciResult", t)
        }
    }

    private fun applyForegroundResultDecorations(fragment: Any, req: TransactionResultData) {
        try {
            val topSlideView = reflect.getTopSlideView(fragment) ?: return
            val ctx = reflect.resolveFragmentContext(fragment, appContextProvider()) ?: topSlideView.context

            val tradeAmountId = reflect.resId(ctx, "trade_amount", "id")
            val tradeAmountSymbolId = reflect.resId(ctx, "trade_amount_symbol", "id")
            val tradeStatusId = reflect.resId(ctx, "trade_status", "id")

            val tradeAmount = if (tradeAmountId != 0) topSlideView.findViewById<TextView>(tradeAmountId) else null
            val tradeAmountSymbol = if (tradeAmountSymbolId != 0) {
                topSlideView.findViewById<TextView>(tradeAmountSymbolId)
            } else {
                null
            }
            val tradeStatus = if (tradeStatusId != 0) topSlideView.findViewById<TextView>(tradeStatusId) else null

            if (req.hasAmount) {
                tradeAmount?.text = reflect.formatYuan(req.amountFen)
                tradeAmount?.visibility = View.VISIBLE
                tradeAmountSymbol?.visibility = View.VISIBLE
            } else {
                tradeAmount?.visibility = View.GONE
                tradeAmountSymbol?.visibility = View.GONE
            }

            if (tradeStatus != null) {
                tradeStatus.text = req.message.ifBlank { reflect.defaultTransactionStatus(ctx, req.success) }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to decorate foreground transaction result", t)
        }
    }

    private fun showInForeground(fragment: Any, req: TransactionResultData, hciEventInfo: Any): Boolean {
        val showMethod = reflect.schema.quickSwipe.showHciResult ?: return false
        return try {
            pendingForegroundResults[req.cardId] = req
            val topSlideView = reflect.getTopSlideView(fragment)
            if (topSlideView != null) {
                // Hide previous footer via R.id.footer_view (equivalent to SlideView.hideFooterView)
                val footerId = reflect.resId(topSlideView.context, "footer_view", "id")
                if (footerId != 0) {
                    topSlideView.findViewById<View>(footerId)?.visibility = View.GONE
                }
            }
            showMethod.invoke(fragment, hciEventInfo)
            true
        } catch (t: Throwable) {
            pendingForegroundResults.remove(req.cardId)
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: foreground showHciResult failed", t)
            false
        }
    }

    private fun showInBackground(
        classLoader: ClassLoader,
        listener: WalletEventListener,
        req: TransactionResultData
    ): Boolean {
        val ctx = appContextProvider() ?: return false
        val hciEventInfo = buildSyntheticHciEventInfo(ctx, listener, req) ?: return false
        val cardInfo = resolveSyntheticCardInfo(classLoader, ctx, listener, req.cardId)
        if (cardInfo != null) {
            val balanceFen = req.currentBalanceFen ?: listener.getBalanceOverlay(req.cardId)?.balanceFen
            if (balanceFen != null) {
                ReflectUtils.setField(cardInfo, "mCardBalance", reflect.clampIntFen(balanceFen))
            }
        }

        val islandAvailable = isIslandSimpleSwipeAvailable(ctx)
        if (islandAvailable && cardInfo != null) {
            if (invokeSimpleSwipeNotification(ctx, cardInfo, hciEventInfo)) {
                return true
            }
        }

        if (launchDoubleClickActivityWithResult(ctx, req.cardId, hciEventInfo)) {
            return true
        }

        if (cardInfo != null) {
            return invokeSimpleSwipeNotification(ctx, cardInfo, hciEventInfo)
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
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: DoubleClickActivity launch fallback failed", t)
            false
        }
    }

    private fun hookSimpleSwipeNotification(
        notification: HyperOsWalletSchema.NotificationSymbols,
        listener: WalletEventListener
    ) {
        if (notification.simpleSwipeUtilClass == null) {
            return
        }

        try {
            notification.simpleSwipeTitle?.let { titleMethod ->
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

            notification.simpleSwipeSubtitle?.let { subtitleMethod ->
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

            notification.simpleSwipeRemoteViews?.let { rvMethod ->
                module.hook(rvMethod).intercept { chain ->
                    val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                    val cardInfo = chain.getArg(1) ?: return@intercept chain.proceed()
                    val hciEventInfo = chain.getArg(2) ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    if (aid == null || !listener.isVirtualCard(aid)) {
                        return@intercept chain.proceed()
                    }
                    val rv = chain.proceed() as? RemoteViews ?: return@intercept null
                    val success = reflect.invokeHciIsSuccess(hciEventInfo)
                    val btnRightId = reflect.resId(ctx, "btn_right", "id")
                    val ivRightIconId = reflect.resId(ctx, "iv_right_icon", "id")
                    val drawableName = if (success) {
                        "simple_card_swiping_successed"
                    } else {
                        "simple_card_swiping_failed"
                    }
                    val drawableId = reflect.resId(ctx, drawableName, "drawable")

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
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "TsmKit: failed to hook simple swipe notification", t)
        }
    }

    private fun buildSimpleSwipeTitle(ctx: Context, hciEventInfo: Any, aid: String): String {
        val meta = extractKitMetaFromHci(hciEventInfo, aid)
        val success = meta?.success ?: reflect.invokeHciIsSuccess(hciEventInfo)
        val customMsg = meta?.message?.takeIf { it.isNotBlank() }
            ?: reflect.invokeHciGetDescription(hciEventInfo)?.takeIf { it.isNotBlank() }

        if (success) {
            return reflect.getStringOrFallback(
                ctx,
                "simple_card_swiping_status_success",
                reflect.defaultTransactionStatus(ctx, true)
            )
        }
        if (customMsg != null) {
            return customMsg
        }
        return reflect.getStringOrFallback(
            ctx,
            "simple_card_swiping_status_failure",
            reflect.defaultTransactionStatus(ctx, false)
        )
    }

    private fun buildSimpleSwipeSubtitle(
        ctx: Context,
        cardInfo: Any,
        hciEventInfo: Any,
        aid: String,
        listener: WalletEventListener
    ): String {
        val meta = extractKitMetaFromHci(hciEventInfo, aid)
        val success = meta?.success ?: reflect.invokeHciIsSuccess(hciEventInfo)
        val hasAmount = meta?.hasAmount == true
        val amountFen = meta?.amountFen ?: 0L
        val customMsg = meta?.message?.takeIf { it.isNotBlank() }
        val overlay = listener.getBalanceOverlay(aid)
        val cardName = (ReflectUtils.getField(cardInfo, "mCardName") as? String).orEmpty()

        val parts = ArrayList<String>(3)
        if (success && hasAmount && overlay != null) {
            val contentId = reflect.resId(ctx, "simple_card_swiping_status_content", "string")
            if (contentId != 0) {
                parts.add(
                    ctx.getString(contentId, reflect.formatYuan(amountFen), reflect.formatYuan(overlay.balanceFen))
                )
            } else {
                parts.add("¥${reflect.formatYuan(amountFen)}")
                parts.add(reflect.formatSimpleSwipeBalance(ctx, overlay.balanceFen))
            }
        } else {
            if (hasAmount) {
                parts.add("¥${reflect.formatYuan(amountFen)}")
            }
            if (overlay != null) {
                parts.add(reflect.formatSimpleSwipeBalance(ctx, overlay.balanceFen))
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
        return reflect.getStringOrFallback(ctx, "simple_card_swiping_status_card_swiped", "")
    }

    private fun buildSyntheticHciEventInfo(
        ctx: Context?,
        listener: WalletEventListener,
        req: TransactionResultData
    ): Any? {
        val hci = reflect.schema.hci
        val nonTxEnum = hci.hciNonTransactionEnum ?: return null
        return try {
            val amountInt = if (req.hasAmount) reflect.clampIntFen(req.amountFen) else 0
            val balanceFen = req.currentBalanceFen ?: listener.getBalanceOverlay(req.cardId)?.balanceFen
            val balanceInt = balanceFen?.let { reflect.clampIntFen(it) } ?: 0

            val instance = if (hci.hciFiveArgCtor != null && hci.hciTypeField != null) {
                val created = hci.hciFiveArgCtor.newInstance(
                    req.cardId,
                    System.currentTimeMillis(),
                    amountInt,
                    balanceInt,
                    false
                )
                ReflectionMatcher.setFieldValue(created, hci.hciTypeField, nonTxEnum)
                created
            } else if (hci.hciTwoArgCtor != null) {
                hci.hciTwoArgCtor.newInstance(req.cardId, nonTxEnum)
            } else {
                return null
            }

            if (hci.hciSetSuccess != null) {
                hci.hciSetSuccess.invoke(instance, req.success)
            } else if (hci.hciIsSuccessField != null) {
                ReflectionMatcher.setFieldValue(instance, hci.hciIsSuccessField, req.success)
            }

            val statusText = req.message.ifBlank {
                if (ctx != null) reflect.defaultTransactionStatus(ctx, req.success) else ""
            }
            if (hci.hciSetDescription != null) {
                hci.hciSetDescription.invoke(instance, statusText)
            } else if (hci.hciDescriptionField != null) {
                ReflectionMatcher.setFieldValue(instance, hci.hciDescriptionField, statusText)
            }

            val extra = Bundle().apply {
                putBoolean(KIT_EXTRA_SYNTHETIC_TX, true)
                putBoolean(KIT_EXTRA_SUCCESS, req.success)
                putBoolean(KIT_EXTRA_HAS_AMOUNT, req.hasAmount)
                putLong(KIT_EXTRA_AMOUNT_FEN, req.amountFen)
                putString(KIT_EXTRA_MESSAGE, req.message)
            }
            hci.hciSetExtra?.invoke(instance, extra)
            instance
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "TsmKit: failed to construct HciEventInfo", t)
            null
        }
    }

    private fun extractKitMetaFromHci(hciEventInfo: Any, aid: String): TransactionResultData? {
        val bundle = reflect.invokeHciGetExtra(hciEventInfo) ?: return null
        if (!bundle.getBoolean(KIT_EXTRA_SYNTHETIC_TX, false)) {
            return null
        }
        return TransactionResultData(
            cardId = aid,
            success = bundle.getBoolean(KIT_EXTRA_SUCCESS, reflect.invokeHciIsSuccess(hciEventInfo)),
            hasAmount = bundle.getBoolean(KIT_EXTRA_HAS_AMOUNT, false),
            amountFen = bundle.getLong(KIT_EXTRA_AMOUNT_FEN, 0L),
            message = bundle.getString(KIT_EXTRA_MESSAGE).orEmpty()
        )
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
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: CardInfoManager.getCardInfo failed for $cardId", t)
        }

        // Cold-start fallback when TSM cache isn't warmed yet
        val descriptor = listener.findVirtualCard(ctx, cardId) ?: return null
        return HyperOsSyntheticCardFactory.create(module, classLoader, descriptor)
    }

    private fun isIslandSimpleSwipeAvailable(ctx: Context): Boolean {
        val method = reflect.schema.notification.islandManagerIsAvailable ?: return false
        return try {
            (method.invoke(null, ctx) as? Boolean) == true
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to query IslandManager", t)
            false
        }
    }

    private fun invokeSimpleSwipeNotification(
        ctx: Context,
        cardInfo: Any,
        hciEventInfo: Any
    ): Boolean {
        val method = reflect.schema.notification.simpleSwipeShow ?: return false
        return try {
            method.invoke(null, ctx, cardInfo, hciEventInfo)
            true
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "TsmKit: failed to invoke SimpleSwipe notification", t)
            false
        }
    }

    companion object {
        private const val KIT_EXTRA_SYNTHETIC_TX = "kit_synthetic_tx"
        private const val KIT_EXTRA_SUCCESS = "kit_success"
        private const val KIT_EXTRA_HAS_AMOUNT = "kit_has_amount"
        private const val KIT_EXTRA_AMOUNT_FEN = "kit_amount_fen"
        private const val KIT_EXTRA_MESSAGE = "kit_message"
    }
}
